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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.AttributeSet
import androidx.annotation.RequiresApi
import androidx.core.content.getSystemService
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.util.AudioRoute
import kotlin.math.roundToInt

/**
 * Where the sound comes out: the device's icon and name, and the media volume as the ring around
 * the icon and a number. On an outside device (Bluetooth, wired...) the icon lights up in blue.
 */
class AudioOutputTileView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : EffectsTileView(context, attrs) {

    private val audio = context.getSystemService<AudioManager>()

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }

    // The route moves a moment after the device list changes, so look twice
    private val lateRefresh = Runnable { refresh() }

    private var deviceCallback: Any? = null

    override fun onShown() {
        context.registerReceiver(volumeReceiver, IntentFilter(VOLUME_CHANGED))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) watchDevices()
    }

    override fun onHidden() {
        context.unregisterReceiver(volumeReceiver)
        removeCallbacks(lateRefresh)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            (deviceCallback as? AudioDeviceCallback)?.let { audio?.unregisterAudioDeviceCallback(it) }
            deviceCallback = null
        }
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun watchDevices() {
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = changed()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = changed()
        }
        deviceCallback = callback
        audio?.registerAudioDeviceCallback(callback, handler)
    }

    private fun changed() {
        refresh()
        removeCallbacks(lateRefresh)
        postDelayed(lateRefresh, 800L)
    }

    override fun refresh() {
        val output = AudioRoute.current(context)
        val max = audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
        val volume = audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
        val level = if (max > 0) volume.toFloat() / max else 0f
        show(
            output.icon, output.name, output.kind,
            cornerText = "${(level * 100).roundToInt()}%",
            ring = level,
            filled = output.outside,
            accent = if (output.outside) BLUE else -1
        )
    }

    private companion object {
        const val VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        const val BLUE = 0xFF0A84FF.toInt()
    }
}
