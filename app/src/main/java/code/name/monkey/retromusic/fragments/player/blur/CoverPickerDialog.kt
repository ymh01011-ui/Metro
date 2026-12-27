package code.name.monkey.retromusic.fragments.player.blur

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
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
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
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
import code.name.monkey.retromusic.util.PreferenceUtil
import code.name.monkey.retromusic.views.GlassHelper
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy
import com.bumptech.glide.request.target.DrawableImageViewTarget
import com.bumptech.glide.request.transition.Transition
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

/**
 * The cover picker of one song (long press on the cover), like the lock screen picker of iOS:
 * one card per look, swiped sideways, and a "+" card to upload a picture or a video.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class CoverPickerDialog : BottomSheetDialogFragment() {

    /** One card; a null [choice] is the "+" card. */
    private class Option(
        val choice: CoverChoice?,
        val label: String,
        val image: Any?,
        val videoUrl: String? = null,
    ) {
        /** Width / height of the picture or video, once it is known. */
        var ratio = if (choice == null || videoUrl != null) 9f / 16f else 1f
        val order get() = choice?.ordinal ?: CoverChoice.values().size
    }

    private lateinit var song: Song
    private val options = ArrayList<Option>()
    private var list: RecyclerView? = null
    private var progress: ProgressBar? = null

    private var userScrolled = false
    private var importing: Job? = null

    private val pickMedia = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importMedia(uri)
    }

    private val adapter = Adapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            val side = ((dm.widthPixels - maxCardWidth()) / 2 - dp(8)).coerceAtLeast(0)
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

        // the cards fade out at the sides, as if they went on past the sheet
        val faded = object : FrameLayout(context) {
            override fun getLeftFadingEdgeStrength() = 1f
            override fun getRightFadingEdgeStrength() = 1f
        }.apply {
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(64))
            setWillNotDraw(false)
            addView(recycler, FrameLayout.LayoutParams(-1, -2))
        }

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(12), 0, dp(24))
            // the drag handle
            addView(View(context).apply {
                background = GradientDrawable().apply {
                    setColor(Color.argb(110, 255, 255, 255))
                    cornerRadius = dp(2).toFloat()
                }
            }, LinearLayout.LayoutParams(dp(32), dp(4)).apply { bottomMargin = dp(12) })
            addView(text(R.string.player_cover_picker_title, 20f, 1f))
            addView(faded, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            addView(text(R.string.cover_picker_hint, 13f, 0.6f))
            addView(spinner, LinearLayout.LayoutParams(dp(24), dp(24)).apply { topMargin = dp(4) })
        }
        return sheet(context, content, dp(28).toFloat())
    }

    /** The panel behind [content]: glass when it is enabled in the settings, else a solid one. */
    private fun sheet(context: Context, content: View, corner: Float): View {
        val root = FrameLayout(context)
        val outline = object : ViewOutlineProvider() {
            // the bottom corners fall outside the screen edge
            override fun getOutline(v: View, o: Outline) =
                o.setRoundRect(0, 0, v.width, v.height + corner.toInt(), corner)
        }
        val backdrop = requireActivity().window.decorView as? ViewGroup
        if (PreferenceUtil.glassEnabled && backdrop != null) {
            val layer = GlassHelper.createPopupLayer(context, backdrop, 28)
            layer.outlineProvider = outline
            layer.elevation = 0f
            layer.prime(Rect()) {}
            root.addView(layer, FrameLayout.LayoutParams(-1, 0))
            // keeps the white text readable over a bright page
            content.setBackgroundColor(Color.argb(90, 0, 0, 0))
            content.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (layer.layoutParams.height != v.height) v.post {
                    layer.layoutParams = layer.layoutParams.apply { height = v.height }
                }
            }
        } else {
            content.setBackgroundColor(Color.rgb(30, 26, 32))
        }
        root.addView(content, FrameLayout.LayoutParams(-1, -2))
        root.outlineProvider = outline
        root.clipToOutline = true
        return root
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
        // only our own panel is visible
        (view?.parent as? View)?.apply {
            backgroundTintList = null
            setBackgroundColor(Color.TRANSPARENT)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        load()
    }

    override fun onResume() {
        super.onResume()
        list?.post {
            forEachHolder { startVideo(it) }
            playCentered()
        }
    }

    override fun onPause() {
        super.onPause()
        releasePlayers()
    }

    override fun onDestroyView() {
        releasePlayers()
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
        var pending = 2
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
            SpotifyCanvasResolver.get(context)
                .resolve(song.title, song.artistName, song.albumName, song.duration)
                ?.let {
                    Option(
                        CoverChoice.SPOTIFY_VIDEO, videoLabel(VideoSource.SPOTIFY), null,
                        it
                    )
                }
        }
        search {
            appleVideo(context)?.let {
                Option(
                    CoverChoice.APPLE_VIDEO, videoLabel(VideoSource.APPLE), null,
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
                CoverChoice.CUSTOM, getString(R.string.cover_picker_mine),
                custom.file.takeIf { !custom.isVideo },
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
                releasePlayers()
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

    private fun maxCardWidth() = (resources.displayMetrics.widthPixels * 0.58f).toInt()

    private fun maxCardHeight() = (resources.displayMetrics.heightPixels * 0.36f).toInt()

    /** Gives the card the shape of what it shows, inside the same box for all cards. */
    private fun fit(holder: Holder, ratio: Float) {
        val width = minOf(maxCardWidth(), (maxCardHeight() * ratio).toInt())
        val height = (width / ratio).toInt()
        val params = holder.card.layoutParams as ViewGroup.MarginLayoutParams
        params.width = width
        params.height = height
        params.topMargin = (maxCardHeight() - height) / 2
        params.bottomMargin = maxCardHeight() - height - params.topMargin
        holder.card.layoutParams = params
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

    private fun forEachHolder(action: (Holder) -> Unit) {
        val rv = list ?: return
        for (i in 0 until rv.childCount) action(rv.getChildViewHolder(rv.getChildAt(i)) as Holder)
    }

    /** Every video card on screen is prepared, paused on its first frame. */
    private fun startVideo(holder: Holder) {
        if (holder.player != null || !isResumed) return
        val option = options.getOrNull(holder.bindingAdapterPosition) ?: return
        val url = option.videoUrl ?: return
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
        exo.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width <= 0 || videoSize.height <= 0) return
                option.ratio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                fit(holder, option.ratio)
            }
        })
        holder.video.player = exo
        holder.video.visibility = View.VISIBLE
        exo.setMediaSource(factory.createMediaSource(MediaItem.fromUri(url)))
        exo.prepare()
        holder.player = exo
    }

    private fun stopVideo(holder: Holder) {
        holder.video.player = null
        holder.video.visibility = View.INVISIBLE
        holder.player?.release()
        holder.player = null
    }

    private fun releasePlayers() = forEachHolder { stopVideo(it) }

    /** Only the card in the middle plays; the others go back to their first frame. */
    private fun playCentered() {
        if (!isResumed) return
        val card = centered() ?: return
        forEachHolder {
            val exo = it.player ?: return@forEachHolder
            if (it.itemView === card) {
                exo.play()
            } else if (exo.playWhenReady) {
                exo.pause()
                exo.seekTo(0)
            }
        }
    }

    private class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val card: FrameLayout = view.findViewById(R.id.card)
        val image: ImageView = view.findViewById(R.id.image)
        val plus: TextView = view.findViewById(R.id.plus)
        val check: ImageView = view.findViewById(R.id.check)
        val touch: View = view.findViewById(R.id.touch)
        val label: TextView = view.findViewById(R.id.label)
        val video: PlayerView = view.findViewById(R.id.video)
        var player: ExoPlayer? = null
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
                holder.itemView.layoutParams.width = maxCardWidth()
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
            fit(holder, option.ratio)
            holder.plus.visibility = if (option.choice == null) View.VISIBLE else View.GONE
            holder.check.visibility =
                if (option.choice != null && option.choice == selected()) View.VISIBLE else View.GONE
            if (option.image == null) {
                Glide.with(holder.image).clear(holder.image)
                holder.image.setImageDrawable(null)
            } else {
                Glide.with(holder.image).load(option.image)
                    .into(object : DrawableImageViewTarget(holder.image) {
                        override fun onResourceReady(
                            resource: Drawable,
                            transition: Transition<in Drawable>?
                        ) {
                            super.onResourceReady(resource, transition)
                            val w = resource.intrinsicWidth
                            val h = resource.intrinsicHeight
                            if (w <= 0 || h <= 0) return
                            option.ratio = w.toFloat() / h
                            holder.card.post { fit(holder, option.ratio) }
                        }
                    })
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

        override fun onViewAttachedToWindow(holder: Holder) {
            holder.itemView.post {
                if (holder.itemView.isAttachedToWindow) {
                    startVideo(holder)
                    playCentered()
                }
            }
        }

        override fun onViewDetachedFromWindow(holder: Holder) = stopVideo(holder)
    }

    companion object {
        const val TAG = "cover_picker"
        const val REQUEST_KEY = "cover_choice_changed"
        const val RESULT_SONG_ID = "song_id"
        private const val ARG_SONG = "song"

        fun newInstance(song: Song) = CoverPickerDialog().apply {
            arguments = bundleOf(ARG_SONG to song)
        }
    }
}
