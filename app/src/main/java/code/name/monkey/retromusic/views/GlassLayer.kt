package code.name.monkey.retromusic.views

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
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
import code.name.monkey.retromusic.util.PreferenceUtil
import com.google.android.material.color.MaterialColors
import kotlin.math.ceil

/**
 * Fixed values for glass that ignores the user's glass settings: no refraction, no tint, and
 * these instead of the sliders.
 */
class GlassPreset(val colour: Int, val frost: Int, val film: Int, val darkness: Int) {
    companion object {
        /** popup menus, dialogs and sheets */
        val POPUP = GlassPreset(colour = 50, frost = 25, film = 20, darkness = 15)

        /** the round buttons and the text card of the artist and album pages */
        val PAGE = GlassPreset(colour = 50, frost = 0, film = 20, darkness = 10)
    }
}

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

    /** true = the rim of this glass bends the page behind it (strength: the Refraction setting) */
    var refracts = true

    /** not null = fixed values instead of the user's settings, and never any refraction */
    var preset: GlassPreset? = null
        set(value) {
            field = value
            if (value != null) refracts = false
        }

    private val darknessLevel: Int
        get() = preset?.darkness ?: PreferenceUtil.glassDarkness

    private var lens: Any? = null
    private var lensFailed = false
    private val edges = GlassRefraction.Edges()
    private val edgeOutline = Outline()
    private val edgeRect = Rect()

    /** true = this glass has the 3D edge, whether it bends or not */
    var edged = false

    // Android 12 bends with OpenGL, see GlassGlView
    private var gl: GlassGlView? = null
    private var glNode: RenderNode? = null
    private val glFrame = GlassGlView.Frame()
    private var glBroken = false
    /** the GL picture is on screen, edges included */
    private var glShowing = false
    private var glCount = 0
    private var attachedAt = 0L
    private val region = Rect()
    private val other = Rect()

    /** true when this pill is drawn as a solid piece of glass */
    val bends: Boolean
        get() = refracts && live && PreferenceUtil.glassRefraction > 0 &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        // above the tint, so the light stays crisp. OpenGL draws its own.
        if (!(edged || bends) || glShowing || width <= 0 || height <= 0) return
        // a sheet's outline reaches below it, to keep its bottom corners off screen
        var bottom = height
        edgeOutline.setEmpty()
        outlineProvider?.getOutline(this, edgeOutline)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && edgeOutline.getRect(edgeRect)) {
            bottom = maxOf(height, edgeRect.bottom)
        }
        edges.draw(
            canvas, width, bottom, GlassRefraction.cornerOf(this),
            resources.displayMetrics.density
        )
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
        val darkness = darknessLevel.coerceIn(0, 100)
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
        val light = if (darknessLevel >= WHITE_INK_FROM) {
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

    private var lastChange = 0L
    private val seen = IntArray(4)
    private val now = IntArray(2)

    private val scrollListener = ViewTreeObserver.OnScrollChangedListener {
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
        attachedAt = SystemClock.uptimeMillis()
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
        glShowing = false
        glCount = 0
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
            // small round buttons bend less, or the whole of them would be rim
            val shift = minOf(
                strength * GlassRefraction.MAX_SHIFT_DP * density, minOf(width, height) * 0.5f
            )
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

            if (shift > 0f && usesGl() &&
                drawWithGl(root, margin, down, w, h, left, top, shift, band)
            ) {
                scheduleNextDraw()
                return
            }

            var nodeEffect = currentEffect(blurSigmaPx / down)
            if (shift > 0f && !lensFailed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    val current = lens as? GlassRefraction.Lens
                        ?: GlassRefraction.Lens().also { lens = it }
                    nodeEffect = current.effect(
                        nodeEffect, smallMargin, smallWidth, smallHeight,
                        smallRadius, smallBand, smallShift
                    )
                } catch (e: IllegalArgumentException) {
                    // a GPU driver that rejects the shader: blur without bending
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

            // at a reduced size the blur goes into a small layer first, so it is not redone big
            val glass = if (down > 1f) flatten(n, w, h) else n

            canvas.save()
            canvas.scale(down, down)
            canvas.translate(-smallMargin.toFloat(), -smallMargin.toFloat())
            canvas.drawRenderNode(glass)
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

    /** dialogs and menus live in another window, which cannot be drawn into a GL surface */
    private fun usesGl(): Boolean {
        val android12 = Build.VERSION.SDK_INT == Build.VERSION_CODES.S ||
            Build.VERSION.SDK_INT == Build.VERSION_CODES.S_V2
        if (!android12 || screenCoords || glBroken || glCrashed) return false
        // a crash while OpenGL was starting leaves the guard set: do without it this run
        if (!glStartedThisRun && PreferenceUtil.glassGlStarting) {
            PreferenceUtil.glassGlStarting = false
            glCrashed = true
            return false
        }
        return true
    }

    /** not 0: a TextureView at alpha 0 is never drawn, so it would never get its surface */
    private fun hideGl() {
        gl?.alpha = HIDDEN
        glShowing = false
    }

    /** Returns false when the plain blur has to be drawn for this frame. */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
    private fun drawWithGl(
        root: ViewGroup, margin: Int, down: Float, w: Int, h: Int,
        left: Float, top: Float, shift: Float, band: Float,
    ): Boolean {
        // nothing to show for a pill that is off screen
        if (!getGlobalVisibleRect(region)) return false
        // a video, or another glass under this one, cannot be drawn into a second surface
        if (coversTexture(root, region)) {
            hideGl()
            return false
        }
        // Starting a new GL surface costs a few frames, so it waits for the page to finish
        // sliding in, and the pills of a page take turns. Blur and rim show meanwhile.
        if (gl == null) {
            val now = SystemClock.uptimeMillis()
            val wait = maxOf(attachedAt + START_DELAY_MS, lastStarted + START_GAP_MS) - now
            if (wait > 0) {
                postInvalidateDelayed(wait)
                return false
            }
            lastStarted = now
        }
        val view = gl ?: run {
            // saved to disk before GL starts, which is slow, so only the first time in a run
            if (!glStartedThisRun) {
                PreferenceUtil.glassGlStarting = true
                glStartedThisRun = true
            }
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

        val n = node ?: return false
        n.setPosition(0, 0, w, h)
        n.setRenderEffect(currentEffect(blurSigmaPx / down))
        val marginPx = ceil(margin / down).toInt()
        val recording = n.beginRecording(w, h)
        try {
            if (baseColor != Color.TRANSPARENT) recording.drawColor(baseColor)
            recording.translate(marginPx.toFloat(), marginPx.toFloat())
            recording.scale(1f / down, 1f / down)
            recording.translate(-left - root.scrollX, -top - root.scrollY)
            root.draw(recording)
        } finally {
            n.endRecording()
        }
        glFrame.inputWidth = w
        glFrame.inputHeight = h
        glFrame.down = down
        glFrame.marginX = marginPx * down
        glFrame.marginY = marginPx * down
        glFrame.radius = GlassRefraction.cornerOf(this)
        glFrame.band = band
        glFrame.shift = shift
        glFrame.density = resources.displayMetrics.density
        // the GL picture covers the canvas, so the veils drawn there have to go into it
        val darkness = darknessLevel.coerceIn(0, 100)
        val bright = ColorUtils.compositeColors(
            Color.argb((lightness * LIGHT_VEIL_ALPHA).toInt(), 0, 0, 0), filmColor
        )
        glFrame.film = ColorUtils.compositeColors(
            Color.argb((darkness / 100f * VEIL_MAX_ALPHA).toInt(), 0x1C, 0x1C, 0x1E), bright
        )
        val wrapper = glNode ?: RenderNode("metro-glass-gl").also { glNode = it }
        wrapper.setPosition(0, 0, w, h)
        val canvas = wrapper.beginRecording(w, h)
        try {
            canvas.drawRenderNode(n)
        } finally {
            wrapper.endRecording()
        }
        if (!view.capture(wrapper, glFrame)) return false

        if (++glCount == 4 && PreferenceUtil.glassGlStarting) {
            postDelayed({ PreferenceUtil.glassGlStarting = false }, 3000)
        }
        // the first frames stay covered by the plain blur until OpenGL has shown something
        if (glCount <= 3) return false
        view.alpha = 1f
        glShowing = true
        return true
    }

    /** is there a TextureView (a video, or another glass' GL picture) inside [area]? */
    private fun coversTexture(view: View, area: Rect): Boolean {
        if (view.visibility != VISIBLE || view.alpha == 0f) return false
        if (view is TextureView) {
            return view.getGlobalVisibleRect(other) && Rect.intersects(area, other)
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (coversTexture(view.getChildAt(i), area)) return true
            }
        }
        return false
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


        private var glStartedThisRun = false
        private var lastStarted = 0L
        private const val START_DELAY_MS = 450L
        private const val START_GAP_MS = 120L
        private var glCrashed = false
        private const val HIDDEN = 0.004f

        /** strength (0..255) of the dark veil over a bright page */
        private const val LIGHT_VEIL_ALPHA = 16
        /** same threshold the artist / album pages use to pick black or white text */
        private const val PAGE_LIGHT_THRESHOLD = 0.45
    }
}
