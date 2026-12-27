package code.name.monkey.retromusic.fragments.search

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import androidx.core.graphics.ColorUtils
import androidx.core.view.doOnPreDraw
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.extensions.accentColor
import com.google.android.material.color.MaterialColors

/**
 * The search page grows out of the pressed search bar and shrinks back into it, over a page
 * that does not move.
 */
object SearchReveal {
    private var from: Rect? = null
    private var running: ValueAnimator? = null

    /** A search bar was pressed and its page is not open yet. */
    val pending get() = from != null

    fun from(bar: View) {
        val at = IntArray(2)
        bar.getLocationInWindow(at)
        from = Rect(at[0], at[1], at[0] + bar.width, at[1] + bar.height)
    }

    /** Jumps to the end of a running animation. */
    fun finish() {
        running?.end()
    }

    fun open(page: View, end: () -> Unit) {
        val bar = from ?: return end()
        from = null
        page.setTag(R.id.search_reveal_bar, bar)
        // nothing of the full page may show before the first step
        page.alpha = 0f
        page.translationZ = page.resources.displayMetrics.density
        page.doOnPreDraw { page.post { run(page, bar, true, end) } }
        page.invalidate()
    }

    fun opened(page: View) = page.getTag(R.id.search_reveal_bar) != null

    fun close(page: View, end: () -> Unit) {
        val bar = page.getTag(R.id.search_reveal_bar) as? Rect ?: return end()
        page.setTag(R.id.search_reveal_bar, null)
        page.translationZ = page.resources.displayMetrics.density
        run(page, bar, false, end)
    }

    private fun run(page: View, window: Rect, opening: Boolean, end: () -> Unit) {
        page.animate().cancel()
        page.scaleX = 1f
        page.scaleY = 1f
        val at = IntArray(2)
        page.getLocationInWindow(at)
        val bar = Rect(window).apply { offset(-at[0], -at[1]) }
        val current = Rect()
        var radius = 0f
        val background = page.background
        val surface =
            MaterialColors.getColor(page, com.google.android.material.R.attr.colorSurface)
        page.setBackgroundColor(surface)
        page.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) =
                outline.setRoundRect(current, radius)
        }
        page.clipToOutline = true
        // looks like the bar itself while it is small, and shows its edge on a black theme
        val accent = page.context.accentColor()
        val pill = GradientDrawable().apply {
            setColor(ColorUtils.compositeColors(ColorUtils.setAlphaComponent(accent, 31), surface))
            setStroke(
                (page.resources.displayMetrics.density * 1.5f).toInt(),
                ColorUtils.setAlphaComponent(accent, 150)
            )
        }
        page.overlay.add(pill)

        fun step(p: Float) {
            fun mix(a: Int, b: Int) = (a + (b - a) * p).toInt()
            current.set(
                mix(bar.left, 0), mix(bar.top, 0),
                mix(bar.right, page.width), mix(bar.bottom, page.height)
            )
            radius = bar.height() / 2f * (1f - p)
            pill.bounds = current
            pill.cornerRadius = radius
            pill.alpha = (255 * (1f - p * 1.4f).coerceAtLeast(0f)).toInt()
            page.invalidateOutline()
            page.invalidate()
        }
        step(if (opening) 0f else 1f)
        page.alpha = 1f
        val animator = if (opening) ValueAnimator.ofFloat(0f, 1f) else ValueAnimator.ofFloat(1f, 0f)
        running = animator
        animator.duration = 260
        animator.interpolator = DecelerateInterpolator(1.5f)
        animator.addUpdateListener { step(it.animatedValue as Float) }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                running = null
                page.overlay.remove(pill)
                page.clipToOutline = false
                page.outlineProvider = ViewOutlineProvider.BACKGROUND
                page.background = background ?: page.background
                page.translationZ = 0f
                // closing: the page stays invisible until it is hidden
                if (!opening) page.alpha = 0f
                end()
            }
        })
        animator.start()
    }
}
