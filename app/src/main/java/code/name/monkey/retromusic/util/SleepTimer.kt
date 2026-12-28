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
package code.name.monkey.retromusic.util

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.AlarmManagerCompat
import androidx.core.content.getSystemService
import code.name.monkey.appthemehelper.util.VersionUtils
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.service.MusicService

/** The sleep timer: one alarm that stops the music, shared by the sheet and the tile. */
object SleepTimer {

    const val FADE_MS = 10_000L

    private val actions = listOf(
        MusicService.ACTION_QUIT,
        MusicService.ACTION_PENDING_QUIT,
        MusicService.ACTION_SLEEP_FADE
    )

    /** Time left in milliseconds, 0 when no timer is counting. */
    fun remaining(context: Context): Int {
        // Int minus Int: the saved end time is an Int, this stays right when it wraps around
        val left = PreferenceUtil.nextSleepTimerElapsedRealTime -
            SystemClock.elapsedRealtime().toInt()
        if (left <= 0) return 0
        // A cancelled timer (or one from before a restart of the phone) has no pending intent
        val scheduled = actions.any { pending(context, it, PendingIntent.FLAG_NO_CREATE) != null }
        return if (scheduled) left else 0
    }

    /** The time is up and the service waits for the song to finish. */
    val waitingForSongEnd: Boolean
        get() = MusicPlayerRemote.musicService?.pendingQuit == true

    fun start(context: Context, minutes: Int, finishSong: Boolean, fadeOut: Boolean) {
        cancel(context)
        val length = minutes * 60_000L
        val end = SystemClock.elapsedRealtime() + length
        // Fading and finishing the song do not go together: the song ends by itself
        val fade = fadeOut && !finishSong
        val action = when {
            finishSong -> MusicService.ACTION_PENDING_QUIT
            fade -> MusicService.ACTION_SLEEP_FADE
            else -> MusicService.ACTION_QUIT
        }
        val intent = pending(context, action, PendingIntent.FLAG_CANCEL_CURRENT) ?: return
        val alarm = context.getSystemService<AlarmManager>() ?: return
        val at = if (fade) end - FADE_MS else end
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarm.canScheduleExactAlarms()
        if (exact) {
            AlarmManagerCompat.setExactAndAllowWhileIdle(
                alarm, AlarmManager.ELAPSED_REALTIME_WAKEUP, at, intent
            )
        } else {
            AlarmManagerCompat.setAndAllowWhileIdle(
                alarm, AlarmManager.ELAPSED_REALTIME_WAKEUP, at, intent
            )
        }
        PreferenceUtil.nextSleepTimerElapsedRealTime = end.toInt()
    }

    fun cancel(context: Context) {
        val alarm = context.getSystemService<AlarmManager>()
        actions.forEach { action ->
            pending(context, action, PendingIntent.FLAG_NO_CREATE)?.let {
                alarm?.cancel(it)
                it.cancel()
            }
        }
        PreferenceUtil.nextSleepTimerElapsedRealTime = 0
        MusicPlayerRemote.musicService?.let {
            it.pendingQuit = false
            it.cancelSleepFade()
        }
    }

    private fun pending(context: Context, action: String, flag: Int): PendingIntent? {
        val app = context.applicationContext
        val immutable = if (VersionUtils.hasMarshmallow()) PendingIntent.FLAG_IMMUTABLE else 0
        return PendingIntent.getService(
            app, 0, Intent(app, MusicService::class.java).setAction(action), flag or immutable
        )
    }
}
