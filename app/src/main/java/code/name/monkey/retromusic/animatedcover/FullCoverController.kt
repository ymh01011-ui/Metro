package code.name.monkey.retromusic.animatedcover

import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.ui.PlayerView
import androidx.preference.PreferenceManager
import code.name.monkey.retromusic.fragments.albums.AlbumDetailsFragment
import code.name.monkey.retromusic.fragments.player.PlayerAlbumCoverFragment
import code.name.monkey.retromusic.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * The ONLY place that decides what the player cover looks like: the square covers inside the
 * pager, or the full-screen looping video. Nothing else writes the alpha of either of them.
 *
 * The whole look comes from one number, the video's "presence" m (0..1):
 *
 *      m = videoLevel (animated)  x  how much of the screen shows pages that use this video (swipe)
 *
 *      m   0 ........... 0.5 ........... 1
 *      covers  visible -> gone
 *      video                  gone -> visible
 *
 * So a cover and the video can never be on screen at the same time, whatever happens: swipe,
 * next button, queue open/close, a lookup that ends late, or all of them interrupting each other.
 * Every change continues from the current value; nothing is ever restarted or jumps.
 *
 * What each song shows:
 *  - no video / still searching  -> its square cover (an old video leaves right away);
 *  - video already known         -> an empty stage for a moment, then the video; if it is slower
 *                                   than [GRACE_MS] the cover shows until the video is ready;
 *  - same video as the last song -> it just keeps playing, nothing moves;
 *  - queue open                  -> the (small) cover.
 *
 * Videos are shared with the album page: same per-album cache entry, same on-disk ExoPlayer
 * cache and same background download.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class FullCoverController(
    private val fragment: Fragment,
    private val container: View,
    private val videoView: PlayerView,
    private val covers: PlayerAlbumCoverFragment,
) {
    private class Video(val albumId: Long, val url: String)

    /** The video that is inside the player right now. */
    private class Loaded(val video: Video, val player: ExoPlayer) {
        var hasFrame = false
        var broken = false
    }

    private val context = container.context.applicationContext
    private val resolver = AnimatedCoverResolver.get(context)
    private var enabled = readEnabled()

    // ---- what we want / what we have
    private var song: Song? = null
    private var wanted: Video? = null // the current song's video (null = show the cover)
    private var loaded: Loaded? = null
    private var graceUntil = 0L // until then a known video may keep the stage empty
    private var lookupJob: Job? = null
    private val failedAlbums = HashSet<Long>()

    private var resumed = false
    private var queueOpen = false
    private var released = false

    // ---- animated values
    private var videoLevel = 0f
    private var onVideoPages = 1f // share of the screen showing pages that use the loaded video
    private var presence = 0f // m
    private val coverLevels = HashMap<Long, Float>() // song id -> level of its page's cover

    // ------------------------------------------------------------------ public

    /** True while the full-screen video is (about to be) the cover of the current song. */
    val isFull: Boolean
        get() = !queueOpen && (isReady() || isWaiting())

    /** Call when the current song changes (and once when the service connects). */
    fun onSongChanged(song: Song) {
        if (song.id == this.song?.id) return
        this.song = song
        select(song)
        invalidate()
    }

    /** The user turned the setting on/off. */
    fun refresh(song: Song) {
        enabled = readEnabled()
        failedAlbums.clear()
        this.song = null
        onSongChanged(song)
    }

    /** Queue / lyrics panel open: the small cover replaces the video. */
    fun setQueueOpen(open: Boolean, animate: Boolean = true) {
        if (queueOpen == open) return
        queueOpen = open
        if (!animate) {
            videoLevel = videoTarget()
            coverLevels.clear()
        }
        updatePlayback()
        applySheetMorph()
        invalidate()
    }

    fun onResume() {
        if (resumed) return
        resumed = true
        val current = song
        if (current != null) {
            val retry = failedAlbums.isNotEmpty() // the network may be back
            failedAlbums.clear()
            if (retry && wanted == null) select(current)
            if (wanted != null) {
                graceUntil = SystemClock.uptimeMillis() + GRACE_MS
                coverLevels.remove(current.id) // start empty, without a visible fade
            }
        }
        invalidate()
    }

    fun onPause() {
        resumed = false
        releasePlayer() // frees the decoder
        videoLevel = 0f
        render(0f)
    }

    fun release() {
        released = true
        covers.onCoverPagesChanged = null
        container.removeCallbacks(frame)
        container.removeOnAttachStateChangeListener(attachListener)
        container.viewTreeObserver.removeOnPreDrawListener(preDraw)
        lookupJob?.cancel()
        lookupJob = null
        miniCard = null
        releasePlayer()
    }

    // ------------------------------------------------------------------ choosing the video

    private fun select(song: Song) {
        lookupJob?.cancel()
        lookupJob = null
        wanted = null
        graceUntil = 0L

        if (!enabled || song.albumId < 0 || song.albumId in failedAlbums) return

        val url = AlbumDetailsFragment.sharedEntry(context, song.albumId)?.url
        if (url != null) {
            AlbumDetailsFragment.sharedEnsureDownloaded(context, song.albumId)
            wanted = Video(song.albumId, url)
            graceUntil = SystemClock.uptimeMillis() + GRACE_MS
        } else if (!AlbumDetailsFragment.sharedKnownNoVideo(context, song.albumId)) {
            lookup(song) // the cover stays on screen while searching
        }
    }

    private fun lookup(song: Song) {
        lookupJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val cover = resolver.resolve(song.title, song.artistName, song.albumName)
                ?: return@launch
            val master = cover.tallUrl ?: cover.squareUrl
            val width = context.resources.displayMetrics.widthPixels
            val variant = withContext(Dispatchers.IO) {
                AlbumDetailsFragment.sharedResolveVariant(master, width)
            }
            if (this@FullCoverController.song?.id != song.id) return@launch
            // Stores it in the album cache (the album page will see it) and starts the download.
            val url = AlbumDetailsFragment.sharedStoreFound(context, song.albumId, variant)
            wanted = Video(song.albumId, url)
            invalidate()
        }
    }

    private fun Video.sameAs(other: Video) = albumId == other.albumId || url == other.url

    private fun isReady(): Boolean {
        val want = wanted ?: return false
        val have = loaded ?: return false
        return have.hasFrame && !have.broken && have.video.sameAs(want)
    }

    private fun isWaiting() =
        wanted != null && !isReady() && SystemClock.uptimeMillis() < graceUntil

    /** A video is known for this song, so its page must not flash the cover. */
    private fun expectsVideo(song: Song): Boolean {
        if (!enabled || song.albumId < 0 || song.albumId in failedAlbums) return false
        return AlbumDetailsFragment.sharedEntry(context, song.albumId)?.url != null
    }

    private fun usesLoadedVideo(song: Song): Boolean {
        val video = loaded?.video ?: return false
        return song.albumId == video.albumId ||
            AlbumDetailsFragment.sharedEntry(context, song.albumId)?.url == video.url
    }

    // ------------------------------------------------------------------ frames

    private var frameScheduled = false
    private var lastFrameTime = 0L

    private val frame = Runnable {
        frameScheduled = false
        if (released) return@Runnable
        val now = SystemClock.uptimeMillis()
        // capped: a slow frame (decoder start-up) must not make the fade jump
        val dt = (now - lastFrameTime).coerceIn(0L, MAX_FRAME_MS).toFloat()
        lastFrameTime = now
        syncPlayer()
        if (render(dt)) scheduleFrame()
    }

    // Runs right before every drawn frame, so a page that was just created or moved by the
    // finger already has the right alpha the first time it is seen.
    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        if (!released && render(0f)) invalidate()
        true
    }

    // The listener lives exactly as long as the view is in a window (a fragment's view is
    // detached before onDestroyView, too late to unregister from release() alone)
    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            v.viewTreeObserver.addOnPreDrawListener(preDraw)
        }

        override fun onViewDetachedFromWindow(v: View) {
            v.viewTreeObserver.removeOnPreDrawListener(preDraw)
        }
    }

    private fun invalidate() {
        if (released || frameScheduled) return
        lastFrameTime = SystemClock.uptimeMillis()
        scheduleFrame()
    }

    private fun scheduleFrame() {
        if (frameScheduled) return
        frameScheduled = true
        container.postOnAnimation(frame)
    }

    private fun videoTarget() = if (!queueOpen && isReady()) 1f else 0f

    private fun approach(value: Float, target: Float, dt: Float, duration: Float): Float =
        if (value < target) (value + dt / duration).coerceAtMost(target)
        else (value - dt / duration).coerceAtLeast(target)

    /** 0 up to the middle, then a smooth ramp to 1. */
    private fun upperHalf(x: Float): Float {
        val t = ((x - 0.5f) * 2f).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Advances every value by [dt] ms and draws it. Returns true while something is moving. */
    private fun render(dt: Float): Boolean {
        // 1) where the swipe is
        var pages = 0
        var share = 0f
        var coverOnScreen = false
        covers.forEachCoverPage { pageSong, _, offset ->
            pages++
            val visible = (1f - abs(offset)).coerceAtLeast(0f)
            if (usesLoadedVideo(pageSong)) share += visible
            if (visible > 0f && (coverLevels[pageSong.id] ?: 0f) > 0f) coverOnScreen = true
        }
        if (pages > 0) onVideoPages = share.coerceAtMost(1f)

        // 2) the video's level
        val target = videoTarget()
        // The first half of the way up shows nothing but the covers leaving: skip it when there
        // is no cover to leave, so the video does not arrive late.
        if (target == 1f && videoLevel < 0.5f && pages > 0 && !coverOnScreen) videoLevel = 0.5f
        // Swiped completely away: it is invisible already, so the next video need not wait.
        if (target == 0f && pages > 0 && onVideoPages <= 0f) videoLevel = 0f
        videoLevel = approach(
            videoLevel, target, dt, if (target > videoLevel) VIDEO_IN_MS else VIDEO_OUT_MS
        )

        presence = videoLevel * onVideoPages
        val videoAlpha = upperHalf(presence)
        val coverGate = upperHalf(1f - presence)
        if (container.alpha != videoAlpha) container.alpha = videoAlpha

        // 3) the covers
        var coversMoving = false
        val currentId = song?.id
        val ready = isReady()
        val waiting = isWaiting()
        covers.forEachCoverPage { pageSong, image, offset ->
            val old = coverLevels[pageSong.id]
            val wantedLevel: Float = when {
                queueOpen -> 1f
                pageSong.id != currentId -> if (expectsVideo(pageSong)) 0f else 1f
                // the gate hides it first; only then is its level dropped
                ready -> if (coverGate == 0f) 0f else old ?: 0f
                waiting -> 0f
                else -> 1f
            }
            val level = when {
                // new page, or nobody can see the change: no animation needed
                old == null || coverGate == 0f || abs(offset) >= 1f -> wantedLevel
                else -> approach(old, wantedLevel, dt, COVER_FADE_MS)
            }
            coverLevels[pageSong.id] = level
            if (level != wantedLevel) coversMoving = true
            val alpha = level * coverGate
            if (image.alpha != alpha) image.alpha = alpha
        }

        val active = isFull || videoAlpha > 0f
        if (active != morphActive) applySheetMorph()

        return videoLevel != target || coversMoving || waiting || playerNeedsSync()
    }

    // ------------------------------------------------------------------ player

    private fun playerNeedsSync(): Boolean {
        val want = wanted
        val have = loaded
        // the player is only changed while the video is completely invisible
        if (videoLevel > 0f) return false
        if (have != null && (have.broken || want == null)) return true
        return resumed && want != null && (have == null || !have.video.sameAs(want))
    }

    private fun syncPlayer() {
        if (!playerNeedsSync()) {
            updatePlayback()
            return
        }
        releasePlayer()
        val want = wanted ?: return
        if (resumed) startVideo(want)
    }

    private fun updatePlayback() {
        val have = loaded ?: return
        val play = resumed && (!queueOpen || videoLevel > 0f)
        if (have.player.playWhenReady != play) have.player.playWhenReady = play
    }

    private fun startVideo(video: Video) {
        // Small buffers: the clip is short, muted and looped.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(2_000, 10_000, 500, 1_000)
            .build()
        // A fresh player for every video: a late event from the previous one can never be
        // mistaken for the new video's first frame.
        val exo = ExoPlayer.Builder(context).setLoadControl(loadControl).build()
        exo.volume = 0f
        exo.repeatMode = Player.REPEAT_MODE_ONE
        exo.trackSelectionParameters = exo.trackSelectionParameters
            .buildUpon()
            .setMaxVideoSize(1080, 1920)
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()
        val entry = Loaded(video, exo)
        exo.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (loaded !== entry) return
                entry.hasFrame = true
                invalidate()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (loaded === entry) onVideoFailed(entry, error)
            }
        })
        loaded = entry
        videoView.player = exo
        val source = HlsMediaSource.Factory(AlbumDetailsFragment.sharedCacheFactory(context))
            .createMediaSource(MediaItem.fromUri(video.url))
        exo.setMediaSource(source)
        exo.prepare()
        updatePlayback()
    }

    private fun onVideoFailed(entry: Loaded, error: PlaybackException) {
        entry.broken = true // fades out (if visible), then the player is freed
        val albumId = entry.video.albumId
        // A dead link (404/403) is forgotten so it gets fetched again next time.
        // Network errors keep the entry: the video may still be playable later/offline.
        if (error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) {
            AlbumDetailsFragment.sharedForget(context, albumId)
        }
        failedAlbums.add(albumId)
        song?.let { current ->
            if (current.albumId == albumId || wanted?.sameAs(entry.video) == true) {
                failedAlbums.add(current.albumId)
                wanted = null // the cover comes back
            }
        }
        invalidate()
    }

    private fun releasePlayer() {
        val have = loaded ?: return
        loaded = null
        videoView.player = null
        have.player.release()
    }

    private fun readEnabled(): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context).getBoolean(PREF_KEY, true)

    // ------------------------------------------------------------------ mini player <-> full

    // While the sheet opens, the WHOLE cover (video + fade) is scaled down uniformly to the mini
    // player's artwork and grows with the drag until it is 1:1 (Apple Music style). A centered
    // window (the outline) keeps it a rounded square at rest and opens it to the full cover.
    private val reveal = Rect()
    private val miniRect = Rect() // mini artwork, relative to the container's layout origin
    private var hasMiniRect = false
    private var revealRadius = 0f
    private val loc = IntArray(2)
    private val loc2 = IntArray(2)
    private var sheetProgress = 1f
    private var miniCard: View? = null
    private var morphActive = false

    /**
     * [p]: 0 = mini player, 1 = fully open. [miniCard]: the mini player's artwork card, used to
     * start the video exactly where that card is (may be null).
     */
    fun applySheetProgress(p: Float, miniCard: View?) {
        sheetProgress = p
        this.miniCard = miniCard
        applySheetMorph()
    }

    private fun applySheetMorph() {
        val p = sheetProgress
        val card = miniCard
        val w = container.width
        val h = container.height
        val density = container.resources.displayMetrics.density
        morphActive = isFull || container.alpha > 0f

        // Remember where the mini card is, relative to the container's LAYOUT origin (its parent's
        // screen position + left/top, so our own scale/translation never feed back into it).
        // Only while the card is shown: afterwards the remembered rect is used.
        val parent = container.parent as? View
        if (card != null && card.width > 0 && card.isShown && parent != null && w > 0) {
            parent.getLocationOnScreen(loc)
            card.getLocationOnScreen(loc2)
            val l = loc2[0] - loc[0] - container.left
            val t = loc2[1] - loc[1] - container.top
            miniRect.set(l, t, l + card.width, t + card.height)
            hasMiniRect = true
        }

        if (!morphActive || p >= 1f || w == 0 || h == 0) {
            if (container.scaleX != 1f || container.translationX != 0f || container.translationY != 0f) {
                container.scaleX = 1f
                container.scaleY = 1f
                container.translationX = 0f
                container.translationY = 0f
            }
            if (!reveal.isEmpty) {
                reveal.setEmpty()
                container.invalidateOutline()
            }
            return
        }
        if (!hasMiniRect) {
            val s = (36f * density).toInt()
            val m = (10f * density).toInt()
            miniRect.set(m, m, m + s, m + s)
            hasMiniRect = true
        }
        // same easing family as the choreographer's artwork: steady, lands with the sheet
        val t = p.coerceIn(0f, 1f)
        val e = 1f - Math.pow((1f - t).toDouble(), 1.25).toFloat()
        fun lerp(a: Float, b: Float) = a + (b - a) * e

        val cardW = miniRect.width().toFloat()
        val cardH = miniRect.height().toFloat()
        val s0 = cardW / w // the whole cover fits the card's width
        val s = lerp(s0, 1f)

        // Visible window in the container's own (unscaled) coordinates: a centered slice that is
        // exactly the card's shape at rest, opening up to the whole cover.
        val winH0 = cardH / s0
        val top0 = (h - winH0) / 2f
        val winTop = lerp(top0, 0f)
        val winBottom = lerp(top0 + winH0, h.toFloat())
        reveal.set(0, winTop.toInt(), w, winBottom.toInt())
        revealRadius = lerp(9f * density, 0f) / s // outline is scaled with the view

        container.scaleX = s
        container.scaleY = s
        // the window's top-left lands on the card's top-left at rest, on (0, 0) when open
        container.translationX = lerp(miniRect.left.toFloat(), 0f)
        container.translationY = lerp(miniRect.top.toFloat(), 0f) - winTop * s
        container.invalidateOutline()
    }

    // Last: everything it touches must already be initialised
    init {
        // No black shutter before a video's first frame
        videoView.setShutterBackgroundColor(Color.TRANSPARENT)
        container.alpha = 0f
        container.pivotX = 0f
        container.pivotY = 0f
        container.clipToOutline = true
        container.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) {
                if (reveal.isEmpty) o.setRect(0, 0, v.width, v.height)
                else o.setRoundRect(reveal, revealRadius)
            }
        }
        container.addOnAttachStateChangeListener(attachListener)
        if (container.isAttachedToWindow) attachListener.onViewAttachedToWindow(container)
        covers.onCoverPagesChanged = { invalidate() }
    }

    companion object {
        /** SharedPreferences key (boolean, default true) for the settings switch. */
        const val PREF_KEY = "animated_cover_enabled"

        // videoLevel 0 -> 1: first half the cover leaves, second half the video arrives
        private const val VIDEO_IN_MS = 520f
        private const val VIDEO_OUT_MS = 380f

        // a cover appearing (or leaving) on its own, with no video involved
        private const val COVER_FADE_MS = 240f

        // how long a known video may keep the stage empty before the cover is shown instead
        private const val GRACE_MS = 1_000L

        private const val MAX_FRAME_MS = 32L
    }
}
