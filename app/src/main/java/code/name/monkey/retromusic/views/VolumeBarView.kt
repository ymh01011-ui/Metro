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
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo

/** A thin bar without a knob, filled as far as the volume is (0..1). */
class VolumeBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var level = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    var onChange: ((level: Float) -> Unit)? = null

    var dragging = false
        private set

    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 7 * d
        strokeCap = Paint.Cap.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        val y = height / 2f
        val from = paint.strokeWidth / 2f
        val to = width - from
        paint.color = 0x33FFFFFF
        canvas.drawLine(from, y, to, y, paint)
        paint.color = Color.WHITE
        if (level > 0f) canvas.drawLine(from, y, from + (to - from) * level, y, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        dragging = event.actionMasked != MotionEvent.ACTION_UP &&
            event.actionMasked != MotionEvent.ACTION_CANCEL
        parent?.requestDisallowInterceptTouchEvent(dragging)
        if (event.actionMasked != MotionEvent.ACTION_CANCEL && width > 0) {
            level = event.x / width
            onChange?.invoke(level)
        }
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.SeekBar"
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val by = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> 0.1f
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -0.1f
            else -> return super.performAccessibilityAction(action, arguments)
        }
        level += by
        onChange?.invoke(level)
        return true
    }
}
