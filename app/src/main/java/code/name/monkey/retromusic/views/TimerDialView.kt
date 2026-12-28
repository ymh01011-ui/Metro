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
import android.os.Bundle
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.res.ResourcesCompat
import code.name.monkey.retromusic.R
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The round dial of the sleep timer: one turn is two hours. Drag the knob to choose the minutes;
 * while a timer runs it only shows what is left.
 */
class TimerDialView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var minutes = 30
        set(value) {
            field = value.coerceIn(1, MAX)
            contentDescription = "$field min"
            invalidate()
        }

    var onChange: ((minutes: Int) -> Unit)? = null

    private var running: Running? = null

    private class Running(val turn: Float, val big: String, val small: String)

    private val d = resources.displayMetrics.density
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 14 * d
        strokeCap = Paint.Cap.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = ResourcesCompat.getFont(context, R.font.manrope_semibold)
    }
    private val bounds = RectF()

    /** Shows a running timer; [showPicker] goes back to choosing. */
    fun showRunning(turnMinutes: Float, big: String, small: String) {
        running = Running((turnMinutes / MAX).coerceIn(0f, 1f), big, small)
        contentDescription = "$big $small"
        invalidate()
    }

    fun showPicker() {
        running = null
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = min(MeasureSpec.getSize(widthMeasureSpec), (232 * d).roundToInt())
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), size)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = height / 2f - 16 * d
        bounds.set(cx - radius, cy - radius, cx + radius, cy + radius)
        val turn = running?.turn ?: (minutes / MAX.toFloat())

        arc.color = 0x1FFFFFFF
        canvas.drawOval(bounds, arc)
        arc.color = INDIGO
        if (turn > 0f) canvas.drawArc(bounds, -90f, 360f * turn, false, arc)

        // A mark every 5 minutes inside the ring, longer at the quarters
        dot.strokeCap = Paint.Cap.ROUND
        for (i in 0 until 24) {
            val a = Math.toRadians(i * 15.0 - 90)
            val long = i % 6 == 0
            val outer = radius - 14 * d
            val inner = outer - (if (long) 8 else 4) * d
            dot.color = if (long) 0x80FFFFFF.toInt() else 0x40FFFFFF
            dot.strokeWidth = (if (long) 2f else 1.5f) * d
            canvas.drawLine(
                cx + inner * cos(a).toFloat(), cy + inner * sin(a).toFloat(),
                cx + outer * cos(a).toFloat(), cy + outer * sin(a).toFloat(), dot
            )
        }

        if (running == null) {
            val a = Math.toRadians(360.0 * turn - 90)
            val x = cx + radius * cos(a).toFloat()
            val y = cy + radius * sin(a).toFloat()
            dot.color = Color.WHITE
            canvas.drawCircle(x, y, 13 * d, dot)
        }

        val big = running?.big ?: minutes.toString()
        label.color = Color.WHITE
        label.textSize = (if (big.length > 5) 36 else if (big.length > 3) 44 else 60) * d
        canvas.drawText(big, cx, cy + label.textSize * 0.28f, label)
        label.color = 0x99FFFFFF.toInt()
        label.textSize = 14 * d
        canvas.drawText(running?.small ?: "min", cx, cy + 44 * d, label)
    }

    private var dragging = false

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (running != null) return false
        val x = event.x - width / 2f
        val y = event.y - height / 2f
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // only the ring takes the finger, the middle still scrolls the sheet
                val radius = height / 2f - 16 * d
                dragging = hypot(x, y) in (radius - 30 * d)..(radius + 30 * d)
                if (!dragging) return false
                parent?.requestDisallowInterceptTouchEvent(true)
                drag(x, y, false)
            }
            MotionEvent.ACTION_MOVE -> if (dragging) drag(x, y, true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
        }
        return true
    }

    private fun drag(x: Float, y: Float, moving: Boolean) {
        val degrees = (Math.toDegrees(atan2(y, x).toDouble()) + 90 + 360) % 360
        var value = (degrees / 360 * MAX).roundToInt().coerceIn(1, MAX)
        // the finger does not jump over the top from one end to the other
        if (moving && minutes > MAX * 3 / 4 && value < MAX / 4) value = MAX
        if (moving && minutes < MAX / 4 && value > MAX * 3 / 4) value = 1
        if (value != minutes) {
            minutes = value
            if (value % 5 == 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onChange?.invoke(value)
        }
    }

    // TalkBack: swipe up / down for five minutes more or less
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.SeekBar"
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val by = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> 5
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -5
            else -> return super.performAccessibilityAction(action, arguments)
        }
        if (running != null) return false
        minutes += by
        onChange?.invoke(minutes)
        return true
    }

    private companion object {
        const val MAX = 120
        const val INDIGO = 0xFF5E5CE6.toInt()
    }
}
