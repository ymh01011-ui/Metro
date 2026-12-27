/*
 * Finds the YouTube music video of a song and a link to its picture, to play short silent clips
 * of it behind the Blur player (the idea of Metrolist's "YouTube video canvas").
 *
 * The two requests (YouTube Music search, then the player request of the VisionOS client) follow
 * what NewPipeExtractor v0.27.2 sends (TeamNewPipe/NewPipeExtractor, GPL-3.0). Keep the GPL-3.0
 * attribution if you publish this.
 *
 * NOTE: this is unofficial. YouTube changes these often and any of it can stop working; the
 * client constants below are the first thing to update then.
 */
package code.name.monkey.retromusic.animatedcover

import android.content.Context
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.min

@androidx.annotation.OptIn(UnstableApi::class)
class YouTubeClipResolver private constructor(context: Context) {

    /** A playable picture-only stream of a music video. */
    class Clip(
        val videoId: String,
        val url: String,
        val itag: Int,
        val durationMs: Long,
        val expiresAtMs: Long,
        /** Where the picture can be cut cleanly: the start of each of its segments, in ms. */
        val cutsMs: List<Long>,
    ) {
        val expired get() = System.currentTimeMillis() > expiresAtMs - EXPIRY_MARGIN_MS

        /** The link changes on every request; the cached bytes must not depend on it. */
        val cacheKey get() = "yt:$videoId:$itag"
    }

    /** What is already known about a song, without any network. */
    sealed class Peek {
        class Found(val clip: Clip) : Peek()
        object None : Peek()
        object Unknown : Peek()
    }

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val mutex = Mutex()
    private val memo = HashMap<String, Peek>()
    private var visitorData: String? = null
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    /** Its own small cache: pieces of many videos, the oldest dropped first. */
    val cacheFactory: CacheDataSource.Factory by lazy {
        val cache = SimpleCache(
            File(app.cacheDir, "youtube_clips"),
            LeastRecentlyUsedCacheEvictor(CACHE_BYTES),
            StandaloneDatabaseProvider(app),
        )
        CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(DefaultHttpDataSource.Factory().setUserAgent(PLAYER_UA))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    fun peek(title: String, artist: String): Peek {
        if (title.isBlank() || artist.isBlank() || isUnknown(artist)) return Peek.None
        // no hashing on a hit: this is asked on every frame of the player
        val memoKey = "$title\u0000$artist"
        val known = synchronized(memo) { memo[memoKey] }
        if (known != null && !(known is Peek.Found && known.clip.expired)) return known
        val answer = readCache(cacheKey(title, artist))
        synchronized(memo) {
            if (memo.size > MAX_ENTRIES) memo.clear()
            memo[memoKey] = answer
        }
        return answer
    }

    /** What the last lookup ran into (shown in the settings), or null. */
    fun lastDiagnostic(): String? = prefs.getString(DIAG_KEY, null)

    /** Forget a link that no longer plays, so it is asked for again. */
    fun forget(title: String, artist: String) {
        prefs.edit().remove("s_" + cacheKey(title, artist)).apply()
        visitorData = null
        synchronized(memo) { memo.clear() }
    }

    suspend fun resolve(title: String, artist: String, durationMs: Long): Clip? =
        withContext(Dispatchers.IO) {
            val key = cacheKey(title, artist)
            try {
                mutex.withLock {
                    when (val cached = peek(title, artist)) {
                        is Peek.Found -> return@withLock cached.clip
                        Peek.None -> return@withLock null
                        Peek.Unknown -> Unit
                    }
                    var videoId = prefs.getString("c_$key", null)?.substringAfter('\t', "")
                        ?.takeIf { VIDEO_ID.matches(it) }
                    if (videoId == null) {
                        videoId = search(title, artist, durationMs) // throws when it fails
                        prefs.edit()
                            .putString("c_$key", "${System.currentTimeMillis()}\t${videoId.orEmpty()}")
                            .apply()
                        synchronized(memo) { memo.clear() }
                        if (videoId == null) {
                            diag("no music video matches \"$title\" by \"$artist\"")
                            return@withLock null
                        }
                    }
                    val clip = stream(videoId) ?: return@withLock null
                    prefs.edit().putString(
                        "s_$key",
                        listOf(
                            clip.expiresAtMs, clip.videoId, clip.itag, clip.durationMs,
                            clip.cutsMs.joinToString(","), clip.url,
                        ).joinToString("\t"),
                    ).apply()
                    synchronized(memo) { memo.clear() }
                    diag("found a video")
                    clip
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                diag("lookup failed: ${e.javaClass.simpleName} ${e.message.orEmpty().take(100)}")
                null
            }
        }

    // ---------------------------------------------------------------- search

    /** The id of the song's music video on YouTube Music, null when none matches. */
    private fun search(title: String, artist: String, durationMs: Long): String? {
        val body = JSONObject()
            .put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject()
                        .put("clientName", "WEB_REMIX")
                        .put("clientVersion", MUSIC_CLIENT_VERSION)
                        .put("hl", "en-GB")
                        .put("gl", "US")
                        .put("platform", "DESKTOP")
                        .put("utcOffsetMinutes", 0),
                ),
            )
            .put("query", "$artist $title")
            .put("params", MUSIC_VIDEOS_PARAMS)
        val json = post(
            "https://music.youtube.com/youtubei/v1/search?prettyPrint=false",
            body,
            mapOf(
                "Origin" to "https://music.youtube.com",
                "Referer" to "https://music.youtube.com/",
                "User-Agent" to WEB_UA,
                "X-YouTube-Client-Name" to "67",
                "X-YouTube-Client-Version" to MUSIC_CLIENT_VERSION,
            ),
        )
        val items = ArrayList<JSONObject>()
        collect(json, "musicResponsiveListItemRenderer", items)
        for (item in items.take(10)) {
            val id = item.optJSONObject("playlistItemData")?.optString("videoId").orEmpty()
            if (!VIDEO_ID.matches(id)) continue
            val name = columnText(item, 0)
            val details = columnText(item, 1) // "Artist • 12M views • 3:45"
            val length = DURATION.findAll(details).lastOrNull()?.value
                ?.split(':')?.fold(0L) { total, part -> total * 60 + part.toLong() }
            if (matches(title, artist, durationMs, name, details, length)) return id
        }
        return null
    }

