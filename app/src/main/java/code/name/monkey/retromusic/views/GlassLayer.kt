package code.name.monkey.retromusic.views

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.Rect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.core.graphics.ColorUtils
import androidx.core.view.ScrollingView
import code.name.monkey.retromusic.util.PreferenceUtil
import com.google.android.material.color.MaterialColors
import kotlin.math.ceil

/**
 * A pill of real-time glass.
 *
 * Instead of copying the page into a bitmap (what made the old blur lag behind and show parts of
 * the previous page during transitions), the page behind is drawn straight into a GPU RenderNode,
 * blurred and colour-boosted by a RenderEffect, and drawn inside the pill. It is therefore always
 * exactly what is on screen in that very frame. Needs Android 12 (API 31); below that the pill is
 * a flat translucent surface.
 */
class GlassLayer(context: Context) : FrameLayout(context) {

    /** The view whose content shows through the glass (it must not contain this layer). */
    var backdrop: ViewGroup? = null

    /** false = no blur at all (flat pill), used by the "Fastest" material and below Android 12. */
    var live = true

    /** Blur strength in px (sigma). */
    var blurSigmaPx = 8f

    /** 1 = untouched colours, higher = more vivid (Square's "Colour"). */
    var saturation = 1.5f

    /** Veil painted over the blurred page (Square's "Film"). */
    var filmColor = Color.TRANSPARENT

    /**
     * Painted under the page before it is blurred. Needed when the backdrop view itself has no
     * background (a bare list): its gaps are transparent, so the blurred copy would be partly
     * transparent and the sharp page would show through the glass.
     */
    var baseColor = Color.TRANSPARENT

    /** 1 = full film strength; below 1 = less veil (the search bar uses a lighter one) */
    var filmFactor = 1f

    /**
     * true = the blur reads only the area right under the pill and mirrors its edges, so nothing
     * from the page just above or below the pill leaks into it (used by the search bar).
     * false = a border of 3x the blur strength around the pill is read as well, so the pill's own
     * edges have real neighbours (bottom bar, mini player, popups).
     */
    var contained = false

    /**
     * true for glass that lives in its own window (popup menus): the backdrop is then in another
     * window, so positions are compared on the screen instead of inside the window.
     */
    var screenCoords = false

    /**
     * true while this layer is faded in and out by its own alpha (popup menus). It then skips the
     * offscreen copy a fade of a blurred view normally needs, and waits until it is fully shown
     * before reading the brightness behind it, so neither costs a frame during the animation.
     */
    var cheapFade = false

    /** true = the rim of this pill bends the page behind it (strength: the Refraction setting) */
    var refracts = false

    private var lens: Any? = null
    private var lensFailed = false
    private val rings = GlassRefraction.Rings()
    private val rim = GlassRefraction.Rim()
    private val depth = GlassRefraction.Depth()

    // the experimental OpenGL engine (Android 12), see GlassGlView
    private var gl: GlassGlView? = null
    private var glNode: RenderNode? = null
    private val glFrame = GlassGlView.Frame()
    private var glBroken = false
    private var glCount = 0
    private var glCapturedScroll = 0
    private var glWasStill = false
    private var scroller: View? = null
    private var scrollAt = 0
    private var scrollStep = 0

