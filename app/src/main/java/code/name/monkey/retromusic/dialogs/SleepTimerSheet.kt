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

import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.graphics.drawable.DrawableCompat
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.util.PreferenceUtil
import code.name.monkey.retromusic.util.SleepTimer
import code.name.monkey.retromusic.views.TimerDialView
import java.util.Date
import java.util.Locale

/**
 * The sleep timer: a dial and quick choices for the minutes, "finish current song" and
 * "fade out". While a timer runs the dial counts it down and the button turns it off.
 */
class SleepTimerSheet : AppleSheet() {

    private lateinit var dial: TimerDialView
    private lateinit var stopsAt: TextView
    private lateinit var picker: LinearLayout
    private lateinit var action: TextView
    private lateinit var finish: SwitchCompat
    private lateinit var fade: SwitchCompat
    private lateinit var fadeRow: View
    private val chips = ArrayList<Pair<Int, TextView>>()
    private var running = false

    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 500L)
        }
    }

    override fun build(content: LinearLayout) {
        val context = content.context
        chips.clear()

        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, 0, 0)
        }
        header.addView(
            text(context, getString(R.string.action_sleep_timer), 24f, font = R.font.manrope_bold),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        header.addView(badge(context, R.drawable.ic_tile_moon), LinearLayout.LayoutParams(dp(44), dp(44)))
        content.addBelow(header, 0)

        dial = TimerDialView(context).apply {
            minutes = PreferenceUtil.lastSleepTimerValue
            onChange = { showChoice() }
        }
        content.addBelow(dial, 10)

        stopsAt = text(context, "", 13f, DIM).apply { gravity = Gravity.CENTER }
        content.addBelow(stopsAt, 8)

        picker = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        listOf(listOf(5, 10, 15, 30), listOf(45, 60, 90)).forEach { values ->
            val line = LinearLayout(context).apply { gravity = Gravity.CENTER }
            values.forEach { value ->
                val chip = text(context, chipLabel(value), 14f, font = R.font.manrope_semibold)
                chip.gravity = Gravity.CENTER
                chip.setOnClickListener {
                    dial.minutes = value
                    showChoice()
                }
                chips.add(value to chip)
                line.addView(chip, LinearLayout.LayoutParams(dp(70), dp(40)).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                })
            }
            picker.addBelow(line, 8)
        }

        finish = toggle(PreferenceUtil.isSleepTimerFinishMusic)
        fade = toggle(PreferenceUtil.isSleepTimerFadeOut)
        picker.addBelow(
            row(
                context, R.drawable.ic_volume_off,
                text(context, getString(R.string.sleep_finish_song), 15f, font = R.font.manrope_semibold),
                text(context, getString(R.string.sleep_finish_song_hint), 12f, DIM),
                finish
            ), 16
        )
        fadeRow = row(
            context, R.drawable.ic_volume_down,
            text(context, getString(R.string.sleep_fade_out), 15f, font = R.font.manrope_semibold),
            text(context, getString(R.string.sleep_fade_out_hint), 12f, DIM),
            fade
        )
        picker.addBelow(fadeRow, 6)
        content.addBelow(picker, 0)

        finish.setOnCheckedChangeListener { _, _ -> showFade() }
        showFade()

        action = text(context, "", 16f, font = R.font.manrope_bold).apply {
            gravity = Gravity.CENTER
            setOnClickListener { act() }
        }
        content.addBelow(action, 18, dp(54))

        running = isRunning()
        showState()
    }

    override fun onResume() {
        super.onResume()
        handler.post(tick)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        super.onPause()
    }

    private fun act() {
        val context = requireContext()
        if (running) {
            SleepTimer.cancel(context)
            running = false
            showState()
        } else {
            PreferenceUtil.lastSleepTimerValue = dial.minutes
            PreferenceUtil.isSleepTimerFinishMusic = finish.isChecked
            PreferenceUtil.isSleepTimerFadeOut = fade.isChecked
            SleepTimer.start(context, dial.minutes, finish.isChecked, fade.isChecked)
            dismiss()
        }
    }

    private fun isRunning() =
        SleepTimer.remaining(requireContext()) > 0 || SleepTimer.waitingForSongEnd

    private fun refresh() {
        val now = isRunning()
        if (now != running) {
            running = now
            showState()
        } else if (running) {
            showLeft()
        } else {
            showStopsAt()
        }
    }

    private fun showState() {
        picker.visibility = if (running) View.GONE else View.VISIBLE
        action.text = getString(if (running) R.string.sleep_turn_off else R.string.sleep_start)
        action.setTextColor(if (running) RED else Color.WHITE)
        action.background = rounded(if (running) CARD else INDIGO, 27)
        if (running) {
            showLeft()
        } else {
            dial.showPicker()
            showChoice()
        }
    }

    private fun showLeft() {
        val left = SleepTimer.remaining(requireContext())
        if (left <= 0) {
            dial.showRunning(0f, "\u266A", getString(R.string.effects_timer_end_of_song))
            stopsAt.text = getString(R.string.effects_timer_stopping)
            return
        }
        val seconds = (left + 999) / 1000
        val big = if (seconds >= 3600) {
            String.format(Locale.US, "%d:%02d:%02d", seconds / 3600, seconds % 3600 / 60, seconds % 60)
        } else {
            String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60)
        }
        dial.showRunning(left / 60_000f, big, getString(R.string.sleep_left))
        stopsAt.text = getString(R.string.effects_timer_stops_at, clock(left.toLong()))
    }

    private fun showChoice() {
        chips.forEach { (value, chip) ->
            val on = value == dial.minutes
            chip.background = rounded(if (on) Color.WHITE else CARD, 20)
            chip.setTextColor(if (on) INK else Color.WHITE)
        }
        showStopsAt()
    }

    private fun showStopsAt() {
        stopsAt.text = getString(R.string.effects_timer_stops_at, clock(dial.minutes * 60_000L))
    }

    private fun clock(after: Long): String =
        DateFormat.getTimeFormat(requireContext()).format(Date(System.currentTimeMillis() + after))

    private fun chipLabel(minutes: Int) = when {
        minutes < 60 -> "${minutes}m"
        minutes % 60 == 0 -> "${minutes / 60}h"
        else -> "${minutes / 60}h ${minutes % 60}m"
    }

    /** Fading has no meaning when the song is left to end by itself. */
    private fun showFade() {
        fade.isEnabled = !finish.isChecked
        fadeRow.alpha = if (finish.isChecked) 0.4f else 1f
    }

    private fun toggle(on: Boolean) = SwitchCompat(requireContext()).apply {
        isChecked = on
        showText = false
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbDrawable = DrawableCompat.wrap(thumbDrawable).mutate()
        trackDrawable = DrawableCompat.wrap(trackDrawable).mutate()
        thumbTintList = ColorStateList(states, intArrayOf(Color.WHITE, 0xFFD1D1D6.toInt()))
        trackTintList = ColorStateList(states, intArrayOf(GREEN, 0x66FFFFFF))
    }

    private companion object {
        const val INDIGO = 0xFF5E5CE6.toInt()
        const val RED = 0xFFFF453A.toInt()
        const val GREEN = 0xFF30D158.toInt()
        const val INK = 0xFF1C1C1E.toInt()
    }
}
