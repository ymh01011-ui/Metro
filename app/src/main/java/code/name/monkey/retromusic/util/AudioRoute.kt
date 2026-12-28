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

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.core.content.getSystemService
import code.name.monkey.retromusic.R

/** Where the music comes out right now. */
object AudioRoute {

    class Output(val icon: Int, val name: String, val kind: String, val outside: Boolean)

    fun current(context: Context): Output {
        val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            activeDevice(context)
        } else null
        return device ?: Output(
            R.drawable.ic_tile_phone,
            phoneName(context),
            context.getString(R.string.effects_output_speaker),
            false
        )
    }

    /** The outside device the music goes to, null for the phone's own speaker. */
    @RequiresApi(Build.VERSION_CODES.M)
    private fun activeDevice(context: Context): Output? {
        val manager = context.getSystemService<AudioManager>() ?: return null
        val devices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val media = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            // Says only the type in use; the name comes from the matching device of the list
            val type = manager.getAudioDevicesForAttributes(media).firstOrNull()?.type
                ?: return null
            return devices.firstOrNull { it.type == type }?.let { describe(context, it) }
        }
        // Older phones do not say which one is in use: take the one Android would prefer
        return devices.sortedBy { priority(it.type) }
            .firstNotNullOfOrNull { describe(context, it) }
    }

    private fun priority(type: Int) = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> 0
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> 1
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> 2
        else -> 3
    }

    private fun describe(context: Context, device: AudioDeviceInfo): Output? {
        fun output(icon: Int, kind: Int, name: String? = null) = Output(
            icon,
            name?.takeIf { it.isNotBlank() } ?: context.getString(kind),
            context.getString(if (name.isNullOrBlank()) R.string.effects_output_wired else kind),
            true
        )
        val product = device.productName?.toString()
        return when (device.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_BLE_HEADSET -> output(
                R.drawable.ic_tile_headphones, R.string.effects_output_bluetooth, product
            )
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> output(
                R.drawable.ic_tile_speaker, R.string.effects_output_bluetooth, product
            )
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> output(
                R.drawable.ic_tile_headphones, R.string.effects_output_headphones
            )
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> output(
                R.drawable.ic_tile_headphones, R.string.effects_output_usb
            )
            AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC -> output(
                R.drawable.ic_tile_tv, R.string.effects_output_tv
            )
            else -> null
        }
    }

    /** The name the owner gave the phone, as in the system settings. */
    private fun phoneName(context: Context): String {
        val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        } else null
        return name?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.effects_output_this_phone)
    }
}
