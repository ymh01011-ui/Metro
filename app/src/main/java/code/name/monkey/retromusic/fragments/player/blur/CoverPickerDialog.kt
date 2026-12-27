package code.name.monkey.retromusic.fragments.player.blur

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.BundleCompat
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.animatedcover.AnimatedCoverResolver
import code.name.monkey.retromusic.animatedcover.CoverChoice
import code.name.monkey.retromusic.animatedcover.CoverChoiceStore
import code.name.monkey.retromusic.animatedcover.SpotifyCanvasResolver
import code.name.monkey.retromusic.animatedcover.VideoSource
import code.name.monkey.retromusic.animatedcover.VideoSources
import code.name.monkey.retromusic.fragments.albums.AlbumDetailsFragment
import code.name.monkey.retromusic.glide.RetroGlideExtension
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.network.TagMetadataFetcher
import code.name.monkey.retromusic.network.TagQuery
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs

/**
 * The cover picker of one song (long press on the cover), like the lock screen picker of iOS:
 * one card per look, swiped sideways, and a "+" card to upload a picture or a video.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class CoverPickerDialog : DialogFragment() {

    /** One card; a null [choice] is the "+" card. */
    private class Option(
        val choice: CoverChoice?,
        val label: String,
        val image: Any?,
        val videoUrl: String? = null,
    ) {
        val order get() = choice?.ordinal ?: CoverChoice.values().size
    }

    private lateinit var song: Song
    private val options = ArrayList<Option>()
    private var list: RecyclerView? = null
    private var progress: ProgressBar? = null

    private var player: ExoPlayer? = null
    private var playingView: PlayerView? = null
    private var userScrolled = false
    private var importing: Job? = null

    private val pickMedia = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importMedia(uri)
    }

    private val adapter = Adapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NO_TITLE, android.R.style.Theme_Translucent_NoTitleBar)
        song = BundleCompat.getParcelable(requireArguments(), ARG_SONG, Song::class.java)!!
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val context = inflater.context
        val dm = resources.displayMetrics
        fun dp(v: Int) = (v * dm.density).toInt()
        fun text(res: Int, size: Float, a: Float) = TextView(context).apply {
            setText(res)
            textSize = size
            alpha = a
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(24), dp(4), dp(24), dp(4))
        }

        val recycler = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
            adapter = this@CoverPickerDialog.adapter
            clipToPadding = false
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            val side = ((dm.widthPixels - cardWidth()) / 2 - dp(8)).coerceAtLeast(0)
            setPadding(side, 0, side, 0)
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_DRAGGING) userScrolled = true
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) playCentered()
                }

                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) = scaleCards()
            })
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                v.post {
                    scaleCards()
                    playCentered()
                }
            }
        }
        PagerSnapHelper().attachToRecyclerView(recycler)
        list = recycler
        val spinner = ProgressBar(context)
        progress = spinner

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(240, 14, 12, 14))
            setOnClickListener { dismiss() }
            addView(text(R.string.player_cover_picker_title, 20f, 1f))
            addView(recycler, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
            addView(text(R.string.cover_picker_hint, 13f, 0.6f))
            addView(spinner, LinearLayout.LayoutParams(dp(28), dp(28)).apply { topMargin = dp(8) })
        }
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        load()
    }

    override fun onResume() {
        super.onResume()
        list?.post { playCentered() }
    }

    override fun onPause() {
        super.onPause()
        releasePlayer()
    }

    override fun onDestroyView() {
        releasePlayer()
        list?.adapter = null
        list = null
        progress = null
        super.onDestroyView()
    }

    // ------------------------------------------------------------------ options

    private fun load() {
        val context = requireContext().applicationContext
        options.clear()
        adapter.notifyDataSetChanged()
        add(
            Option(
                CoverChoice.ORIGINAL, getString(R.string.cover_picker_original),
                RetroGlideExtension.getSongModel(song)
            )
        )
        addCustom()
        add(Option(null, getString(R.string.cover_picker_add), null))

        // each look shows up as soon as it is found
        var pending = 4
        fun search(block: suspend () -> Option?) {
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    block()?.let { add(it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // this look is simply not offered
                }
                if (--pending == 0) progress?.visibility = View.GONE
            }
        }
        search {
            spotifyImage(context)?.let { Option(CoverChoice.SPOTIFY_IMAGE, VideoSource.SPOTIFY.label, it) }
        }
        search {
            appleImage(context)?.let { Option(CoverChoice.APPLE_IMAGE, VideoSource.APPLE.label, it) }
        }
        search {
            SpotifyCanvasResolver.get(context)
                .resolve(song.title, song.artistName, song.albumName, song.duration)
                ?.let {
                    Option(
                        CoverChoice.SPOTIFY_VIDEO, videoLabel(VideoSource.SPOTIFY),
                        CoverChoiceStore.spotifyImage(context, song.id).takeIf { f -> f.exists() }
                            ?: RetroGlideExtension.getSongModel(song),
                        it
                    )
                }
        }
        search {
            appleVideo(context)?.let {
                Option(
                    CoverChoice.APPLE_VIDEO, videoLabel(VideoSource.APPLE),
                    CoverChoiceStore.appleImage(context, song.id).takeIf { f -> f.exists() }
                        ?: RetroGlideExtension.getSongModel(song),
                    it
                )
            }
        }
    }

    private fun videoLabel(source: VideoSource) =
        getString(R.string.cover_picker_video_of, source.label)

    private fun addCustom() {
        val custom = CoverChoiceStore.custom(requireContext(), song.id) ?: return
        add(
            Option(
                CoverChoice.CUSTOM, getString(R.string.cover_picker_mine), custom.file,
                if (custom.isVideo) Uri.fromFile(custom.file).toString() else null
            )
        )
    }

    private fun add(option: Option) {
        val index = options.indexOfFirst { it.order > option.order }.let { if (it < 0) options.size else it }
        options.add(index, option)
        adapter.notifyItemInserted(index)
        // until the user swipes, stay on the look the song has now
        if (!userScrolled) scrollTo(selected())
    }

    /** The picked look; without a pick, what the settings show. */
    private fun selected(): CoverChoice {
        val context = requireContext()
        CoverChoiceStore.choice(context, song.id)?.let { return it }
        for (source in VideoSources.active(context)) {
            val video = if (source == VideoSource.SPOTIFY) CoverChoice.SPOTIFY_VIDEO
            else CoverChoice.APPLE_VIDEO
            if (options.any { it.choice == video }) return video
        }
        return CoverChoice.ORIGINAL
    }

    private fun scrollTo(choice: CoverChoice) {
        val index = options.indexOfFirst { it.choice == choice }
        if (index < 0) return
        val manager = list?.layoutManager as? LinearLayoutManager ?: return
        manager.scrollToPositionWithOffset(index, 0)
        adapter.notifyDataSetChanged()
    }

    private suspend fun spotifyImage(context: Context): File? {
        val file = CoverChoiceStore.spotifyImage(context, song.id)
        if (file.exists()) return file
        val url = SpotifyCanvasResolver.get(context)
            .coverUrl(song.title, song.artistName, song.albumName, song.duration) ?: return null
        return download(url, file)
    }

    private suspend fun appleImage(context: Context): File? {
        val file = CoverChoiceStore.appleImage(context, song.id)
        if (file.exists()) return file
        val url = TagMetadataFetcher.appleCoverOptions(
            TagQuery(song.title, song.artistName, song.albumName), 1
        ).firstOrNull()?.fullUrl ?: return null
        return download(url, file)
    }

    private suspend fun download(url: String, target: File): File? = withContext(Dispatchers.IO) {
        if (!url.startsWith("https://")) return@withContext null
        val part = File(target.path + ".part")
        try {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 8000
            connection.readTimeout = 15000
            try {
                if (connection.responseCode != 200) return@withContext null
                connection.inputStream.use { input -> part.outputStream().use { input.copyTo(it) } }
            } finally {
                connection.disconnect()
            }
            target.takeIf { part.renameTo(it) }
        } finally {
            part.delete()
        }
    }

    private suspend fun appleVideo(context: Context): String? {
        if (song.albumId < 0) return null
        AlbumDetailsFragment.sharedEntry(context, song.albumId)?.url?.let { return it }
        if (AlbumDetailsFragment.sharedKnownNoVideo(context, song.albumId)) return null
        val cover = AnimatedCoverResolver.get(context)
            .resolve(song.title, song.artistName, song.albumName) ?: return null
        val width = context.resources.displayMetrics.widthPixels
        val variant = withContext(Dispatchers.IO) {
            AlbumDetailsFragment.sharedResolveVariant(cover.tallUrl ?: cover.squareUrl, width)
        }
        return AlbumDetailsFragment.sharedStoreFound(context, song.albumId, variant)
    }

    // ------------------------------------------------------------------ choosing

    private fun choose(option: Option) {
        val choice = option.choice
        if (choice == null) {
            if (importing?.isActive != true) pickMedia.launch(arrayOf("image/*", "video/*"))
            return
        }
        val context = requireContext()
        CoverChoiceStore.setChoice(context, song.id, choice)
        if (choice == CoverChoice.APPLE_VIDEO) {
            AlbumDetailsFragment.sharedEnsureDownloaded(context, song.albumId)
        }
        finish()
    }

    private fun finish() {
        setFragmentResult(REQUEST_KEY, bundleOf(RESULT_SONG_ID to song.id))
        dismissAllowingStateLoss()
    }

    private fun confirmRemove() {
        MaterialAlertDialogBuilder(requireActivity())
            .setMessage(R.string.cover_picker_remove)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                releasePlayer()
                CoverChoiceStore.removeCustom(requireContext(), song.id)
                options.removeAll { it.choice == CoverChoice.CUSTOM }
                adapter.notifyDataSetChanged()
                setFragmentResult(REQUEST_KEY, bundleOf(RESULT_SONG_ID to song.id))
            }
            .show()
    }

    private fun importMedia(uri: Uri) {
        val context = requireContext().applicationContext
        // lifecycleScope of the fragment: the result may arrive before the view is back
        importing = lifecycleScope.launch {
            val error = withContext(Dispatchers.IO) {
                try {
                    store(context, uri)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    R.string.cover_picker_failed
                }
            }
            if (error == null) finish()
            else Toast.makeText(context, error, Toast.LENGTH_LONG).show()
        }
    }

    /** Copies the file into the app and selects it; returns the message of what went wrong. */
    private fun store(context: Context, uri: Uri): Int? {
        val type = context.contentResolver.getType(uri).orEmpty()
        val isVideo = type.startsWith("video/")
        val name = "${song.id}_mine_${System.currentTimeMillis()}" + if (isVideo) ".video" else ".jpg"
        val file = File(CoverChoiceStore.dir(context), name)
        var fullScreen = true
        if (isVideo) {
            // checked before copying: a long video may be very large
            val retriever = MediaMetadataRetriever()
            val duration = try {
                retriever.setDataSource(context, uri)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            } finally {
                retriever.release()
            } ?: return R.string.cover_picker_failed
            if (duration > song.duration) return R.string.cover_picker_too_long
            val input = context.contentResolver.openInputStream(uri) ?: return R.string.cover_picker_failed
            var copied = false
            try {
                input.use { from -> file.outputStream().use { from.copyTo(it) } }
                copied = true
            } finally {
                if (!copied) file.delete()
            }
        } else {
            // Glide turns the picture the way the camera held it, and keeps it a sane size
            val target = Glide.with(context).asBitmap().load(uri)
                .downsample(DownsampleStrategy.AT_MOST).submit(2160, 2160)
            try {
                val bitmap = target.get()
                fullScreen = bitmap.height > bitmap.width * 1.2f
                file.outputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, it)
                }
            } finally {
                Glide.with(context).clear(target)
            }
        }
        CoverChoiceStore.setCustom(context, song.id, file, isVideo, fullScreen)
        return null
    }

    // ------------------------------------------------------------------ cards

    private fun cardWidth(): Int {
        val dm = resources.displayMetrics
        return minOf(dm.widthPixels * 0.6f, dm.heightPixels * 0.62f / CARD_RATIO).toInt()
    }

    private fun centered(): View? {
        val rv = list ?: return null
        return (0 until rv.childCount).map { rv.getChildAt(it) }
            .minByOrNull { abs((it.left + it.right) / 2 - rv.width / 2) }
    }

    private fun scaleCards() {
        val rv = list ?: return
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            val away = abs((child.left + child.right) / 2f - rv.width / 2f) / child.width.coerceAtLeast(1)
            val scale = 1f - 0.1f * away.coerceAtMost(1f)
            child.scaleX = scale
            child.scaleY = scale
        }
    }

    /** Only the card in the middle plays its video. */
    private fun playCentered() {
        val rv = list ?: return
        if (!isResumed) return
        val card = centered() ?: return releasePlayer()
        val option = options.getOrNull(rv.getChildAdapterPosition(card))
        val view = card.findViewById<PlayerView>(R.id.video)
        val url = option?.videoUrl ?: return releasePlayer()
        if (playingView === view && player?.currentMediaItem?.localConfiguration?.uri.toString() == url) return
        releasePlayer()
        val context = requireContext()
        val factory = when (option.choice) {
            CoverChoice.CUSTOM -> ProgressiveMediaSource.Factory(DefaultDataSource.Factory(context))
            CoverChoice.SPOTIFY_VIDEO ->
                ProgressiveMediaSource.Factory(AlbumDetailsFragment.sharedCacheFactory(context))
            else -> HlsMediaSource.Factory(AlbumDetailsFragment.sharedCacheFactory(context))
        }
        val exo = ExoPlayer.Builder(context).build()
        exo.volume = 0f
        exo.repeatMode = Player.REPEAT_MODE_ONE
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setMaxVideoSize(720, 1280).build()
        view.player = exo
        view.visibility = View.VISIBLE
        exo.setMediaSource(factory.createMediaSource(MediaItem.fromUri(url)))
        exo.prepare()
        exo.play()
        player = exo
        playingView = view
    }

    private fun releasePlayer() {
        playingView?.let {
            it.player = null
            it.visibility = View.INVISIBLE
        }
        playingView = null
        player?.release()
        player = null
    }

    private class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val card: FrameLayout = view.findViewById(R.id.card)
        val image: ImageView = view.findViewById(R.id.image)
        val plus: TextView = view.findViewById(R.id.plus)
        val check: ImageView = view.findViewById(R.id.check)
        val touch: View = view.findViewById(R.id.touch)
        val label: TextView = view.findViewById(R.id.label)
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = options.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_cover_picker, parent, false)
            val d = parent.resources.displayMetrics.density
            val margin = (8 * d).toInt()
            (view.layoutParams as ViewGroup.MarginLayoutParams).setMargins(margin, 0, margin, 0)
            return Holder(view).also { holder ->
                holder.card.layoutParams = holder.card.layoutParams.apply {
                    width = cardWidth()
                    height = (width * CARD_RATIO).toInt()
                }
                holder.card.setBackgroundColor(Color.argb(30, 255, 255, 255))
                holder.card.outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: Outline) {
                        outline.setRoundRect(0, 0, v.width, v.height, 24 * d)
                    }
                }
                holder.card.clipToOutline = true
            }
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val option = options[position]
            holder.label.text = option.label
            holder.plus.visibility = if (option.choice == null) View.VISIBLE else View.GONE
            holder.check.visibility =
                if (option.choice != null && option.choice == selected()) View.VISIBLE else View.GONE
            if (option.image == null) {
                Glide.with(holder.image).clear(holder.image)
                holder.image.setImageDrawable(null)
            } else {
                Glide.with(holder.image).load(option.image).centerCrop().into(holder.image)
            }
            holder.touch.contentDescription = option.label
            holder.touch.setOnClickListener { choose(option) }
            if (option.choice == CoverChoice.CUSTOM) {
                holder.touch.setOnLongClickListener {
                    confirmRemove()
                    true
                }
            } else {
                holder.touch.setOnLongClickListener(null)
                holder.touch.isLongClickable = false
            }
        }
    }

    companion object {
        const val TAG = "cover_picker"
        const val REQUEST_KEY = "cover_choice_changed"
        const val RESULT_SONG_ID = "song_id"
        private const val ARG_SONG = "song"
        private const val CARD_RATIO = 1.9f

        fun newInstance(song: Song) = CoverPickerDialog().apply {
            arguments = bundleOf(ARG_SONG to song)
        }
    }
}
