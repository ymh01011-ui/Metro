package code.name.monkey.retromusic.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/** إعدادات المصادر. اللي فاضي بيتخطّى تلقائي. */
object TagSourcesConfig {
    /** مفتاح AcoustID (مجاني): https://acoustid.org/new-application */
    const val ACOUSTID_API_KEY = ""

    /** توكن Discogs (مجاني): https://www.discogs.com/settings/developers (البحث بيحتاج توكن) */
    const val DISCOGS_TOKEN = "iKzVkmbSxvoEmZKeBRDApUqwAsFEEFWriGzpHRdg"

    /** المفتاح التجريبي المجاني لـ TheAudioDB (30 طلب/دقيقة) */
    const val AUDIODB_KEY = "123"

    /** MusicBrainz بيطلب User-Agent واضح */
    const val USER_AGENT = "MetroMusicPlayer/1.0 (https://github.com/ymh01011-ui/Metro)"

    /** أقصى عدد genres في النتيجة */
    const val MAX_GENRES = 5
}

/** المدخلات: اللي عارفينه عن الأغنية. */
data class TagQuery(
    val title: String,
    val artist: String,
    val album: String? = null,
    val filePath: String? = null,
    val durationSec: Int = 0
)

/** نتيجة مصدر واحد، أو النتيجة النهائية بعد الدمج. أي حقل null = المصدر ما لقاهوش. */
class TagCandidate(
    val source: String,
    var title: String? = null,
    var album: String? = null,
    var artist: String? = null,
    var albumArtist: String? = null,
    var composer: String? = null,
    var year: String? = null,
    var trackNumber: String? = null,
    var trackTotal: String? = null,
    var discNumber: String? = null,
    var discTotal: String? = null,
    var coverUrl: String? = null,
    var genres: List<String> = emptyList(),
    var mbRecordingId: String? = null,
    var mbReleaseId: String? = null,
    var mbRecordingIds: List<String> = emptyList(),
    var isrc: String? = null,
    var discogsReleaseId: Long = 0L,
    /** المصادر اللي ساهمت فعلاً (للنتيجة النهائية بس) */
    var usedSources: List<String> = emptyList()
)

/**
 * بيجيب التاجات من كذا مصدر مع بعض:
 *  1) iTunes بالاسم والفنان.
 *  2) لو ملقاش: بصمة صوتية -> AcoustID -> MusicBrainz، وبعدين يرجع iTunes بالبيانات اللي لقاها.
 *  3) كل المصادر (iTunes, Deezer, MusicBrainz, Last.fm, Discogs, TheAudioDB) بالتوازي.
 *  4) كل خانة بتتاخد من أول مصدر عنده قيمة بترتيب الأفضل للأسوأ. الـ genres بتتجمع من الكل من غير تكرار.
 */
object TagMetadataFetcher {

    private const val LASTFM_URL = "https://ws.audioscrobbler.com/2.0/"

