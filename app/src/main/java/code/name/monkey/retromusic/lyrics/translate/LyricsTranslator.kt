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
    private const val PROMPT_VERSION = "v5"
    /** The last reason a translation failed, shown to the person so it can be fixed. */
    @Volatile
    var lastError: String = ""

    private const val GL = "https://generativelanguage.googleapis.com/v1beta/models/"
    private const val GROQ = "https://api.groq.com/openai/v1/chat/completions"
    private const val OPENROUTER = "https://openrouter.ai/api/v1/chat/completions"

    /** One model of one key. [label] is what the error messages call it. */
    private class Endpoint(
        val url: String,
        val model: String,
        val gemini: Boolean,
        val key: String,
        var label: String = model
    )

    /** The key decides the provider: "gsk_" Groq, "sk-or-" OpenRouter, anything else Gemini. */
    fun providerName(key: String): String = when {
        key.startsWith("gsk_") -> "Groq"
        key.startsWith("sk-or-") -> "OpenRouter"
        else -> "Gemini"
    }

    private fun endpointsFor(key: String): List<Endpoint> = when {
        key.startsWith("gsk_") -> listOf(
            // Groq retired its Llama models for free accounts on 16 Aug 2026 (they answer 404)
            Endpoint(GROQ, "openai/gpt-oss-120b", false, key),
            Endpoint(GROQ, "openai/gpt-oss-20b", false, key)
        )
        key.startsWith("sk-or-") -> listOf(
            Endpoint(OPENROUTER, "google/gemma-4-31b-it:free", false, key),
            Endpoint(OPENROUTER, "meta-llama/llama-3.3-70b-instruct:free", false, key)
        )
        // The free quota of Gemini is counted per model, so many models give more room
        else -> listOf(
            Endpoint(GL + "gemini-flash-lite-latest:generateContent", "gemini-flash-lite-latest", true, key),
            Endpoint(GL + "gemini-flash-latest:generateContent", "gemini-flash-latest", true, key),
            Endpoint(GL + "gemini-2.5-flash-lite:generateContent", "gemini-2.5-flash-lite", true, key),
            Endpoint(GL + "gemini-2.5-flash:generateContent", "gemini-2.5-flash", true, key),
            Endpoint(
                "https://aiplatform.googleapis.com/v1/publishers/google/models/gemini-2.5-flash:generateContent",
                "vertex-2.5-flash",
                true,
                key
            )
        )
    }

    /**
     * Every model of every key, best model first: the first model of all keys, then the second
     * model of all keys, and so on. So when a key reaches its limit, the next key is tried
     * before a weaker model of the same key.
     */
    private fun allEndpoints(keys: List<String>): List<Endpoint> {
        val perKey = keys.map { endpointsFor(it) }
        val totals = keys.groupingBy { providerName(it) }.eachCount()
        val seen = HashMap<String, Int>()
        keys.forEachIndexed { i, key ->
            val provider = providerName(key)
            val n = (seen[provider] ?: 0) + 1
            seen[provider] = n
            val tag = if ((totals[provider] ?: 1) > 1) "$provider#$n" else provider
            perKey[i].forEach { it.label = "$tag ${it.model}" }
        }
        val out = ArrayList<Endpoint>()
        val most = perKey.maxOfOrNull { it.size } ?: 0
        for (level in 0 until most) {
            for (list in perKey) list.getOrNull(level)?.let { out.add(it) }
        }
        return out
    }

    // Models and keys that just failed are left alone for a while, so a limit that was hit is
    // not hammered again by every following song. Key = "key|model", or "key|*" for a whole key.
    private val blocked = HashMap<String, Long>()

    @Synchronized
    private fun isBlocked(endpoint: Endpoint): Boolean {
        val now = System.currentTimeMillis()
        return (blocked[endpoint.key + "|" + endpoint.model] ?: 0L) > now ||
            (blocked[endpoint.key + "|*"] ?: 0L) > now
    }

    @Synchronized
    private fun block(key: String, model: String, ms: Long) {
        blocked[key + "|" + model] = System.currentTimeMillis() + ms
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
            // Every piece worth translating: a lyric line, or the background vocals of a line.
            // Only text with letters is sent (not "♪" or "...").
            val items = ArrayList<Item>()
            for ((index, line) in lyrics.lines.withIndex()) {
                if (line.text.any { it.isLetter() }) {
                    items.add(Item(index, false, line.text.replace('\n', ' ').trim()))
                }
                val backgroundText = line.background?.text?.let { bracketless(it) }.orEmpty()
                if (backgroundText.any { it.isLetter() }) {
                    // Sent in brackets so the model knows these are background vocals
                    items.add(Item(index, true, "($backgroundText)"))
                }
            }
            val main = arrayOfNulls<String>(lyrics.lines.size)
            val background = arrayOfNulls<String>(lyrics.lines.size)
            try {
                for (chunk in items.chunked(if (PreferenceUtil.lyricsTranslationApiKey.isNotBlank()) 150 else CHUNK)) {
                    val texts = chunk.map { it.text }
                    val translated = requestChunk(texts, language) ?: return@withContext null
                    for ((n, item) in chunk.withIndex()) {
                        val line = translated[n].trim()
                        // The same text back means the line is already in this language
                        if (line.isBlank() || line.equals(texts[n], ignoreCase = true)) continue
                        if (item.background) {
                            bracketless(line).takeIf { it.isNotBlank() }?.let { background[item.line] = "($it)" }
                        } else {
                            main[item.line] = line
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Translation failed", e)
                return@withContext null
            }
            // The background translation goes on its own line under the main one
            val result = List(lyrics.lines.size) { index ->
                listOfNotNull(main[index], background[index]).joinToString("\n").ifBlank { null }
            }
            save(context, song, lyrics, result)
            result
        }

    /** One piece to translate: the main text of line [line], or its background vocals. */
    private class Item(val line: Int, val background: Boolean, val text: String)

    /** [text] without the brackets that wrap background vocals. */
    private fun bracketless(text: String): String {
        var out = text.replace('\n', ' ').trim()
        while (out.length >= 2 &&
            ((out.first() == '(' && out.last() == ')') || (out.first() == '[' && out.last() == ']'))
        ) {
            out = out.substring(1, out.length - 1).trim()
        }
        return out.removePrefix("(").removeSuffix(")").trim()
    }

    // ---- Internet --------------------------------------------------------------------------

    /** TEMPORARY TEST: AI only, no Google fallback. Null (-> failure toast) when AI fails. */
    private fun requestChunk(texts: List<String>, language: String): List<String>? =
        aiRequest(texts, language)

    /** Meaning-based translation of all lines at once by an LLM; null when no key or any failure. */
    private fun aiRequest(texts: List<String>, language: String): List<String>? {
        lastError = ""
        val keys = PreferenceUtil.lyricsTranslationApiKeys
        if (keys.isEmpty()) {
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
            "profanity. Use the whole song as context. An item wrapped in ( ) is background " +
            "vocals: translate it too and keep it wrapped in ( ).$style Reply with ONLY a JSON " +
            "array of exactly ${texts.size} strings: one translation per input line, in the " +
            "same order."
        val input = JSONArray(texts).toString()
        var tried = 0
        for (endpoint in allEndpoints(keys)) {
            if (isBlocked(endpoint)) continue
            tried++
            val body = if (endpoint.gemini) geminiBody(system, input) else openAiBody(endpoint.model, system, input)
            val answer = post(endpoint, body) ?: continue
            try {
                val text = if (endpoint.gemini) {
                    JSONObject(answer).getJSONArray("candidates").getJSONObject(0)
                        .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
                        .getString("text")
                } else {
                    JSONObject(answer).getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").getString("content")
                }
                val lines = parseLines(text, texts.size)
                if (lines != null) return lines
                lastError += "\n${endpoint.label}: wrong number of lines"
            } catch (e: Exception) {
                lastError += "\n${endpoint.label}: bad answer ${e.message?.take(60)}"
            }
        }
        if (tried == 0) lastError = "All keys are busy or at their limit. Try again in a few minutes."
        return null
    }

    private fun geminiBody(system: String, input: String): String =
        JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system)))
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", input)))
                )
            )
            .put(
                "generationConfig",
                JSONObject().put("responseMimeType", "application/json").put("temperature", 0.3)
            )
            .toString()

    private fun openAiBody(model: String, system: String, input: String): String {
        val body = JSONObject()
            .put("model", model)
            .put("temperature", 0.3)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", input))
            )
        if (model.startsWith("openai/gpt-oss")) {
            // These models think before they answer: a short think keeps the answer fast, and a
            // cap keeps the request under the free limit of 8000 tokens a minute
            body.put("reasoning_effort", "low")
            body.put("max_completion_tokens", 4096)
        }
        return body.toString()
    }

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

    /**
     * POSTs [json]; retries once only when the server is overloaded (503). A model or key that
     * failed is left alone for a while (see [block]). Null with the reason added to [lastError].
     */
    private fun post(endpoint: Endpoint, json: String): String? {
        val headers = if (endpoint.gemini) {
            mapOf("x-goog-api-key" to endpoint.key)
        } else {
            mapOf("Authorization" to "Bearer ${endpoint.key}")
        }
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
                lastError += "\n${endpoint.label} $code: ${message.take(90)}"
                when {
                    code == 503 -> if (attempt == 0) retry = true else block(endpoint.key, endpoint.model, 30_000L)
                    // The quota is counted per model: a daily one lasts long, a per-minute one not
                    code == 429 -> block(
                        endpoint.key,
                        endpoint.model,
                        if (message.contains("day", ignoreCase = true)) 30 * 60_000L else 2 * 60_000L
                    )
                    // A wrong key: leave all its models alone
                    code == 401 || code == 403 || (code == 400 && message.contains("key", ignoreCase = true)) ->
                        block(endpoint.key, "*", 10 * 60_000L)
                    code == 404 -> block(endpoint.key, endpoint.model, 10 * 60_000L)
                }
            } catch (e: Exception) {
                Log.w(TAG, "AI request failed", e)
                lastError += "\n${endpoint.label} ${e.javaClass.simpleName}"
            } finally {
                connection.disconnect()
            }
            if (!retry) return null
            Thread.sleep(1500)
        }
        return null
    }

    /** Plain Google Translate (word-near). DISABLED for now: nothing calls it. */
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
        // Bump PROMPT_VERSION when the prompt changes, so older translations are not shown again
        return File(File(context.filesDir, "lyrics_translations"), "${key}_${language}_$PROMPT_VERSION.json")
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
