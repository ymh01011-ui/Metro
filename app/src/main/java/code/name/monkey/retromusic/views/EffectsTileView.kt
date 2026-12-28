/*
 * Copyright (c) 2026 Metro contributors.
 *
 * Licensed under the GNU General Public License v3
 *
 * This is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * This software is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 */
package code.name.monkey.retromusic.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import code.name.monkey.retromusic.R
import kotlin.math.roundToInt

/**
 * One of the two tiles at the top of the effects panel: a round icon with a ring around it, a
 * small value in the opposite corner, and two lines at the bottom.
 *
 * A subclass says what to show in [refresh]. It is called when the tile comes on screen, and
 * [onShown] / [onHidden] let it listen for changes only while it can be seen.
 */
abstract class EffectsTileView(context: Context, attrs: AttributeSet?) :
    FrameLayout(context, attrs) {

    private val d = resources.displayMetrics.density
    private val badge = BadgeView(context)
    private val corner = text(13f, 0.6f)
    private val title = text(15f, 1f)
    private val subtitle = text(12f, 0.6f)
    private var shown = false
    private var active: Boolean? = null

    init {
        isClickable = true
        isFocusable = true
        val pad = dp(14)
        addView(badge, LayoutParams(dp(42), dp(42), Gravity.TOP or Gravity.START).apply {
            setMargins(pad, pad, pad, 0)
        })
        addView(corner, LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END
        ).apply { setMargins(0, pad + dp(2), pad + dp(2), 0) })
        val lines = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        lines.addView(title)
        lines.addView(subtitle)
        addView(lines, LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
        ).apply { setMargins(pad + dp(2), 0, pad, dp(12)) })
    }

    /**
     * @param on the tile is switched on: white card, dark text, [accent] icon and ring
     * @param filled the icon sits on a solid white circle (an outside device)
     * @param ring 0..1 of the circle around the icon, null for none
     * @param hero the first line is a big number
     */
    protected fun show(
        @DrawableRes icon: Int,
        first: String,
        second: String,
        cornerText: String = "",
        ring: Float? = null,
        on: Boolean = false,
        filled: Boolean = false,
        accent: Int = Color.WHITE,
        hero: Boolean = false
    ) {
        if (active != on) {
            active = on
            setBackgroundResource(
                if (on) R.drawable.bg_effects_card_active else R.drawable.bg_effects_card
            )
            val ink = if (on) INK else Color.WHITE
            title.setTextColor(ink)
            subtitle.setTextColor(ink)
            corner.setTextColor(ink)
        }
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (hero) 28f else 15f)
        set(title, first)
        set(subtitle, second)
        set(corner, cornerText)
        badge.set(icon, ring, on, filled, accent)
        contentDescription = listOf(first, second, cornerText)
            .filter { it.isNotEmpty() }.joinToString(", ")
    }

    protected abstract fun refresh()
    protected open fun onShown() {}
    protected open fun onHidden() {}

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateShown()
    }

    override fun onDetachedFromWindow() {
        setShown(false)
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateShown()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateShown()
    }

    private fun updateShown() {
        // Also reached from the superclass constructor, before the fields exist
        @Suppress("SENSELESS_COMPARISON")
        if (badge == null) return
        setShown(isAttachedToWindow && isShown && windowVisibility == View.VISIBLE)
    }

    private fun setShown(now: Boolean) {
        if (now == shown) return
        shown = now
        if (now) {
            refresh()
            onShown()
        } else {
            onHidden()
        }
    }

    /** The tile gives a little under the finger. */
    override fun setPressed(pressed: Boolean) {
        super.setPressed(pressed)
        val scale = if (pressed) 0.96f else 1f
        animate().scaleX(scale).scaleY(scale).setDuration(if (pressed) 90L else 220L).start()
    }

    private fun set(view: TextView, value: String) {
        if (view.text.toString() != value) view.text = value
    }

    private fun text(sp: Float, opacity: Float) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(Color.WHITE)
        alpha = opacity
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        fontFeatureSettings = "tnum" // the countdown's digits must not jump
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun dp(value: Int) = (value * d).roundToInt()

    /** The round icon and its ring. */
    private class BadgeView(context: Context) : View(context) {
        private val d = resources.displayMetrics.density
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * d
            strokeCap = Paint.Cap.ROUND
        }
        private val bounds = RectF()
        private var iconRes = 0
        private var icon: Drawable? = null
        private var ring: Float? = null
        private var on = false
        private var filled = false
        private var accent = Color.WHITE

        fun set(@DrawableRes res: Int, ring: Float?, on: Boolean, filled: Boolean, accent: Int) {
            if (res != iconRes) {
                iconRes = res
                icon = ContextCompat.getDrawable(context, res)?.mutate()
                    ?.let { DrawableCompat.wrap(it) }
            }
            this.ring = ring
            this.on = on
            this.filled = filled
            this.accent = accent
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val c = width / 2f
            val value = ring
            // With a ring, the disc steps in to leave a gap inside it
            val radius = if (value == null) c else c - 5 * d
            fill.color = when {
                filled -> Color.WHITE
                on -> (accent and 0x00FFFFFF) or 0x1F000000
                else -> 0x26FFFFFF
            }
            canvas.drawCircle(c, c, radius, fill)
            if (value != null) {
                val inset = stroke.strokeWidth / 2f
                bounds.set(inset, inset, width - inset, height - inset)
                stroke.color = if (on) accent else Color.WHITE
                stroke.alpha = 0x33
                canvas.drawOval(bounds, stroke)
                stroke.alpha = 0xFF
                if (value > 0f) {
                    canvas.drawArc(bounds, -90f, 360f * value.coerceAtMost(1f), false, stroke)
                }
            }
            icon?.let {
                val half = (10 * d).roundToInt()
                it.setBounds(c.toInt() - half, c.toInt() - half, c.toInt() + half, c.toInt() + half)
                DrawableCompat.setTint(it, if (on || filled) accent else Color.WHITE)
                it.draw(canvas)
            }
        }
    }

    private companion object {
        const val INK = 0xFF1C1C1E.toInt()
    }
}