    suspend fun fetch(
        query: TagQuery,
        fingerprinter: AudioFingerprinter = ChromaprintFingerprinter
    ): TagCandidate? = coroutineScope {
        if (query.title.isBlank()) return@coroutineScope null

        var base = query
        var itunes = itunes(base)
        var fromFingerprint: TagCandidate? = null

        if (itunes == null) {
            fromFingerprint = identifyByFingerprint(query, fingerprinter)
            if (fromFingerprint != null) {
                base = query.copy(
                    title = fromFingerprint.title ?: query.title,
                    artist = fromFingerprint.artist ?: query.artist,
                    album = fromFingerprint.album ?: query.album
                )
                itunes = itunes(base)
            }
        } else {
            base = query.copy(
                title = itunes.title ?: query.title,
                artist = itunes.artist ?: query.artist,
                album = itunes.album ?: query.album
            )
        }

        val resolved = base
        val deezer = async { deezer(resolved) }
        val musicBrainz = async { musicBrainz(resolved) }
        val lastFm = async { lastFm(resolved) }
        val discogs = async { discogs(resolved) }
        val audioDb = async { audioDb(resolved) }

        val deezerC = deezer.await()
        val discogsC = discogs.await()
        val mb = musicBrainz.await() ?: fromFingerprint
        // الترتيب هنا = الأفضل للأسوأ لكل خانة (وبرضه ترتيب المصادر متعددة الـ genres)
        val ordered = listOfNotNull(
            itunes, deezerC, mb, audioDb.await(), discogsC, lastFm.await()
        )
        if (ordered.isEmpty()) return@coroutineScope null

        val merged = TagCandidate(source = "merged")
        fun pick(sel: (TagCandidate) -> String?): String? =
            ordered.firstNotNullOfOrNull { c -> sel(c)?.trim()?.takeIf { it.isNotEmpty() } }

        merged.title = pick { it.title }
        merged.album = pick { it.album }
        merged.artist = pick { it.artist }
        merged.albumArtist = pick { it.albumArtist }
        merged.year = pick { it.year?.take(4)?.takeIf { y -> y.length == 4 && y.all(Char::isDigit) } }
        merged.trackNumber = pick { it.trackNumber }
        merged.trackTotal = pick { it.trackTotal }
        merged.discNumber = pick { it.discNumber }
        merged.discTotal = pick { it.discTotal }
        merged.coverUrl = pick { it.coverUrl }
        merged.composer = pick { it.composer }
        merged.mbRecordingId = mb?.mbRecordingId
        merged.mbReleaseId = mb?.mbReleaseId

        // الغلاف: لو مفيش من iTunes/Deezer، نجرب Cover Art Archive بتاع MusicBrainz كآخر حل
        if (merged.coverUrl == null && merged.mbReleaseId != null) {
            merged.coverUrl = "https://coverartarchive.org/release/${merged.mbReleaseId}/front-500"
        }
        // الملحن: مفيش مصدر بيرجّعه مباشرة، فبندوّر لو الخانة لسه فاضية:
        // 1) MusicBrainz (علاقات work) على أكتر من تسجيل + تسجيلات الـ ISRC بتاع Deezer
        // 2) Discogs credits (Written-By / Composed By)
        if (merged.composer == null) {
            val ids = LinkedHashSet<String>()
            mb?.mbRecordingIds?.let { ids.addAll(it) }
            mb?.mbRecordingId?.let { ids.add(it) }
            deezerC?.isrc?.let { isrc ->
                mbGet("isrc/$isrc")?.optJSONArray("recordings")?.let { arr ->
                    for (i in 0 until minOf(arr.length(), 3)) {
                        arr.optJSONObject(i)?.optString("id").nullIfBlank()?.let { ids.add(it) }
                    }
                }
            }
            merged.composer = composerOfAny(ids.toList().take(5))
        }
        if (merged.composer == null && discogsC != null && discogsC.discogsReleaseId > 0) {
            merged.composer = discogsComposer(discogsC.discogsReleaseId, merged.title ?: base.title)
        }

        merged.genres = mergeGenres(ordered.map { it.genres })
        merged.usedSources = ordered.map { it.source }
        merged
    }

    // ───────────────────────── iTunes ─────────────────────────

    private suspend fun itunes(q: TagQuery): TagCandidate? {
        val term = enc("${q.artist} ${q.title}".trim())
        val json = get(
            "https://itunes.apple.com/search?term=$term&media=music&entity=song" +
                    "&limit=10&country=US&lang=en_us"
        ) ?: return null
        val results = json.optJSONArray("results") ?: return null
        var best: JSONObject? = null
        var bestScore = -1
        for (i in 0 until results.length()) {
            val o = results.optJSONObject(i) ?: continue
            val s = matchScore(q, o.optString("trackName"), o.optString("artistName"), o.optString("collectionName"))
            if (s > bestScore) {
                best = o; bestScore = s
            }
        }
        val o = best ?: return null
        return TagCandidate(
            source = "iTunes",
            title = o.optString("trackName").nullIfBlank(),
            album = o.optString("collectionName").nullIfBlank(),
            artist = o.optString("artistName").nullIfBlank(),
            albumArtist = o.optString("collectionArtistName").nullIfBlank(),
            year = o.optString("releaseDate").take(4).nullIfBlank(),
            trackNumber = o.optInt("trackNumber").positiveOrNull(),
            trackTotal = o.optInt("trackCount").positiveOrNull(),
            discNumber = o.optInt("discNumber").positiveOrNull(),
            discTotal = o.optInt("discCount").positiveOrNull(),
            coverUrl = o.optString("artworkUrl100").nullIfBlank()
                ?.replace("100x100bb", "1200x1200bb"),
            genres = listOfNotNull(o.optString("primaryGenreName").nullIfBlank())
        )
    }

