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
package code.name.monkey.retromusic.dialogs

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.FontRes
import androidx.core.content.res.ResourcesCompat
import androidx.core.widget.NestedScrollView
import code.name.monkey.retromusic.R
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlin.math.roundToInt

/** The dark rounded sheet of the player: a grabber, and whatever a subclass puts under it. */
abstract class AppleSheet : BottomSheetDialogFragment() {

    protected abstract fun build(content: LinearLayout)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val context = inflater.context
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setPadding(dp(16), dp(10), dp(16), dp(20))
        }
        val grabber = View(context).apply { background = rounded(0x4DFFFFFF, 3) }
        content.addView(grabber, LinearLayout.LayoutParams(dp(36), dp(5)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(14)
        })
        build(content)
        return NestedScrollView(context).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            background = GradientDrawable().apply {
                setColor(0xF51C1C1E.toInt())
                val r = dp(32).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            addView(content)
        }
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            skipCollapsed = true
            state = BottomSheetBehavior.STATE_EXPANDED
        }
        // the sheet draws its own background
        (view?.parent as? View)?.setBackgroundColor(Color.TRANSPARENT)
    }

    protected fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    protected fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    protected fun text(
        context: Context,
        value: CharSequence,
        sp: Float,
        color: Int = Color.WHITE,
        @FontRes font: Int = R.font.manrope_medium
    ) = TextView(context).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        typeface = ResourcesCompat.getFont(context, font) ?: Typeface.DEFAULT
        includeFontPadding = false
        setPadding(0, dp(2), 0, dp(2))
    }

    /** An icon in a circle. */
    protected fun badge(context: Context, @DrawableRes icon: Int, tint: Int = Color.WHITE) =
        ImageView(context).apply {
            setImageResource(icon)
            setColorFilter(tint)
            background = rounded(0x1FFFFFFF, 22)
            setPadding(dp(11), dp(11), dp(11), dp(11))
        }

    /** A card with an icon, two lines, and something at the end. */
    protected fun row(
        context: Context,
        @DrawableRes icon: Int,
        title: TextView,
        subtitle: TextView,
        end: View?
    ) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(CARD, 22)
        setPadding(dp(14), dp(14), dp(16), dp(14))
        addView(badge(context, icon), LinearLayout.LayoutParams(dp(44), dp(44)))
        val lines = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        lines.addView(title)
        lines.addView(subtitle)
        addView(lines, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(14)
            marginEnd = dp(10)
        })
        if (end != null) addView(end)
    }

    protected fun LinearLayout.addBelow(child: View, top: Int, height: Int = -2) {
        addView(
            child,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height)
                .apply { topMargin = dp(top) }
        )
    }

    protected companion object {
        const val CARD = 0x14FFFFFF
        const val DIM = 0x99FFFFFF.toInt()
    }
}