    private fun columnText(item: JSONObject, index: Int): String {
        val runs = item.optJSONArray("flexColumns")?.optJSONObject(index)
            ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")?.optJSONArray("runs") ?: return ""
        return (0 until runs.length()).joinToString("") { runs.optJSONObject(it)?.optString("text").orEmpty() }
    }

    /** Every object stored under [key], anywhere in the answer, in order. */
    private fun collect(node: Any?, key: String, into: MutableList<JSONObject>) {
        when (node) {
            is JSONObject -> for (name in node.keys()) {
                val child = node.opt(name)
                if (name == key && child is JSONObject) into.add(child) else collect(child, key, into)
            }
            is JSONArray -> for (i in 0 until node.length()) collect(node.opt(i), key, into)
        }
    }

    private fun matches(
        title: String,
        artist: String,
        durationMs: Long,
        name: String,
        details: String,
        lengthSeconds: Long?,
    ): Boolean {
        val wanted = words(title.replace(EXTRAS, " ")).ifEmpty { words(title) }
        val found = words(name)
        if (wanted.isEmpty() || !found.containsAll(wanted)) return false
        val primary = words(artist.split(ARTIST_SPLIT).firstOrNull { it.isNotBlank() }.orEmpty())
        if (primary.isEmpty() || !(words(details) + found).containsAll(primary)) return false
        // a still picture, or another version of the song
        if ((found - words(title)).any { it in REJECTED }) return false
        // a video may have an intro and an outro
        return durationMs <= 0 || lengthSeconds == null || abs(lengthSeconds * 1000 - durationMs) <= 90_000
    }

    private fun words(value: String): Set<String> =
        Normalizer.normalize(value, Normalizer.Form.NFKD)
            .replace(MARKS, "")
            .lowercase(Locale.ROOT)
            .split(NOT_WORD)
            .filter { it.isNotBlank() && it !in FILLER }
            .toSet()

    // ---------------------------------------------------------------- stream