    /** true when this pill is drawn as a solid piece of glass (then it has its own rim) */
    val bends: Boolean
        get() = refracts && live && PreferenceUtil.glassRefraction > 0 &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        // above the tint, so the light stays crisp
        if (bends && width > 0 && height > 0) {
            depth.draw(
                canvas, width, height, GlassRefraction.cornerOf(this),
                resources.displayMetrics.density
            )
            rim.draw(
                canvas, width, height, GlassRefraction.cornerOf(this),
                resources.displayMetrics.density
            )
        }
    }

    override fun hasOverlappingRendering(): Boolean = !cheapFade

    /**
     * null = tone follows the app theme (light mode -> dark ink, dark mode -> light ink).
     * a colour = the page behind this pill is painted with it (artist / album pages), so the tone
     * is decided from that colour directly, up front. Nothing is measured from the screen.
     */
    var pageColor: Int? = null
        set(value) {
            if (field == value) return
            field = value
            syncTone(force = true)
            invalidate()
        }

    /**
     * true = when [pageColor] is not set, this layer takes the colour of the page that is
     * currently open (see [setPage]) if that page is painted from an image (artist / album).
     * Used by the shared pieces that sit over every page: bottom bar, mini player, popup menus.
     */
    var followsPage = false
        set(value) {
            if (field == value) return
            field = value
            syncTone(force = true)
            invalidate()
        }

    private var seenPageVersion = -1

    /** true once the tone (light or dark ink) has been decided at least once */
    var sampled = false
        private set

    /** true when the pill sits over a bright page: its content should then be dark */
    var onLight = false
        private set

    /**
     * 0 = over a dark page (light ink), 1 = over a bright page (dark ink). It glides between the
     * two instead of jumping, so the content never flashes from one colour to the other.
     */
    var lightness = 0f
        private set

    /** the ink to use over this glass right now, or null until the first measurement */
    val inkColor: Int?
        get() = if (!sampled) null else ColorUtils.blendARGB(Color.WHITE, DARK_INK, lightness)

    /** called on every step of the glide (used by GlassHelper) */
    var onToneChanged: ((Float) -> Unit)? = null

    /** called on every step of the glide (used by the activity for the mini player) */
    var onToneExtra: ((Float) -> Unit)? = null

    private var toneAnimator: ValueAnimator? = null

    private var lastSample = 0L

    private var node: RenderNode? = null
    /** the blurred result kept as one texture, for glass that draws it many times */
    private var flatNode: RenderNode? = null
    private var effect: RenderEffect? = null
    private var effectSigma = -1f
    private var effectSaturation = -1f
    private var effectMode: Shader.TileMode? = null
    private val here = IntArray(2)
    private val there = IntArray(2)

    init {
        setWillNotDraw(false)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            drawGlass(canvas)
        }
        drawDarkness(canvas)
        syncTone(force = false)
    }

    /** The "Darkness" setting: a charcoal veil over the glass, for every glass surface. */
    private fun drawDarkness(canvas: Canvas) {
        val darkness = PreferenceUtil.glassDarkness.coerceIn(0, 100)
        if (darkness > 0) {
            canvas.drawColor(Color.argb((darkness / 100f * VEIL_MAX_ALPHA).toInt(), 0x1C, 0x1C, 0x1E))
        }
    }

    /**
     * Decides whether the content over the pill is dark or light: from [pageColor] when the page
     * has its own colour, otherwise from the app theme. Nothing is read back from the screen.
     */
    private fun syncTone(force: Boolean) {
        val now = SystemClock.uptimeMillis()
        val pageChanged = followsPage && seenPageVersion != pageVersion
        if (!force && !pageChanged && sampled && now - lastSample < 1000) return
        lastSample = now
        seenPageVersion = pageVersion
        val page = pageColor ?: if (followsPage) currentPageColor else null
        val light = if (PreferenceUtil.glassDarkness >= WHITE_INK_FROM) {
            // dark glass: the text is white whatever the page is
            false
        } else if (page != null) {
            ColorUtils.calculateLuminance(ColorUtils.setAlphaComponent(page, 255)) > PAGE_LIGHT_THRESHOLD
        } else {
            val surface = MaterialColors.getColor(
                context, com.google.android.material.R.attr.colorSurface, Color.BLACK
            )
            ColorUtils.calculateLuminance(surface) >= 0.5
        }
        val first = !sampled
        sampled = true
        if (first || light != onLight) {
            onLight = light
            glideTo(if (light) 1f else 0f, animate = !first)
        }
    }

    /**
     * Sets the tone before this layer is shown, so a popup opens already in the right tone.
     * [area] is kept only so existing callers still compile; [done] is called right away.
     */
    fun prime(area: Rect, done: () -> Unit) {
        syncTone(force = true)
        done()
    }

    private fun glideTo(target: Float, animate: Boolean) {
        toneAnimator?.cancel()
        if (!animate) {
            setTone(target)
            return
        }
        toneAnimator = ValueAnimator.ofFloat(lightness, target).apply {
            duration = 450
            addUpdateListener { setTone(it.animatedValue as Float) }
            start()
        }
    }

    private fun setTone(value: Float) {
        lightness = value
        onToneChanged?.invoke(value)
        onToneExtra?.invoke(value)
    }

    private var lastScroll = 0L
    private var lastChange = 0L
    private val seen = IntArray(4)
    private val now = IntArray(2)

    private val scrollListener = ViewTreeObserver.OnScrollChangedListener {
        lastScroll = SystemClock.uptimeMillis()
        pageChanged()
    }
    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener { pageChanged() }

    /** a pill or a page that is being moved (not scrolled or laid out) shows up only here */
    private val moveListener = ViewTreeObserver.OnPreDrawListener {
        val root = backdrop
        if (live && root != null && isShown) {
            getLocationInWindow(now)
            val x = now[0]
            val y = now[1]
            root.getLocationInWindow(now)
            if (x != seen[0] || y != seen[1] || now[0] != seen[2] || now[1] != seen[3]) {
                seen[0] = x
                seen[1] = y
                seen[2] = now[0]
                seen[3] = now[1]
                pageChanged()
            }
        }
        true
    }

    private fun pageChanged() {
        lastChange = SystemClock.uptimeMillis()
        if (live) invalidate()
    }

    /**
     * Full speed only for a moment after the page or the pill moved. At rest a slow refresh is
     * enough to pick up anything no listener reported. A backdrop in another window (dialogs) is
     * not reported at all, so that one keeps drawing every frame.
     */
    private fun scheduleNextDraw() {
        if (screenCoords || SystemClock.uptimeMillis() - lastChange < ACTIVE_MS) {
            postInvalidateOnAnimation()
        } else {
            postInvalidateDelayed(IDLE_REFRESH_MS)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnScrollChangedListener(scrollListener)
        viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
        viewTreeObserver.addOnPreDrawListener(moveListener)
        lastChange = SystemClock.uptimeMillis()
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnScrollChangedListener(scrollListener)
        viewTreeObserver.removeOnGlobalLayoutListener(layoutListener)
        viewTreeObserver.removeOnPreDrawListener(moveListener)
        toneAnimator?.cancel()
        gl?.let {
            it.release()
            post { removeView(it) }
        }
        gl = null
        scroller = null
        super.onDetachedFromWindow()
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
    private fun drawGlass(canvas: Canvas) {
        val root = backdrop
        if (live && root != null && root.isAttachedToWindow && canvas.isHardwareAccelerated &&
            width > 0 && height > 0
        ) {
            // extra border so the blur has real neighbours at the pill's edges
            val density = resources.displayMetrics.density
            val strength =
                if (refracts) PreferenceUtil.glassRefraction.coerceIn(0, 100) / 100f else 0f
            val shift = strength * GlassRefraction.MAX_SHIFT_DP * density
            val band = minOf(GlassRefraction.BAND_DP * density, minOf(width, height) * 0.5f)
            val margin = if (contained) 0 else ceil(blurSigmaPx * 3f).toInt()
            // Blurred glass hides fine detail anyway, so the page is recorded and blurred at a
            // fraction of its size (1/3 at most) and scaled back up. Light blur stays full size.
            val down = (blurSigmaPx / SIGMA_PER_STEP).coerceIn(1f, MAX_DOWNSCALE)
            // everything below that is named "small" is in the pixels of that reduced picture
            val smallMargin = ceil(margin / down).toInt()
            val smallWidth = width / down
            val smallHeight = height / down
            val smallBand = band / down
            val smallShift = shift / down
            val w = ceil(smallWidth).toInt() + 2 * smallMargin
            val h = ceil(smallHeight).toInt() + 2 * smallMargin

            val n = node ?: RenderNode("metro-glass").also { node = it }
            n.setPosition(0, 0, w, h)
            if (screenCoords) {
                getLocationOnScreen(here)
                root.getLocationOnScreen(there)
            } else {
                getLocationInWindow(here)
                root.getLocationInWindow(there)
            }
            val left = (here[0] - there[0]).toFloat()
            val top = (here[1] - there[1]).toFloat()
            val smallRadius = GlassRefraction.cornerOf(this) / down

            val engine = engine(shift)
            if (engine != ENGINE_RINGS && drawWithGl(
                    root, engine, margin, down, w, h, left, top, shift, band
                )
            ) {
                scheduleNextDraw()
                return
            }
            if (engine == ENGINE_RINGS) hideGl()

            var useRings = shift > 0f
            var nodeEffect = currentEffect(blurSigmaPx / down)
            if (useRings && !lensFailed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    val current = lens as? GlassRefraction.Lens
                        ?: GlassRefraction.Lens().also { lens = it }
                    nodeEffect = current.effect(
                        nodeEffect, smallMargin, smallWidth, smallHeight,
                        smallRadius, smallBand, smallShift
                    )
                    useRings = false
                } catch (e: IllegalArgumentException) {
                    // a GPU driver that rejects the shader still gets the ring version
                    lensFailed = true
                }
            }
            n.setRenderEffect(nodeEffect)

            val recording = n.beginRecording(w, h)
            try {
                if (baseColor != Color.TRANSPARENT) recording.drawColor(baseColor)
                // root.draw() does not apply root's own scroll (the parent does that), so a
                // scrolling backdrop such as a NestedScrollView needs it added back here
                recording.translate(smallMargin.toFloat(), smallMargin.toFloat())
                recording.scale(1f / down, 1f / down)
                recording.translate(-left - root.scrollX, -top - root.scrollY)
                root.draw(recording)
            } finally {
                n.endRecording()
            }

            // A node's effect runs again every time the node is drawn, and at the size it is drawn
            // on screen. So the blur goes into a small layer first and only that layer is reused.
            val glass = if (useRings || down > 1f) flatten(n, w, h) else n

            canvas.save()
            canvas.scale(down, down)
            canvas.save()
            canvas.translate(-smallMargin.toFloat(), -smallMargin.toFloat())
            canvas.drawRenderNode(glass)
            canvas.restore()
            if (useRings) {
                // fewer, wider rings while the page is scrolling: the eye can't follow them then
                val scrolling = SystemClock.uptimeMillis() - lastScroll < SCROLL_SETTLE_MS
                rings.draw(
                    canvas, glass, smallMargin, smallWidth, smallHeight, smallRadius,
                    smallBand, smallShift, if (scrolling) SCROLL_STEPS else STILL_STEPS
                )
            }
            canvas.restore()
        }
        if (live && filmColor != Color.TRANSPARENT) canvas.drawColor(filmColor)
        // over a bright page the glass gets a touch darker so it stays readable; it follows
        // `lightness`, so it fades in and out together with the ink colour
        if (live && lightness > 0f) {
            canvas.drawColor(Color.argb((lightness * LIGHT_VEIL_ALPHA).toInt(), 0, 0, 0))
        }

        if (live) scheduleNextDraw()
    }

    private fun engine(shift: Float): String {
        if (shift <= 0f || glBroken || Build.VERSION.SDK_INT != Build.VERSION_CODES.S &&
            Build.VERSION.SDK_INT != Build.VERSION_CODES.S_V2
        ) return ENGINE_RINGS
        val wanted = PreferenceUtil.glassEngine
        if (wanted == ENGINE_RINGS) return wanted
        // a crash while OpenGL was starting leaves the guard set: stay on rings from then on
        if (!glStartedThisRun && PreferenceUtil.glassGlStarting) {
            PreferenceUtil.glassEngine = ENGINE_RINGS
            PreferenceUtil.glassGlStarting = false
            return ENGINE_RINGS
        }
        return wanted
    }

    /** not 0: a TextureView at alpha 0 is never drawn, so it would never get its surface */
    private fun hideGl() {
        gl?.let {
            it.animate().cancel()
            it.alpha = HIDDEN
        }
        glWasStill = false
    }

    /** Returns false when the rings have to be drawn for this frame. */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
    private fun drawWithGl(
        root: ViewGroup, engine: String, margin: Int, down: Float, w: Int, h: Int,
        left: Float, top: Float, shift: Float, band: Float,
    ): Boolean {
        // a playing video cannot be drawn into a second surface
        if (hasVideo(root)) {
            hideGl()
            return false
        }
        val view = gl ?: run {
            PreferenceUtil.glassGlStarting = true
            glStartedThisRun = true
            GlassGlView(context) {
                glBroken = true
                PreferenceUtil.glassGlStarting = false
                hideGl()
                invalidate()
            }.also {
                gl = it
                it.alpha = HIDDEN
                // not from inside a draw
                post { if (gl === it && it.parent == null) addView(it, 0, LayoutParams(-1, -1)) }
            }
        }
        if (!view.ready) return false

        val still = SystemClock.uptimeMillis() - lastChange > STILL_AFTER_MS
        val scrolled = scrollPosition(root)
        if (engine == ENGINE_HYBRID && !still) {
            hideGl()
            return false
        }

        // extra height, so there is something to shift into
        val extra = if (engine == ENGINE_HYBRID || engine == ENGINE_PLAIN) 0
        else ceil(EXTRA_DP * resources.displayMetrics.density / down).toInt()
        val capture = when (engine) {
            ENGINE_HYBRID -> !glWasStill || glCount % 4 == 0
            ENGINE_REDUCED -> still || glCount % 3 == 0 ||
                Math.abs(scrolled - glCapturedScroll) > extra * down * 0.7f
            else -> true
        }
        glCount++
        // where the page will be when this picture is on screen
        val ahead = if (engine == ENGINE_HYBRID || engine == ENGINE_PLAIN || still) 0
        else scrollStep * LEAD_FRAMES

        if (capture) {
            val marginX = ceil(margin / down).toInt()
            val marginY = marginX + extra
            val inputHeight = h + 2 * extra
            val n = node ?: return false
            n.setPosition(0, 0, w, inputHeight)
            n.setRenderEffect(currentEffect(blurSigmaPx / down))
            val recording = n.beginRecording(w, inputHeight)
            try {
                if (baseColor != Color.TRANSPARENT) recording.drawColor(baseColor)
                recording.translate(marginX.toFloat(), marginY.toFloat())
                recording.scale(1f / down, 1f / down)
                recording.translate(-left - root.scrollX, -top - root.scrollY)
                root.draw(recording)
            } finally {
                n.endRecording()
            }
            glFrame.inputWidth = w
            glFrame.inputHeight = inputHeight
            glFrame.down = down
            glFrame.marginX = marginX * down
            glFrame.marginY = marginY * down
            glFrame.radius = GlassRefraction.cornerOf(this)
            glFrame.band = band
            glFrame.shift = shift
            glFrame.offset = ahead.toFloat()
            // the GL picture covers the canvas, so the veils drawn there have to go into it
            val darkness = PreferenceUtil.glassDarkness.coerceIn(0, 100)
            glFrame.film = ColorUtils.compositeColors(
                Color.argb((darkness / 100f * VEIL_MAX_ALPHA).toInt(), 0x1C, 0x1C, 0x1E), filmColor
            )
            val wrapper = glNode ?: RenderNode("metro-glass-gl").also { glNode = it }
            wrapper.setPosition(0, 0, w, inputHeight)
            val canvas = wrapper.beginRecording(w, inputHeight)
            try {
                canvas.drawRenderNode(n)
            } finally {
                wrapper.endRecording()
            }
            if (!view.capture(wrapper, glFrame)) return false
            glCapturedScroll = scrolled
        } else {
            view.redraw((scrolled - glCapturedScroll + ahead).toFloat())
        }

        if (glCount == 4) postDelayed({ PreferenceUtil.glassGlStarting = false }, 3000)
        if (engine == ENGINE_HYBRID) {
            // fades in over the rings, which stay drawn underneath
            if (!glWasStill) {
                view.animate().alpha(1f).setStartDelay(48).setDuration(120).start()
                glWasStill = true
            }
            return false
        }
        // the first frames stay covered by the rings until OpenGL has shown something
        if (glCount <= 3) return false
        view.alpha = 1f
        return true
    }

    private fun hasVideo(view: View): Boolean {
        if (view.visibility != VISIBLE) return false
        if (view is TextureView) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) if (hasVideo(view.getChildAt(i))) return true
        }
        return false
    }

    /** the scroll position of the page's list, and how far it moved since the last frame */
    private fun scrollPosition(root: ViewGroup): Int {
        var list = scroller
        if (list == null || !list.isShown || !list.isAttachedToWindow) {
            list = findScroller(root)
            scroller = list
            scrollAt = (list as? ScrollingView)?.computeVerticalScrollOffset() ?: 0
        }
        val at = (list as? ScrollingView)?.computeVerticalScrollOffset() ?: 0
        val step = at - scrollAt
        // a jump is not a scroll, so it is not predicted
        scrollStep = if (Math.abs(step) < height) step else 0
        scrollAt = at
        return at
    }

    private fun findScroller(view: View): View? {
        if (!view.isShown) return null
        if (view is ScrollingView && view.canScrollVertically(1) ||
            view is ScrollingView && view.canScrollVertically(-1)
        ) return view
        if (view is ViewGroup) {
            for (i in view.childCount - 1 downTo 0) findScroller(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
    private fun flatten(source: RenderNode, w: Int, h: Int): RenderNode {
        val flat = flatNode ?: RenderNode("metro-glass-flat").also {
            it.setUseCompositingLayer(true, null)
            flatNode = it
        }
        flat.setPosition(0, 0, w, h)
        val recording = flat.beginRecording(w, h)
        try {
            recording.drawRenderNode(source)
        } finally {
            flat.endRecording()
        }
        return flat
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
    private fun currentEffect(wanted: Float): RenderEffect {
        val sigma = wanted.coerceAtLeast(0.5f)
        var current = effect
        val mode = if (contained) Shader.TileMode.MIRROR else Shader.TileMode.CLAMP
        if (current == null || effectSigma != sigma || effectSaturation != saturation || effectMode != mode) {
            val blur = RenderEffect.createBlurEffect(sigma, sigma, mode)
            val colours = ColorMatrix()
            colours.setSaturation(saturation)
            current = RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(colours), blur)
            effect = current
            effectSigma = sigma
            effectSaturation = saturation
            effectMode = mode
        }
        return current
    }

    companion object {
        /** colour of the open page when it is painted from an image (artist / album), else null */
        @Volatile
        var currentPageColor: Int? = null
            private set

        /** goes up on every change, so layers that follow the page notice it on their next draw */
        @Volatile
        private var pageVersion = 0
        private var pageOwner: java.lang.ref.WeakReference<Any>? = null

        /** An image-coloured page (artist / album) announces its colour while it is on screen. */
        fun setPage(owner: Any, color: Int) {
            pageOwner = java.lang.ref.WeakReference(owner)
            if (currentPageColor != color) {
                currentPageColor = color
                pageVersion++
            }
        }

        /** Only the page that announced the colour can clear it (so page -> page can't clash). */
        fun clearPage(owner: Any) {
            if (pageOwner?.get() !== owner) return
            pageOwner = null
            if (currentPageColor != null) {
                currentPageColor = null
                pageVersion++
            }
        }

        val DARK_INK: Int = Color.parseColor("#1C1B1F")

        /** the veil of the "Darkness" setting at 100: about 85% */
        private const val VEIL_MAX_ALPHA = 217

        /** from this darkness the text over the glass is white */
        const val WHITE_INK_FROM = 35

        /** every this many px of blur sigma halves, thirds... the size the blur works at */
        private const val SIGMA_PER_STEP = 2.5f
        private const val MAX_DOWNSCALE = 3f

        private const val ACTIVE_MS = 400L
        private const val IDLE_REFRESH_MS = 300L

        private const val STILL_STEPS = 20
        private const val SCROLL_STEPS = 14
        /** the page counts as scrolling until this long after its last scroll */
        private const val SCROLL_SETTLE_MS = 120L

        const val ENGINE_RINGS = "rings"
        /** every frame captured and shown as it is, to judge the real delay */
        const val ENGINE_PLAIN = "gl_plain"
        const val ENGINE_HYBRID = "gl_hybrid"
        const val ENGINE_COMPENSATED = "gl_compensated"
        const val ENGINE_REDUCED = "gl_reduced"

        private var glStartedThisRun = false
        private const val HIDDEN = 0.004f
        private const val STILL_AFTER_MS = 150L
        private const val LEAD_FRAMES = 2
        private const val EXTRA_DP = 40f

        /** strength (0..255) of the dark veil over a bright page */
        private const val LIGHT_VEIL_ALPHA = 16
        /** same threshold the artist / album pages use to pick black or white text */
        private const val PAGE_LIGHT_THRESHOLD = 0.45
    }
}
