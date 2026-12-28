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
import android.content.Intent
import android.media.AudioManager
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.getSystemService
import androidx.lifecycle.lifecycleScope
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.util.AudioRoute
import code.name.monkey.retromusic.util.MusicUtil
import code.name.monkey.retromusic.util.PreferenceUtil
import code.name.monkey.retromusic.views.VolumeBarView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

/** Where the sound goes, how loud, and what happens to it on the way (the audio pipeline). */
class AudioOutputSheet : AppleSheet() {

    private lateinit var deviceName: TextView
    private lateinit var deviceKind: TextView
    private lateinit var deviceIcon: ImageView
    private lateinit var volume: VolumeBarView
    private lateinit var pipelineSummary: TextView
    private lateinit var pipelineDetails: LinearLayout

    private val audio by lazy { requireContext().getSystemService<AudioManager>() }

    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 500L)
        }
    }

    override fun build(content: LinearLayout) {
        val context = content.context
        content.addBelow(
            text(context, getString(R.string.output_title), 22f, font = R.font.manrope_bold)
                .apply { setPadding(dp(6), 0, 0, 0) }, 0
        )

        deviceName = text(context, "", 16f, font = R.font.manrope_semibold)
        deviceKind = text(context, "", 12f, DIM)
        val check = text(context, "\u2713", 20f, font = R.font.manrope_bold)
        val device = row(context, R.drawable.ic_tile_phone, deviceName, deviceKind, check)
        device.background = rounded(SELECTED, 22)
        deviceIcon = device.getChildAt(0) as ImageView
        content.addBelow(device, 14)

        val other = row(
            context, R.drawable.ic_tile_speaker,
            text(context, getString(R.string.output_other), 16f, font = R.font.manrope_semibold),
            text(context, getString(R.string.output_other_hint), 12f, DIM),
            chevron(context)
        )
        other.setOnClickListener { openSwitcher() }
        content.addBelow(other, 8)

        val volumeCard = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(CARD, 22)
            setPadding(dp(18), dp(12), dp(16), dp(12))
        }
        val speaker = ImageView(context).apply {
            setImageResource(R.drawable.ic_volume_up)
            setColorFilter(DIM)
        }
        volumeCard.addView(speaker, LinearLayout.LayoutParams(dp(22), dp(22)))
        volume = VolumeBarView(context).apply {
            contentDescription = getString(R.string.output_volume)
            onChange = { level ->
                audio?.let {
                    val max = it.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    // Do Not Disturb can forbid the change
                    runCatching {
                        it.setStreamVolume(AudioManager.STREAM_MUSIC, (level * max).roundToInt(), 0)
                    }
                }
            }
        }
        volumeCard.addView(volume, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginStart = dp(14) })
        content.addBelow(volumeCard, 8)

        pipelineSummary = text(context, "", 12f, DIM)
        val arrow = chevron(context)
        val pipeline = row(
            context, R.drawable.ic_volume_up,
            text(context, getString(R.string.output_pipeline), 16f, font = R.font.manrope_semibold),
            pipelineSummary, arrow
        )
        pipelineDetails = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, 22)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            visibility = View.GONE
        }
        pipeline.setOnClickListener {
            val open = pipelineDetails.visibility != View.VISIBLE
            pipelineDetails.visibility = if (open) View.VISIBLE else View.GONE
            arrow.animate().rotation(if (open) 90f else 0f).setDuration(200L).start()
        }
        content.addBelow(pipeline, 8)
        content.addBelow(pipelineDetails, 6)

        loadPipeline()
    }

    override fun onResume() {
        super.onResume()
        handler.post(tick)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        super.onPause()
    }

    private fun refresh() {
        val output = AudioRoute.current(requireContext())
        if (deviceName.text.toString() != output.name) deviceName.text = output.name
        deviceKind.text = getString(R.string.output_playing_here, output.kind)
        deviceIcon.setImageResource(output.icon)
        val manager = audio ?: return
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (!volume.dragging && max > 0) {
            volume.level = manager.getStreamVolume(AudioManager.STREAM_MUSIC) / max.toFloat()
        }
    }

    private fun chevron(context: Context) = text(context, "\u203A", 24f, DIM)

    /** The system's own output picker, or the Bluetooth settings where there is none. */
    private fun openSwitcher() {
        val panel = Intent("com.android.settings.panel.action.MEDIA_OUTPUT")
            .putExtra("com.android.settings.panel.extra.PACKAGE_NAME", requireContext().packageName)
        val opened = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            runCatching { startActivity(panel) }.isSuccess
        if (!opened) runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        dismiss()
    }

    private fun loadPipeline() {
        val context = requireContext().applicationContext
        val song = MusicPlayerRemote.currentSong
        lifecycleScope.launch {
            val source = withContext(Dispatchers.IO) { readSource(context, song.id) }
            val extension = song.data.substringAfterLast('.', "").uppercase(Locale.US)
            val summary = listOfNotNull(extension.ifEmpty { null }, source.rate).joinToString(" \u00B7 ")
            pipelineSummary.text = summary.ifEmpty { getString(R.string.output_unknown) }

            val mediaPlayer = MusicPlayerRemote.musicService?.usesMediaPlayer == true
            val mixer = audio?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()
            pipelineDetails.removeAllViews()
            detail(R.string.output_source, listOfNotNull(
                extension.ifEmpty { null }, source.bits, source.rate, source.channels
            ).joinToString(" \u00B7 "))
            detail(R.string.output_effects, effects())
            detail(R.string.output_engine, if (mediaPlayer) "MediaPlayer" else "ExoPlayer")
            detail(
                R.string.output_format,
                if (mediaPlayer) getString(R.string.output_by_android) else "16-bit PCM"
            )
            if (mixer != null) detail(R.string.output_mixer, khz(mixer))
        }
    }

    private fun detail(label: Int, value: String) {
        val context = pipelineDetails.context
        val line = LinearLayout(context).apply { setPadding(0, dp(6), 0, dp(6)) }
        line.addView(text(context, getString(label), 13f, DIM), LinearLayout.LayoutParams(0, -2, 1f))
        line.addView(
            text(context, value.ifEmpty { getString(R.string.output_unknown) }, 13f)
                .apply { gravity = Gravity.END },
            LinearLayout.LayoutParams(0, -2, 1.6f)
        )
        pipelineDetails.addView(line)
    }

    private fun effects(): String {
        val list = ArrayList<String>()
        if (PreferenceUtil.playbackSpeed != 1f) {
            list.add(String.format(Locale.US, "%.2f\u00D7", PreferenceUtil.playbackSpeed))
        }
        if (PreferenceUtil.playbackPitch != 1f) list.add(getString(R.string.effects_pitch))
        if (PreferenceUtil.effectReverb > 0) list.add(getString(R.string.effects_reverb))
        if (PreferenceUtil.effectEcho > 0) list.add(getString(R.string.effects_echo))
        if (PreferenceUtil.effectEightD > 0) list.add(getString(R.string.effects_8d))
        return if (list.isEmpty()) getString(R.string.effects_off) else list.joinToString(", ")
    }

    private class Source(val rate: String?, val bits: String?, val channels: String?)

    private fun readSource(context: Context, songId: Long): Source {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, MusicUtil.getSongFileUri(songId), null)
            val format = (0 until extractor.trackCount)
                .map { extractor.getTrackFormat(it) }
                .first { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            fun int(key: String) = if (format.containsKey(key)) format.getInteger(key) else null
            Source(
                int(MediaFormat.KEY_SAMPLE_RATE)?.let { khz(it) },
                int("bits-per-sample")?.let { "$it-bit" },
                when (val count = int(MediaFormat.KEY_CHANNEL_COUNT)) {
                    null -> null
                    1 -> "Mono"
                    2 -> "Stereo"
                    else -> "$count ch"
                }
            )
        } catch (e: Exception) {
            Source(null, null, null)
        } finally {
            extractor.release()
        }
    }

    private fun khz(hz: Int): String =
        if (hz % 1000 == 0) "${hz / 1000} kHz" else String.format(Locale.US, "%.1f kHz", hz / 1000f)

    private companion object {
        const val SELECTED = 0x29FFFFFF
    }
}
