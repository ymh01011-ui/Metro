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
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Translates the lines of a song's lyrics into the chosen language (the device language unless
 * the setting says otherwise).
 *
 * Order of work:
 *  1. A saved translation on the device (works offline).
 *  2. An AI translation of the whole song by meaning, when a key is set. The key decides the
 *     provider: "AIza..." Gemini, "gsk_..." Groq, "sk-or-..." OpenRouter.
 *  3. Plain Google Translate (word-near, no key) when the AI is missing or fails.
 */
object LyricsTranslator {

    private const val TAG = "LyricsTranslator"
    private const val CHUNK_PLAIN = 25
    private const val CHUNK_AI = 150
    private const val SETTING_DEVICE = "auto"
    private const val AI_COOLDOWN_MS = 10 * 60 * 1000L

    /** The last reasons the AI failed, shown to the person so it can be fixed. */
    @Volatile
    var lastError: String = ""

    /** True when the last translation came from plain Google Translate although a key is set. */
    @Volatile
    var usedFallback: Boolean = false

    @Volatile
    private var aiBlockedUntil = 0L

    @Volatile
    private var aiBlockedKey = ""

    private const val GL = "https://generativelanguage.googleapis.com/v1beta/models/"
    private const val GROQ = "https://api.groq.com/openai/v1/chat/completions"
    private const val OPENROUTER = "https://openrouter.ai/api/v1/chat/completions"

    private class Endpoint(val url: String, val model: String, val gemini: Boolean)

    private fun endpointsFor(key: String): List<Endpoint> = when {
        key.startsWith("gsk_") -> listOf(
            Endpoint(GROQ, "llama-3.3-70b-versatile", false),
            Endpoint(GROQ, "llama-3.1-8b-instant", false)
        )
        key.startsWith("sk-or-") -> listOf(
            Endpoint(OPENROUTER, "meta-llama/llama-3.3-70b-instruct:free", false),
            Endpoint(OPENROUTER, "google/gemma-3-27b-it:free", false)
        )
        else -> listOf(
            Endpoint(GL + "gemini-flash-lite-latest:generateContent", "gemini-flash-lite-latest", true),
            Endpoint(GL + "gemini-3.5-flash-lite:generateContent", "gemini-3.5-flash-lite", true),
            Endpoint(GL + "gemini-flash-latest:generateContent", "gemini-flash-latest", true),
            Endpoint(GL + "gemini-2.5-flash:generateContent", "gemini-2.5-flash", true)
        )
    }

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

    private fun aiAvailable(): Boolean {
        val key = PreferenceUtil.lyricsTranslationApiKey
        if (key.isBlank()) return false
        return !(key == aiBlockedKey && System.currentTimeMillis() < aiBlockedUntil)
    }

    /**
     * The saved translation of [lyrics] in the current language, or null when there is none yet.
     * A saved plain-Google translation is only used while the AI is not available, so the AI
     * gets its chance again later.
     */
    fun cached(context: Context, song: Song, lyrics: WordLyrics): List<String?>? {
        readCache(cacheFile(context, song, true), lyrics)?.let { return it }
        if (!aiAvailable()) return readCache(cacheFile(context, song, false), lyrics)
        return null
    }