    // ───────────────────────── Deezer ─────────────────────────

    private suspend fun deezer(q: TagQuery): TagCandidate? {
        val search = buildString {
            if (q.artist.isNotBlank()) append("artist:\"${clean(q.artist)}\" ")
            append("track:\"${clean(q.title)}\"")
        }
        val results = get("https://api.deezer.com/search/track?q=${enc(search)}&limit=8")
            ?.optJSONArray("data") ?: return null
        var best: JSONObject? = null
        var bestScore = -1
        for (i in 0 until results.length()) {
            val o = results.optJSONObject(i) ?: continue
            val s = matchScore(
                q, o.optString("title"),
                o.optJSONObject("artist")?.optString("name"),
                o.optJSONObject("album")?.optString("title")
            )
            if (s > bestScore) {
                best = o; bestScore = s
            }
        }
        val hit = best ?: return null
        val track = get("https://api.deezer.com/track/${hit.optLong("id")}") ?: return null
        val albumId = track.optJSONObject("album")?.optLong("id") ?: 0L
        val album = if (albumId > 0) get("https://api.deezer.com/album/$albumId") else null

        val genres = mutableListOf<String>()
        album?.optJSONObject("genres")?.optJSONArray("data")?.let { arr ->
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.optString("name")?.let { genres += it }
        }
        return TagCandidate(
            source = "Deezer",
            title = track.optString("title").nullIfBlank(),
            album = (album?.optString("title") ?: track.optJSONObject("album")?.optString("title")).nullIfBlank(),
            artist = track.optJSONObject("artist")?.optString("name").nullIfBlank(),
            albumArtist = album?.optJSONObject("artist")?.optString("name").nullIfBlank(),
            year = (album?.optString("release_date") ?: track.optString("release_date")).take(4).nullIfBlank(),
            trackNumber = track.optInt("track_position").positiveOrNull(),
            trackTotal = album?.optInt("nb_tracks")?.positiveOrNull(),
            discNumber = track.optInt("disk_number").positiveOrNull(),
            coverUrl = album?.optString("cover_xl").nullIfBlank(),
            genres = genres,
            isrc = track.optString("isrc").nullIfBlank()
        )
    }

    // ───────────────────────── MusicBrainz ─────────────────────────

    private val mbMutex = Mutex()
    private var mbLastCall = 0L

    /** MusicBrainz: طلب واحد في الثانية كحد أقصى. */
    private suspend fun mbGet(path: String): JSONObject? = mbMutex.withLock {
        val wait = 1100L - (System.currentTimeMillis() - mbLastCall)
        if (wait > 0) delay(wait)
        val sep = if (path.contains('?')) '&' else '?'
        val r = get("https://musicbrainz.org/ws/2/$path${sep}fmt=json", retry503 = true)
        mbLastCall = System.currentTimeMillis()
        r
    }

