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

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import code.name.monkey.retromusic.util.PreferenceUtil

/** The panel of the player's bottom sheets (cover picker, sleep timer, audio output). */
object GlassSheet {

    private const val CORNER_DP = 28

    /** The panel behind [content]: glass when it is enabled in the settings, else a solid one. */
    fun wrap(activity: Activity, context: Context, content: View): View {
        val corner = CORNER_DP * context.resources.displayMetrics.density
        val root = FrameLayout(context)
        val outline = object : ViewOutlineProvider() {
            // the bottom corners fall outside the screen edge
            override fun getOutline(v: View, o: Outline) =
                o.setRoundRect(0, 0, v.width, v.height + corner.toInt(), corner)
        }
        val backdrop = activity.window.decorView as? ViewGroup
        if (PreferenceUtil.glassEnabled && backdrop != null) {
            val layer = GlassHelper.createPopupLayer(context, backdrop, CORNER_DP)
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
}
