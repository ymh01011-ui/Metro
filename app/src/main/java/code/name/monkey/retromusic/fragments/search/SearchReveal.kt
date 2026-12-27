package code.name.monkey.retromusic.fragments.search

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import androidx.core.graphics.ColorUtils
import code.name.monkey.retromusic.extensions.accentColor
import com.google.android.material.color.MaterialColors

/**
 * Opens the search page by growing the pressed search bar in all directions. The growing panel is
 * drawn over the whole window, above the current page, and then fades into the search page.
 */
object SearchReveal {
    private var running = false

    fun open(bar: View, navigate: () -> Unit) {
        val window = bar.rootView as? ViewGroup
        if (window == null) {
            navigate()
            return
        }
        if (running) return
        running = true

        val at = IntArray(2)
        bar.getLocationInWindow(at)
        val left = at[0]
        val top = at[1]
        val right = left + bar.width
        val bottom = top + bar.height

        val density = bar.resources.displayMetrics.density
        val surface =
            MaterialColors.getColor(bar, com.google.android.material.R.attr.colorSurface)
        val accent = bar.context.accentColor()
        val pill = ColorUtils.compositeColors(ColorUtils.setAlphaComponent(accent, 56), surface)
        val shape = GradientDrawable().apply { setColor(pill) }
        val panel = View(bar.context).apply {
            background = shape
            elevation = 24 * density
            isClickable = true
        }
        window.addView(panel, ViewGroup.LayoutParams(0, 0))

        fun place(p: Float) {
            fun mix(a: Int, b: Int) = (a + (b - a) * p).toInt()
            panel.layout(
                mix(left, 0), mix(top, 0), mix(right, window.width), mix(bottom, window.height)
            )
            shape.cornerRadius = bar.height / 2f * (1f - p)
            shape.setColor(ColorUtils.blendARGB(pill, surface, p * p))
            shape.setStroke(
                (1.5f * density).toInt().coerceAtLeast(1),
                ColorUtils.setAlphaComponent(accent, (150 * (1f - p)).toInt())
            )
        }
        place(0f)

        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260
            interpolator = DecelerateInterpolator(1.5f)
            addUpdateListener { place(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    navigate()
                    // the search page is ready underneath by then
                    panel.animate().alpha(0f).setStartDelay(60).setDuration(160).withEndAction {
                        window.removeView(panel)
                        running = false
                    }.start()
                }
            })
            start()
        }
    }
}