    private suspend fun musicBrainz(q: TagQuery): TagCandidate? {
        val query = buildString {
            append("recording:\"${clean(q.title)}\"")
            if (q.artist.isNotBlank()) append(" AND artist:\"${clean(q.artist)}\"")
        }
        val recordings = mbGet("recording?query=${enc(query)}&limit=8")
            ?.optJSONArray("recordings") ?: return null
        var best: JSONObject? = null
        var bestScore = -1
        val scored = mutableListOf<Pair<Int, String>>()
        for (i in 0 until recordings.length()) {
            val o = recordings.optJSONObject(i) ?: continue
            val rel = pickRelease(o, q.album)
            val s = matchScore(q, o.optString("title"), creditName(o), rel?.optString("title"))
            if (s >= 0) scored += s to o.optString("id")
            if (s > bestScore) {
                best = o; bestScore = s
            }
        }
        val rec = best ?: return null
        val cand = parseRecording(rec, q.album)
        cand.mbRecordingIds = scored.sortedByDescending { it.first }.take(4).map { it.second }.filter { it.isNotBlank() }

        // genres: التسجيل + الـ release group + الفنان (كل واحد ليه طلب)
        val genres = mutableListOf<String>()
        mbGet("recording/${cand.mbRecordingId}?inc=genres")?.let { genres += mbGenres(it) }
        pickRelease(rec, q.album)?.optJSONObject("release-group")?.optString("id")?.nullIfBlank()?.let {
            mbGet("release-group/$it?inc=genres")?.let { j -> genres += mbGenres(j) }
        }
        rec.optJSONArray("artist-credit")?.optJSONObject(0)?.optJSONObject("artist")
            ?.optString("id")?.nullIfBlank()?.let {
                mbGet("artist/$it?inc=genres")?.let { j -> genres += mbGenres(j) }
            }
        cand.genres = genres
        return cand
    }

    private fun parseRecording(rec: JSONObject, wantedAlbum: String?): TagCandidate {
        val rel = pickRelease(rec, wantedAlbum)
        val media = rel?.optJSONArray("media")?.optJSONObject(0)
        val trackNo = media?.optJSONArray("track")?.optJSONObject(0)?.optString("number")
            ?.takeIf { it.all(Char::isDigit) }
        return TagCandidate(
            source = "MusicBrainz",
            title = rec.optString("title").nullIfBlank(),
            artist = creditName(rec),
            album = rel?.optString("title").nullIfBlank(),
            year = rel?.optString("date")?.take(4).nullIfBlank(),
            trackNumber = trackNo.nullIfBlank(),
            trackTotal = media?.optInt("track-count")?.positiveOrNull(),
            discNumber = media?.optInt("position")?.positiveOrNull(),
            mbRecordingId = rec.optString("id").nullIfBlank(),
            mbReleaseId = rel?.optString("id").nullIfBlank()
        )
    }

    private fun pickRelease(rec: JSONObject, wantedAlbum: String?): JSONObject? {
        val releases = rec.optJSONArray("releases") ?: return null
        if (!wantedAlbum.isNullOrBlank()) {
            for (i in 0 until releases.length()) {
                val r = releases.optJSONObject(i) ?: continue
                if (similar(wantedAlbum, r.optString("title")) > 0) return r
            }
        }
        return releases.optJSONObject(0)
    }

    private fun creditName(rec: JSONObject): String? {
        val credits = rec.optJSONArray("artist-credit") ?: return null
        val sb = StringBuilder()
        for (i in 0 until credits.length()) {
            val c = credits.optJSONObject(i) ?: continue
            sb.append(c.optString("name")).append(c.optString("joinphrase"))
        }
        return sb.toString().nullIfBlank()
    }

    private fun mbGenres(json: JSONObject): List<String> {
        val arr = json.optJSONArray("genres") ?: return emptyList()
        val list = mutableListOf<Pair<String, Int>>()
        for (i in 0 until arr.length()) {
            val g = arr.optJSONObject(i) ?: continue
            list += g.optString("name") to g.optInt("count")
        }
        return list.sortedByDescending { it.second }.take(4).map { it.first }.filter { it.isNotBlank() }
    }

    private suspend fun composerOfAny(recordingIds: List<String>): String? {
        for (id in recordingIds) {
            composerOf(id)?.let { return it }
        }
        return null
    }

