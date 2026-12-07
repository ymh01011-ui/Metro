/*
 * Copyright (c) 2026 Metro contributors.
 *
 * Licensed under the GNU General Public License v3
 *
 * This is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * This software is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 */
package code.name.monkey.retromusic.lyrics.translate

import android.content.Context
import android.util.Log
import code.name.monkey.retromusic.lyrics.word.WordLyrics
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.util.PreferenceUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * Translates the lines of a song's lyrics into the chosen language (the device language unless
 * the setting says otherwise). A finished translation is saved on the device, so it shows again
 * without internet.
 */
object LyricsTranslator {

    private const val TAG = "LyricsTranslator"
    private const val CHUNK = 25
    private const val SETTING_DEVICE = "auto"
    /** The last reason a translation failed, shown to the person so it can be fixed. */
    @Volatile
    var lastError: String = ""

    private const val GL = "https://generativelanguage.googleapis.com/v1beta/models/"
    private val AI_ENDPOINTS = listOf(
        GL + "gemini-flash-latest:generateContent",
        GL + "gemini-2.5-flash:generateContent",
        GL + "gemini-2.5-flash-lite:generateContent",
        "https://aiplatform.googleapis.com/v1/publishers/google/models/gemini-2.5-flash:generateContent"
    )

    /** The language code lines are translated into right now. */
    fun targetLanguage(): String {
        val chosen = PreferenceUtil.lyricsTranslationLanguage
        if (chosen.isNotBlank() && chosen != SETTING_DEVICE) return chosen
        val locale = Locale.getDefault()
        return when (locale.language) {
            "zh" -> if (locale.country == "TW" || locale.country == "HK") "zh-TW" else "zh-CN"
            "iw" -> "he"
            else -> locale.language.ifBlank { "en" }
        }
    }

    /** Puts [translations] (one per line, null for none) under the lines, or removes them all. */
    fun apply(lyrics: WordLyrics, translations: List<String?>?): WordLyrics =
        WordLyrics(
            lyrics.lines.mapIndexed { index, line ->
                line.copy(translation = translations?.getOrNull(index)?.takeIf { it.isNotBlank() })
            }
        )

    /** The saved translation of [lyrics] in the current language, or null when there is none yet. */
    fun cached(context: Context, song: Song, lyrics: WordLyrics): List<String?>? {
        return try {
            val file = cacheFile(context, song)
            if (!file.isFile) return null
            val json = JSONObject(file.readText())
            if (json.optString("hash") != hashOf(lyrics)) return null
            val array = json.getJSONArray("lines")
            if (array.length() != lyrics.lines.size) return null
            List(array.length()) { array.optString(it, "").ifBlank { null } }
        } catch (e: Exception) {
            Log.w(TAG, "Cannot read the saved translation", e)
            null
        }
    }