    /** The picture-only H.264 stream of the video that fits the player best. */
    private fun stream(videoId: String): Clip? {
        val visitor = visitorData ?: post(
            "https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false",
            JSONObject().put("context", playerContext(null)),
            playerHeaders(),
        ).optJSONObject("responseContext")?.optString("visitorData")?.takeIf { it.isNotBlank() }
            ?.also { visitorData = it }

        val json = post(
            "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false" +
                "&t=${nonce(12)}&id=$videoId",
            JSONObject()
                .put("context", playerContext(visitor))
                .put("videoId", videoId)
                .put("cpn", nonce(16))
                .put("contentCheckOk", true)
                .put("racyCheckOk", true),
            playerHeaders(),
        )
        val status = json.optJSONObject("playabilityStatus")?.optString("status")
        if (status != "OK" || json.optJSONObject("videoDetails")?.optString("videoId") != videoId) {
            visitorData = null
            diag("player: $status ${json.optJSONObject("playabilityStatus")?.optString("reason").orEmpty()}")
            return null
        }
        val data = json.optJSONObject("streamingData") ?: return null
        val formats = data.optJSONArray("adaptiveFormats") ?: return null
        val usable = (0 until formats.length()).mapNotNull { formats.optJSONObject(it) }.filter {
            val mime = it.optString("mimeType")
            mime.startsWith("video/mp4") && mime.contains("avc1") &&
                it.optString("url").startsWith("https://") && it.optInt("height") in 1..MAX_HEIGHT
        }
        // the clip fills a 3:4 area: its height is what has to be covered
        val needed = min(app.resources.displayMetrics.widthPixels * 4 / 3, MAX_HEIGHT)
        val best = usable.filter { it.optInt("height") >= needed }.minByOrNull { it.optInt("height") }
            ?: usable.maxByOrNull { it.optInt("height") }
        if (best == null) {
            diag("player: no usable video stream")
            return null
        }
        val lifetime = data.optString("expiresInSeconds").toLongOrNull() ?: 3600L
        return Clip(
            videoId = videoId,
            url = best.optString("url"),
            itag = best.optInt("itag"),
            durationMs = best.optString("approxDurationMs").toLongOrNull() ?: 0L,
            expiresAtMs = System.currentTimeMillis() + lifetime * 1000,
            cutsMs = segmentStarts(best),
        )
    }

    /**
     * The start times of the stream's segments, read from its index (the "sidx" box). Each one
     * begins with a key frame. Empty when it cannot be read.
     */
    private fun segmentStarts(format: JSONObject): List<Long> {
        return try {
            val range = format.optJSONObject("indexRange") ?: return emptyList()
            val request = Request.Builder().url(format.optString("url"))
                .header("User-Agent", PLAYER_UA)
                .header("Range", "bytes=${range.optString("start").toLong()}-${range.optString("end").toLong()}")
                .build()
            val bytes = client.newCall(request).execute().use { response ->
                // anything but a partial answer would be the whole video
                if (response.code != 206) return emptyList()
                response.body!!.bytes()
            }
            val box = ByteBuffer.wrap(bytes)
            box.int // size
            if (box.int != SIDX) return emptyList()
            val version = box.int ushr 24
            box.int // reference id
            val timescale = box.int.toLong() and 0xFFFFFFFFL
            if (version == 0) box.position(box.position() + 8) else box.position(box.position() + 16)
            box.short // reserved
            val count = box.short.toInt() and 0xFFFF
            var time = 0L
            List(count) {
                val start = time * 1000 / timescale
                box.int // size of the segment
                time += box.int.toLong() and 0xFFFFFFFFL
                box.int // key frame info
                start
            }
        } catch (e: Exception) {
            emptyList() // the pieces are then cut anywhere
        }
    }

    private fun playerContext(visitor: String?): JSONObject {
        val info = JSONObject()
            .put("clientName", "VISIONOS")
            .put("clientVersion", PLAYER_CLIENT_VERSION)
            .put("clientScreen", "WATCH")
            .put("platform", "MOBILE")
            .put("deviceMake", "Apple")
            .put("deviceModel", PLAYER_DEVICE)
            .put("osName", "visionOS")
            .put("osVersion", "26.6.0.23O770")
            .put("hl", "en-GB")
            .put("gl", "US")
            .put("utcOffsetMinutes", 0)
        if (visitor != null) info.put("visitorData", visitor)
        return JSONObject().put("client", info)
    }

    private fun playerHeaders() = mapOf("User-Agent" to PLAYER_UA, "X-Goog-Api-Format-Version" to "2")

    // ---------------------------------------------------------------- plumbing