    private fun readCache(file: File, lyrics: WordLyrics): List<String?>? {
        return try {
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
            lastError = ""
            usedFallback = false
            val language = targetLanguage()
            val key = PreferenceUtil.lyricsTranslationApiKey
            val result = arrayOfNulls<String>(lyrics.lines.size)
            // Only lines with letters are worth translating (not "♪" or "...")
            val indexes = lyrics.lines.indices.filter { i -> lyrics.lines[i].text.any { it.isLetter() } }
            var allByAi = true
            try {
                val size = if (key.isNotBlank()) CHUNK_AI else CHUNK_PLAIN
                for (chunk in indexes.chunked(size)) {
                    val texts = chunk.map { lyrics.lines[it].text.replace('\n', ' ').trim() }
                    var translated: List<String>? = null
                    if (aiAvailable()) translated = aiRequest(song, texts, language)
                    if (translated == null) {
                        allByAi = false
                        translated = googleRequest(texts, language)
                    }
                    if (translated == null) return@withContext null
                    for ((n, index) in chunk.withIndex()) {
                        val line = translated[n].trim()
                        // The same text back means the line is already in this language
                        if (!line.equals(texts[n], ignoreCase = true)) result[index] = line
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Translation failed", e)
                lastError += "\n${e.javaClass.simpleName}"
                return@withContext null
            }
            usedFallback = key.isNotBlank() && !allByAi
            save(cacheFile(context, song, allByAi && key.isNotBlank()), lyrics, result.toList())
            result.toList()
        }

    // ---- AI (by meaning) ----------------------------------------------------------------------

    /** Meaning-based translation of all lines at once by an LLM; null when no key or any failure. */
    private fun aiRequest(song: Song, texts: List<String>, language: String): List<String>? {
        val key = PreferenceUtil.lyricsTranslationApiKey
        if (key.isBlank()) return null
        val languageName = Locale.forLanguageTag(language)
            .getDisplayLanguage(Locale.ENGLISH).ifBlank { language }
        val system = "You translate song lyrics into $languageName. The song is " +
            "\"${song.title}\" by ${song.artistName}. Translate the MEANING and feeling, never " +
            "word by word. Idioms, slang and expressions must become the natural equivalent in " +
            "$languageName, keeping the same tone and the same intensity of profanity. Use the " +
            "whole song as context. Reply with ONLY a JSON array of exactly ${texts.size} " +
            "strings: one translation per input line, in the same order. No other text."
        val input = JSONArray(texts).toString()
        var failures = 0
        for (endpoint in endpointsFor(key)) {
            val body = if (endpoint.gemini) geminiBody(system, input) else openAiBody(endpoint.model, system, input)
            val headers = if (endpoint.gemini) {
                mapOf("x-goog-api-key" to key)
            } else {
                mapOf("Authorization" to "Bearer $key")
            }
            val answer = post(endpoint, headers, body)
            if (answer == null) {
                failures++
                continue
            }
            try {
                val text = if (endpoint.gemini) {
                    JSONObject(answer).getJSONArray("candidates").getJSONObject(0)
                        .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
                        .getString("text")
                } else {
                    JSONObject(answer).getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").getString("content")
                }
                parseLines(text, texts.size)?.let { return it }
                lastError += "\n${endpoint.model}: line count differs"
            } catch (e: Exception) {
                lastError += "\n${endpoint.model}: bad answer ${e.message?.take(60)}"
            }
            failures++
        }
        if (failures > 0) {
            // Stop hammering a broken key/model: use Google Translate for a while
            aiBlockedKey = key
            aiBlockedUntil = System.currentTimeMillis() + AI_COOLDOWN_MS
        }
        return null
    }

    private fun geminiBody(system: String, input: String): String =
        JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", input)))
                )
            )
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json").put("temperature", 0.3))
            .toString()

    private fun openAiBody(model: String, system: String, input: String): String =
        JSONObject()
            .put("model", model)
            .put("temperature", 0.3)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", input))
            )
            .toString()

    /** Finds the JSON array in [text] (models sometimes add words or code fences around it). */
    private fun parseLines(text: String, size: Int): List<String>? {
        val start = text.indexOf('[')
        val end = text.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        val array = JSONArray(text.substring(start, end + 1))
        // The number of lines must match, or the timing would drift
        if (array.length() != size) return null
        return List(size) { array.optString(it, "") }
    }

    /** POSTs [json] (retrying once when overloaded); null with the reason added to [lastError]. */
    private fun post(endpoint: Endpoint, headers: Map<String, String>, json: String): String? {
        repeat(2) { attempt ->
            val connection = URL(endpoint.url).openConnection() as HttpURLConnection
            var retry = false
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = 8000
                connection.readTimeout = 40000
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
                connection.outputStream.use { it.write(json.toByteArray()) }
                val code = connection.responseCode
                if (code == 200) return connection.inputStream.bufferedReader().use { it.readText() }
                val err = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val message = try {
                    val error = JSONObject(err).get("error")
                    if (error is JSONObject) error.getString("message") else error.toString()
                } catch (e: Exception) {
                    err
                }
                lastError += "\n${endpoint.model} $code: ${message.take(90)}"
                retry = code == 503 && attempt == 0
            } catch (e: Exception) {
                Log.w(TAG, "AI request failed", e)
                lastError += "\n${endpoint.model} ${e.javaClass.simpleName}"
            } finally {
                connection.disconnect()
            }
            if (!retry) return null
            Thread.sleep(1500)
        }
        return null
    }

    // ---- Plain Google Translate (no key) ---------------------------------------------------------

    /**
     * One request for all lines; when the answer does not split back into the same number of
     * lines, each line is sent alone (4 at a time). Null only when nothing could be translated.
     */
    private fun googleRequest(texts: List<String>, language: String): List<String>? {
        try {
            val answer = gtx(texts.joinToString("\n"), language)
            if (answer != null) {
                val parts = answer.split("\n")
                if (parts.size == texts.size) return parts
            }
        } catch (e: Exception) {
            Log.w(TAG, "Google Translate (whole song) failed", e)
        }
        val executor = Executors.newFixedThreadPool(4)
        try {
            val futures = texts.map { text ->
                executor.submit(
                    Callable<String?> {
                        try {
                            gtx(text, language)
                        } catch (e: Exception) {
                            null
                        }
                    }
                )
            }
            val lines = futures.map { it.get() }
            if (lines.all { it == null }) return null
            return List(texts.size) { lines[it] ?: texts[it] }
        } finally {
            executor.shutdown()
        }
    }

    private fun gtx(text: String, language: String): String? {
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

    private fun cacheFile(context: Context, song: Song, byAi: Boolean): File {
        val key = "${song.title}|${song.artistName}".hashCode()
        val language = targetLanguage().replace(Regex("[^A-Za-z0-9-]"), "_")
        val kind = if (byAi) "" else "_g"
        return File(File(context.filesDir, "lyrics_translations"), "${key}_$language$kind.json")
    }

    private fun save(file: File, lyrics: WordLyrics, lines: List<String?>) {
        try {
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