    /** الملحن من MusicBrainz: recording -> work -> علاقات composer. */
    private suspend fun composerOf(recordingId: String): String? {
        val rels = mbGet("recording/$recordingId?inc=work-rels")?.optJSONArray("relations") ?: return null
        var workId: String? = null
        for (i in 0 until rels.length()) {
            val r = rels.optJSONObject(i) ?: continue
            if (r.optString("target-type") == "work") {
                workId = r.optJSONObject("work")?.optString("id").nullIfBlank()
                if (workId != null) break
            }
        }
        val work = mbGet("work/${workId ?: return null}?inc=artist-rels") ?: return null
        val relations = work.optJSONArray("relations") ?: return null
        fun names(type: String): List<String> {
            val out = mutableListOf<String>()
            for (i in 0 until relations.length()) {
                val r = relations.optJSONObject(i) ?: continue
                if (r.optString("type") == type) {
                    r.optJSONObject("artist")?.optString("name").nullIfBlank()?.let { out += it }
                }
            }
            return out.distinct()
        }
        return names("composer").ifEmpty { names("writer") }.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    // ───────────────────────── AcoustID (بصمة صوتية) ─────────────────────────

    private suspend fun identifyByFingerprint(q: TagQuery, fingerprinter: AudioFingerprinter): TagCandidate? {
        if (TagSourcesConfig.ACOUSTID_API_KEY.isBlank()) return null
        val path = q.filePath ?: return null
        val fp = try {
            fingerprinter.fingerprint(path, q.durationSec)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return null

        val body = "client=${enc(TagSourcesConfig.ACOUSTID_API_KEY)}&meta=recordingids" +
                "&duration=${fp.durationSec}&fingerprint=${enc(fp.fingerprint)}"
        val results = post("https://api.acoustid.org/v2/lookup", body)?.optJSONArray("results") ?: return null

        var recordingId: String? = null
        var bestScore = 0.8 // أقل من كده نعتبره مش مطابق
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            val score = r.optDouble("score", 0.0)
            val id = r.optJSONArray("recordings")?.optJSONObject(0)?.optString("id").nullIfBlank()
            if (id != null && score >= bestScore) {
                bestScore = score; recordingId = id
            }
        }
        val rec = mbGet("recording/${recordingId ?: return null}?inc=artists+releases+release-groups") ?: return null
        return parseRecording(rec, q.album)
    }

    // ───────────────────────── Last.fm ─────────────────────────

    private suspend fun lastFm(q: TagQuery): TagCandidate? {
        val key = LastFmBiographyFetcher.API_KEY
        if (key.isBlank() || q.artist.isBlank()) return null
        val a = enc(q.artist)
        val t = enc(q.title)
        val common = "&api_key=$key&format=json&autocorrect=1"

        val trackTags = get("${LASTFM_URL}?method=track.gettoptags&artist=$a&track=$t$common")
        val artistTags = get("${LASTFM_URL}?method=artist.gettoptags&artist=$a$common")
        val info = get("${LASTFM_URL}?method=track.getinfo&artist=$a&track=$t$common")

        val artistNorm = norm(q.artist)
        val genres = lastFmTags(trackTags, 40, 3, artistNorm) + lastFmTags(artistTags, 50, 2, artistNorm)
        val album = info?.optJSONObject("track")?.optJSONObject("album")
        val albumTitle = album?.optString("title").nullIfBlank()
        val position = album?.optJSONObject("@attr")?.optString("position").nullIfBlank()
        if (genres.isEmpty() && albumTitle == null) return null
        return TagCandidate(source = "Last.fm", album = albumTitle, trackNumber = position, genres = genres)
    }

    private val lastFmNoise = setOf(
        "seen live", "favorites", "favourites", "favorite", "favourite", "love", "loved", "albums i own",
        "male vocalists", "female vocalists", "good", "awesome", "beautiful", "best", "my music",
        "spotify", "owned", "check out", "under 2000 listeners", "all", "music", "usa", "uk"
    )

    private fun lastFmTags(json: JSONObject?, minCount: Int, max: Int, artistNorm: String): List<String> {
        val arr = json?.optJSONObject("toptags")?.optJSONArray("tag") ?: return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name").trim()
            val n = name.lowercase(Locale.ROOT)
            if (o.optInt("count") < minCount) continue
            if (n in lastFmNoise) continue
            if (Regex("""^(\d{4}s?|\d{2}s)$""").matches(n)) continue
            if (artistNorm.isNotEmpty() && norm(name) == artistNorm) continue
            out += name
            if (out.size >= max) break
        }
        return out
    }