    /**
     * Returns the translation of every line (saved one first, then from the internet), or null
     * when it could not be got.
     */
    suspend fun translate(context: Context, song: Song, lyrics: WordLyrics): List<String?>? =
        withContext(Dispatchers.IO) {
            cached(context, song, lyrics)?.let { return@withContext it }
            val language = targetLanguage()
            val result = arrayOfNulls<String>(lyrics.lines.size)
            // Only lines with letters are worth translating (not "♪" or "...")
            val indexes = lyrics.lines.indices.filter { i -> lyrics.lines[i].text.any { it.isLetter() } }
            try {
                for (chunk in indexes.chunked(if (PreferenceUtil.lyricsTranslationApiKey.isNotBlank()) 150 else CHUNK)) {
                    val texts = chunk.map { lyrics.lines[it].text.replace('\n', ' ').trim() }
                    val translated = requestChunk(texts, language) ?: return@withContext null
                    for ((n, index) in chunk.withIndex()) {
                        val line = translated[n].trim()
                        // The same text back means the line is already in this language
                        if (!line.equals(texts[n], ignoreCase = true)) result[index] = line
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Translation failed", e)
                return@withContext null
            }
            save(context, song, lyrics, result.toList())
            result.toList()
        }

    // ---- Internet --------------------------------------------------------------------------

    /** TEMPORARY TEST: AI only, no Google fallback. Null (-> failure toast) when AI fails. */
    private fun requestChunk(texts: List<String>, language: String): List<String>? =
        aiRequest(texts, language)

    /** Meaning-based translation of all lines at once by an LLM; null when no key or any failure. */
    private fun aiRequest(texts: List<String>, language: String): List<String>? {
        lastError = ""
        val key = PreferenceUtil.lyricsTranslationApiKey
        if (key.isBlank()) {
            lastError = "No API key"
            return null
        }
        val languageName = Locale.forLanguageTag(language)
            .getDisplayLanguage(Locale.ENGLISH).ifBlank { language }
        // Arabic must be simple Modern Standard Arabic, never a dialect
        val style = if (language.startsWith("ar")) {
            " Write in simple, clear Modern Standard Arabic (Fusha Mubassata): easy everyday " +
                "words and short natural sentences that any Arabic speaker understands. Never use " +
                "any dialect (Egyptian, Gulf, Levantine, Maghrebi) and avoid heavy classical or " +
                "literary vocabulary."
        } else {
            ""
        }
        val system = "You translate song lyrics into $languageName. Translate the MEANING and " +
            "feeling, never word by word. Idioms, slang and expressions must become the natural " +
            "equivalent in $languageName, keeping the same tone and the same intensity of " +
            "profanity. Use the whole song as context.$style Reply with ONLY a JSON array of " +
            "exactly ${texts.size} strings: one translation per input line, in the same order."
        val body = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system)))
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "role", "user"
                    ).put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", JSONArray(texts).toString()))
                    )
                )
            )
            .put(
                "generationConfig",
                JSONObject().put("responseMimeType", "application/json").put("temperature", 0.3)
            )
            .toString()
        for (endpoint in AI_ENDPOINTS) {
            val answer = post(endpoint, key, body) ?: continue
            try {
                val text = JSONObject(answer).getJSONArray("candidates").getJSONObject(0)
                    .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
                    .getString("text")
                val array = JSONArray(text)
                // The number of lines must match, or the timing would drift
                if (array.length() == texts.size) return List(array.length()) { array.getString(it) }
                lastError += "\nlines ${array.length()}/${texts.size}"
            } catch (e: Exception) {
                lastError += "\nbad answer: ${e.message?.take(60)}"
            }
        }
        return null
    }

    /** POSTs [json] (retrying once when overloaded); null with the reason added to [lastError]. */
    private fun post(endpoint: String, key: String, json: String): String? {
        val model = endpoint.substringAfter("models/").substringBefore(":")
        repeat(2) { attempt ->
            val connection = URL(endpoint).openConnection() as HttpURLConnection
            var retry = false
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = 8000
                connection.readTimeout = 40000
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                connection.setRequestProperty("x-goog-api-key", key)
                connection.outputStream.use { it.write(json.toByteArray()) }
                val code = connection.responseCode
                if (code == 200) return connection.inputStream.bufferedReader().use { it.readText() }
                val err = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val message = try {
                    JSONObject(err).getJSONObject("error").getString("message")
                } catch (e: Exception) {
                    err
                }
                lastError += "\n$model $code: ${message.take(90)}"
                retry = (code == 503 || code == 429) && attempt == 0
            } catch (e: Exception) {
                Log.w(TAG, "AI request failed", e)
                lastError += "\n$model ${e.javaClass.simpleName}"
            } finally {
                connection.disconnect()
            }
            if (!retry) return null
            Thread.sleep(1500)
        }
        return null
    }

    private fun request(text: String, language: String): String? {
        val body = "client=gtx&sl=auto&dt=t&tl=" + URLEncoder.encode(language, "UTF-8") +
            "&q=" + URLEncoder.encode(text, "UTF-8")
        val connection = URL("https://translate.googleapis.com/translate_a/single")
            .openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 8000
            connection.readTimeout = 15000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
            connection.setRequestProperty("User-Agent", "Mozilla/5.0")
            connection.outputStream.use { it.write(body.toByteArray()) }
            if (connection.responseCode != 200) return null
            val answer = connection.inputStream.bufferedReader().use { it.readText() }
            val segments = JSONArray(answer).getJSONArray(0)
            val out = StringBuilder()
            for (i in 0 until segments.length()) {
                val segment = segments.optJSONArray(i) ?: continue
                if (!segment.isNull(0)) out.append(segment.getString(0))
            }
            return out.toString().trimEnd('\n')
        } finally {
            connection.disconnect()
        }
    }

    // ---- Saved translations --------------------------------------------------------------------

    private fun hashOf(lyrics: WordLyrics): String =
        lyrics.lines.joinToString("\n") { it.text }.hashCode().toString()

    private fun cacheFile(context: Context, song: Song): File {
        val key = "${song.title}|${song.artistName}".hashCode()
        val language = targetLanguage().replace(Regex("[^A-Za-z0-9-]"), "_")
        // Arabic is saved apart so older dialect translations are not shown again
        val kind = if (language.startsWith("ar")) "_msa" else ""
        return File(File(context.filesDir, "lyrics_translations"), "${key}_$language$kind.json")
    }

    private fun save(context: Context, song: Song, lyrics: WordLyrics, lines: List<String?>) {
        try {
            val file = cacheFile(context, song)
            file.parentFile?.mkdirs()
            val array = JSONArray()
            lines.forEach { array.put(it ?: "") }
            val json = JSONObject().put("hash", hashOf(lyrics)).put("lines", array)
            file.writeText(json.toString())
        } catch (e: Exception) {
            Log.w(TAG, "Cannot save the translation", e)
        }
    }
}