    private fun post(url: String, body: JSONObject, headers: Map<String, String>): JSONObject {
        val builder = Request.Builder().url(url)
            .post(body.toString().toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()))
        headers.forEach { (name, value) -> builder.header(name, value) }
        client.newCall(builder.build()).execute().use { response ->
            check(response.isSuccessful) { "HTTP ${response.code} from ${response.request.url.host}" }
            return JSONObject(response.body!!.string())
        }
    }

    private fun nonce(length: Int) = (1..length).map { NONCE_ALPHABET.random() }.joinToString("")

    private fun diag(message: String) {
        Log.i(TAG, message)
        prefs.edit().putString(DIAG_KEY, message).apply()
    }

    private fun readCache(key: String): Peek {
        val now = System.currentTimeMillis()
        val stream = prefs.getString("s_$key", null)?.split('\t')
        if (stream != null && stream.size == 6) {
            val clip = Clip(
                videoId = stream[1],
                url = stream[5],
                itag = stream[2].toIntOrNull() ?: 0,
                durationMs = stream[3].toLongOrNull() ?: 0L,
                expiresAtMs = stream[0].toLongOrNull() ?: 0L,
                cutsMs = stream[4].split(',').mapNotNull { it.toLongOrNull() },
            )
            if (!clip.expired) return Peek.Found(clip)
        }
        val value = prefs.getString("c_$key", null) ?: return Peek.Unknown
        val age = now - (value.substringBefore('\t').toLongOrNull() ?: 0L)
        // a song with no video is asked about again after a few days
        return if (value.substringAfter('\t', "").isEmpty() && age < MISSING_TTL_MS) Peek.None else Peek.Unknown
    }

    private fun cacheKey(title: String, artist: String): String {
        val raw = "${title.trim().lowercase(Locale.ROOT)}|${artist.trim().lowercase(Locale.ROOT)}"
        return MessageDigest.getInstance("SHA-1").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private fun isUnknown(artist: String) = artist.trim().equals("<unknown>", ignoreCase = true)

    companion object {
        @Volatile
        private var instance: YouTubeClipResolver? = null

        // one instance: a cache directory may only be opened once
        fun get(context: Context): YouTubeClipResolver =
            instance ?: synchronized(this) {
                instance ?: YouTubeClipResolver(context).also { instance = it }
            }

        private const val TAG = "YouTubeClip"
        private const val PREFS = "youtube_clips"
        private const val DIAG_KEY = "diag"
        private const val MAX_ENTRIES = 500
        private const val MAX_HEIGHT = 1080
        private const val SIDX = 0x73696478
        private const val CACHE_BYTES = 300L * 1024 * 1024
        private const val MISSING_TTL_MS = 3L * 24 * 60 * 60 * 1000
        private const val EXPIRY_MARGIN_MS = 10L * 60 * 1000

        private const val MUSIC_CLIENT_VERSION = "1.20260804.16.00"
        private const val MUSIC_VIDEOS_PARAMS = "Eg-KAQwIABABGAAgACgAMABqChAEEAUQAxAKEAk%3D"
        private const val PLAYER_CLIENT_VERSION = "1.04"
        private const val PLAYER_DEVICE = "RealityDevice17,1"
        private const val PLAYER_UA =
            "com.google.visionos.youtube/1.04(RealityDevice17,1; U; CPU visionOS 26_6_0 like Mac OS X; US)"
        private const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
        private const val NONCE_ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"

        private val VIDEO_ID = Regex("[A-Za-z0-9_-]{11}")
        private val DURATION = Regex("\\d{1,2}(:\\d{2})+")
        private val EXTRAS = Regex("\\(.*?\\)|\\[.*?]| - .*$")
        private val ARTIST_SPLIT = Regex("\\s*(?:,|;|&|/| feat\\.? | ft\\.? )\\s*", RegexOption.IGNORE_CASE)
        private val MARKS = Regex("\\p{M}+")
        private val NOT_WORD = Regex("[^\\p{L}\\p{N}]+")
        private val FILLER = setOf("feat", "ft", "featuring", "official", "video", "music")
        private val REJECTED = setOf(
            "lyric", "lyrics", "audio", "karaoke", "cover", "reaction", "slowed", "reverb", "sped",
            "nightcore", "live", "remix", "instrumental",
        )
    }
}
