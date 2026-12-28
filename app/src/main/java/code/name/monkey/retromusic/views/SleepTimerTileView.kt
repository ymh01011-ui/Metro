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

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.text.format.DateFormat
import android.util.AttributeSet
import code.name.monkey.appthemehelper.util.VersionUtils
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.service.MusicService
import code.name.monkey.retromusic.util.PreferenceUtil
import java.util.Date
import java.util.Locale

/**
 * Off: a moon and "Off". Running: the tile turns white, the time left counts down in big digits,
 * the ring around the moon empties with it, and the clock time it stops at sits under it.
 */
class SleepTimerTileView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : EffectsTileView(context, attrs) {

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            postDelayed(this, 1000L - SystemClock.elapsedRealtime() % 1000L)
        }
    }

    override fun onShown() {
        post(tick)
    }

    override fun onHidden() {
        removeCallbacks(tick)
    }

    override fun refresh() {
        // Int minus Int: the saved end time is an Int, this stays right when it wraps around
        val left = PreferenceUtil.nextSleepTimerElapsedRealTime -
            SystemClock.elapsedRealtime().toInt()
        val scheduled = isScheduled()
        when {
            scheduled && left > 0 -> {
                val total = PreferenceUtil.lastSleepTimerValue * 60_000f
                val stopsAt = DateFormat.getTimeFormat(context)
                    .format(Date(System.currentTimeMillis() + left))
                showRunning(
                    countdown((left + 999) / 1000),
                    context.getString(R.string.effects_timer_stops_at, stopsAt),
                    if (total > 0f) left / total else 1f
                )
            }
            // The time is up and the service waits for the song to finish
            MusicPlayerRemote.musicService?.pendingQuit == true -> showRunning(
                context.getString(R.string.effects_timer_end_of_song),
                context.getString(R.string.effects_timer_stopping),
                0f,
                hero = false
            )
            else -> show(
                R.drawable.ic_tile_moon,
                context.getString(R.string.action_sleep_timer),
                context.getString(R.string.effects_off)
            )
        }
    }

    private fun showRunning(first: String, second: String, ring: Float, hero: Boolean = true) {
        show(
            R.drawable.ic_tile_moon, first, second,
            ring = ring, on = true, accent = INDIGO, hero = hero
        )
    }

    /** A cancelled timer (or one from before a restart of the phone) has no pending intent. */
    private fun isScheduled(): Boolean {
        val flags = PendingIntent.FLAG_NO_CREATE or
            if (VersionUtils.hasMarshmallow()) PendingIntent.FLAG_IMMUTABLE else 0
        return listOf(MusicService.ACTION_QUIT, MusicService.ACTION_PENDING_QUIT).any {
            val intent = Intent(context, MusicService::class.java).setAction(it)
            PendingIntent.getService(context, 0, intent, flags) != null
        }
    }

    private fun countdown(seconds: Int): String {
        val h = seconds / 3600
        val m = seconds % 3600 / 60
        val s = seconds % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    private companion object {
        const val INDIGO = 0xFF5E5CE6.toInt()
    }
}
