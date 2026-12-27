package code.name.monkey.retromusic.fragments.search

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import androidx.core.graphics.ColorUtils
import androidx.core.view.doOnPreDraw
import code.name.monkey.retromusic.extensions.accentColor
import com.google.android.material.color.MaterialColors

/** Opens the search page by growing the pressed search bar in all directions. */
object SearchReveal {
    private var from: Rect? = null

    fun from(bar: View) {
        val at = IntArray(2)
        bar.getLocationInWindow(at)
        from = Rect(at[0], at[1], at[0] + bar.width, at[1] + bar.height)
    }

    fun play(page: View) {
        val start = from ?: return
        from = null
        if (page.isLaidOut) run(page, start) else page.doOnPreDraw { run(page, start) }
    }

    private fun run(page: View, window: Rect) {
        val at = IntArray(2)
        page.getLocationInWindow(at)
        val start = Rect(window).apply { offset(-at[0], -at[1]) }
        val current = Rect(start)
        var radius = start.height() / 2f
        page.setBackgroundColor(
            MaterialColors.getColor(page, com.google.android.material.R.attr.colorSurface)
        )
        page.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) =
                outline.setRoundRect(current, radius)
        }
        page.clipToOutline = true
        // the colour of the bar, fading into the page while it grows
        val tint = ColorDrawable(
            ColorUtils.setAlphaComponent(page.context.accentColor(), 30)
        )
        // (an overlay, not a foreground: that needs Android 6)
        tint.setBounds(0, 0, page.width, page.height)
        page.overlay.add(tint)
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener {
                val p = it.animatedValue as Float
                fun mix(a: Int, b: Int) = (a + (b - a) * p).toInt()
                current.set(
                    mix(start.left, 0), mix(start.top, 0),
                    mix(start.right, page.width), mix(start.bottom, page.height)
                )
                radius = start.height() / 2f * (1f - p)
                tint.alpha = (30 * (1f - p)).toInt()
                page.invalidateOutline()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    page.clipToOutline = false
                    page.outlineProvider = ViewOutlineProvider.BACKGROUND
                    page.overlay.remove(tint)
                }
            })
            // after the navigator's own fade-in has started, so that it can be stopped
            page.post {
                page.animate().cancel()
                page.alpha = 1f
                page.scaleX = 1f
                page.scaleY = 1f
                start()
            }
        }
    }
}