    // ───────────────────────── Discogs ─────────────────────────

    private suspend fun discogs(q: TagQuery): TagCandidate? {
        val token = TagSourcesConfig.DISCOGS_TOKEN
        if (token.isBlank() || q.artist.isBlank()) return null
        val url = "https://api.discogs.com/database/search?type=release&artist=${enc(q.artist)}" +
                "&track=${enc(q.title)}&per_page=5&token=${enc(token)}"
        val results = get(url)?.optJSONArray("results") ?: return null
        val artistNorm = norm(q.artist)
        for (i in 0 until results.length()) {
            val o = results.optJSONObject(i) ?: continue
            // العنوان بيجي "Artist - Album"
            if (artistNorm.isNotEmpty() && !norm(o.optString("title")).contains(artistNorm)) continue
            val genres = mutableListOf<String>()
            o.optJSONArray("style")?.let { a -> for (k in 0 until a.length()) genres += a.optString(k) }
            o.optJSONArray("genre")?.let { a -> for (k in 0 until a.length()) genres += a.optString(k) }
            return TagCandidate(
                source = "Discogs",
                year = o.optString("year").nullIfBlank(),
                coverUrl = null,
                genres = genres,
                discogsReleaseId = o.optLong("id")
            )
        }
        return null
    }

    /** الملحن من credits بتاعة Discogs: على مستوى التراك الأول، وبعدين الإصدار لو صغير (سينجل). */
    private suspend fun discogsComposer(releaseId: Long, title: String?): String? {
        val token = TagSourcesConfig.DISCOGS_TOKEN
        if (token.isBlank()) return null
        val rel = get("https://api.discogs.com/releases/$releaseId?token=${enc(token)}") ?: return null
        val roleRegex = Regex("written|composed|music by|songwriter|words by", RegexOption.IGNORE_CASE)
        fun creditNames(arr: org.json.JSONArray?): List<String> {
            val out = mutableListOf<String>()
            if (arr == null) return out
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                if (roleRegex.containsMatchIn(c.optString("role"))) {
                    c.optString("name").replace(Regex("\\s*\\(\\d+\\)$"), "").trim()
                        .takeIf { it.isNotEmpty() }?.let { out += it }
                }
            }
            return out.distinct()
        }
        val tracks = rel.optJSONArray("tracklist")
        if (tracks != null && !title.isNullOrBlank()) {
            for (i in 0 until tracks.length()) {
                val t = tracks.optJSONObject(i) ?: continue
                if (similar(title, t.optString("title")) > 0) {
                    creditNames(t.optJSONArray("extraartists")).takeIf { it.isNotEmpty() }
                        ?.let { return it.joinToString(", ") }
                }
            }
        }
        if ((tracks?.length() ?: 0) <= 3) {
            creditNames(rel.optJSONArray("extraartists")).takeIf { it.isNotEmpty() }
                ?.let { return it.joinToString(", ") }
        }
        return null
    }

    // ───────────────────────── TheAudioDB ─────────────────────────

    private suspend fun audioDb(q: TagQuery): TagCandidate? {
        if (q.artist.isBlank()) return null
        val url = "https://www.theaudiodb.com/api/v1/json/${TagSourcesConfig.AUDIODB_KEY}/searchtrack.php" +
                "?s=${enc(q.artist)}&t=${enc(q.title)}"
        val tracks = get(url)?.optJSONArray("track") ?: return null
        val o = tracks.optJSONObject(0) ?: return null
        if (matchScore(q, o.optString("strTrack"), o.optString("strArtist"), o.optString("strAlbum")) < 0) return null
        return TagCandidate(
            source = "TheAudioDB",
            title = o.optString("strTrack").nullIfBlank(),
            album = o.optString("strAlbum").nullIfBlank(),
            artist = o.optString("strArtist").nullIfBlank(),
            trackNumber = o.optString("intTrackNumber").nullIfBlank()?.takeIf { it != "0" },
            genres = listOfNotNull(
                o.optString("strGenre").nullIfBlank(),
                o.optString("strStyle").nullIfBlank()
            )
        )
    }

    // ───────────────────────── دمج الـ genres ─────────────────────────

    private val genreAliases = mapOf(
        "hip hop" to "Hip-Hop", "hiphop" to "Hip-Hop", "hip-hop" to "Hip-Hop",
        "rap" to "Rap", "rnb" to "R&B", "r&b" to "R&B", "r and b" to "R&B",
        "rhythm and blues" to "R&B", "kpop" to "K-Pop", "k pop" to "K-Pop", "k-pop" to "K-Pop",
        "electronica" to "Electronic", "edm" to "EDM", "alt rock" to "Alternative Rock",
        "alt-rock" to "Alternative Rock", "indie" to "Indie", "singer songwriter" to "Singer-Songwriter",
        "singer-songwriter" to "Singer-Songwriter", "synthpop" to "Synth-Pop", "synth pop" to "Synth-Pop"
    )
    private val arabicScript = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\u08A0-\\u08FF\\uFB50-\\uFDFF\\uFE70-\\uFEFF]")
    private val genreBlacklist = setOf("music", "unknown", "other", "various", "genre", "n/a", "none", "audiobooks")

    /**
     * @param lists نتايج المصادر بترتيب الأفضل للأسوأ.
     *
     * الخوارزمية:
     *  1) المصادر اللي بترجّع genre واحدة: ناخدهم كلهم (من غير تكرار).
     *  2) المصادر اللي بترجّع أكتر من واحدة: ناخد أول genre من كل مصدر، ولو متكررة ناخد اللي بعدها
     *     من نفس المصدر.
     *  3) لو لسه مكملناش [TagSourcesConfig.MAX_GENRES]، نكرر الدور على المصادر المتعددة (التانية، فالتالتة...)
     *     لحد ما نكمل أو المصادر تخلص.
     */
    fun mergeGenres(lists: List<List<String>>): List<String> {
        val max = TagSourcesConfig.MAX_GENRES
        val result = LinkedHashMap<String, String>() // lowercase -> للعرض

        fun add(g: String): Boolean {
            if (result.size >= max) return false
            return result.putIfAbsent(g.lowercase(Locale.ROOT), g) == null
        }

        val singles = lists.filter { it.size == 1 }
        val multis = lists.filter { it.size > 1 }.map { normalizeGenres(it) }.filter { it.isNotEmpty() }

        // 1) المصادر أحادية الـ genre
        for (list in singles) for (g in normalizeGenres(list)) add(g)

        // 2) و 3) أدوار على المصادر المتعددة، كل مصدر عنده مؤشر بيتقدم
        val pointers = IntArray(multis.size)
        while (result.size < max && multis.indices.any { pointers[it] < multis[it].size }) {
            for (i in multis.indices) {
                if (result.size >= max) break
                // خد أول genre مش متكررة من المصدر ده
                while (pointers[i] < multis[i].size) {
                    val g = multis[i][pointers[i]++]
                    if (add(g)) break
                }
            }
        }
        return result.values.toList()
    }

    fun normalizeGenres(raw: List<String>): List<String> {
        val out = mutableListOf<String>()
        for (item in raw) {
            val protectedItem = item.replace("singer/songwriter", "singer-songwriter", ignoreCase = true)
            for (part in protectedItem.split(',', ';', '/')) {
                val cleaned = part.trim().replace(Regex("\\s+"), " ")
                if (cleaned.isEmpty()) continue
                val key = cleaned.lowercase(Locale.ROOT)
                if (key in genreBlacklist) continue
                if (arabicScript.containsMatchIn(cleaned)) continue // بنتجاهل أي genre مكتوبة بالعربي
                out += genreAliases[key] ?: titleCase(cleaned)
            }
        }
        return out.distinctBy { it.lowercase(Locale.ROOT) }
    }

    private fun titleCase(s: String): String {
        val sb = StringBuilder()
        var upperNext = true
        for (ch in s) {
            sb.append(if (upperNext && ch.isLetter()) ch.titlecaseChar() else ch)
            upperNext = ch == ' ' || ch == '-'
        }
        return sb.toString()
    }

    // ───────────────────────── مطابقة الأسماء ─────────────────────────

    private fun norm(s: String): String = s.lowercase(Locale.ROOT)
        .replace(Regex("\\(.*?\\)|\\[.*?]"), " ")
        .replace(Regex("\\s+-\\s+(single|ep|remaster.*|.*version|.*edition)\\s*$"), "")
        .replace(Regex("[^\\p{L}\\p{N}]+"), "")

    /** 2 = متطابق، 1 = واحد جوه التاني بنسبة طول مقبولة، 0 = مش متطابق */
    private fun similar(a: String, b: String): Int {
        val x = norm(a)
        val y = norm(b)
        if (x.isEmpty() || y.isEmpty()) return 0
        if (x == y) return 2
        if (x.contains(y) || y.contains(x)) {
            val ratio = minOf(x.length, y.length).toDouble() / maxOf(x.length, y.length)
            if (ratio >= 0.6) return 1
        }
        return 0
    }

    private fun artistSimilar(query: String, candidate: String?): Int {
        if (query.isBlank()) return 1
        val c = norm(candidate.orEmpty())
        if (c.isEmpty()) return 0
        val tokens = query.split(Regex("""[,&;/]|\bfeat\.?\b|\bft\.?\b|\band\b""", RegexOption.IGNORE_CASE))
            .map { norm(it) }.filter { it.isNotEmpty() } + norm(query)
        var best = 0
        for (t in tokens) {
            val s = when {
                t == c -> 2
                c.contains(t) || t.contains(c) -> 1
                else -> 0
            }
            if (s > best) best = s
        }
        return best
    }

    /** -1 = مش مطابق. أعلى = أحسن. */
    private fun matchScore(q: TagQuery, title: String?, artist: String?, album: String?): Int {
        val t = similar(q.title, title.orEmpty())
        if (t == 0) return -1
        val a = artistSimilar(q.artist, artist)
        if (a == 0) return -1
        var score = t * 2 + a * 2
        if (!q.album.isNullOrBlank() && similar(q.album, album.orEmpty()) > 0) score += 2
        return score
    }

    // ───────────────────────── HTTP ─────────────────────────

    private suspend fun get(url: String, retry503: Boolean = false): JSONObject? = withContext(Dispatchers.IO) {
        try {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                requestMethod = "GET"
                setRequestProperty("User-Agent", TagSourcesConfig.USER_AGENT)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Accept-Language", "en-US,en;q=0.9") // عشان الـ genres تيجي بالإنجليزي
            }
            try {
                val code = c.responseCode
                when {
                    code in 200..299 -> JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                    code == 503 && retry503 -> {
                        c.disconnect()
                        delay(1500)
                        return@withContext get(url, retry503 = false)
                    }
                    else -> null
                }
            } finally {
                c.disconnect()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun post(url: String, formBody: String): JSONObject? = withContext(Dispatchers.IO) {
        try {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 10000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("User-Agent", TagSourcesConfig.USER_AGENT)
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            try {
                c.outputStream.use { it.write(formBody.toByteArray(Charsets.UTF_8)) }
                if (c.responseCode !in 200..299) null
                else JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            } finally {
                c.disconnect()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
    private fun clean(s: String): String = s.replace("\"", " ").trim()
    private fun String?.nullIfBlank(): String? = this?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
    private fun Int.positiveOrNull(): String? = takeIf { it > 0 }?.toString()
}
