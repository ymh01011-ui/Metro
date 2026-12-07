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
package code.name.monkey.retromusic.lyrics.download

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.transition.Fade
import code.name.monkey.appthemehelper.util.ToolbarContentTintHelper
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.databinding.FragmentLyricsDownloadBinding
import code.name.monkey.retromusic.extensions.accentColor
import code.name.monkey.retromusic.extensions.materialDialog
import code.name.monkey.retromusic.fragments.base.AbsMainActivityFragment
import code.name.monkey.retromusic.glide.RetroGlideExtension
import code.name.monkey.retromusic.glide.RetroGlideExtension.songCoverOptions
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.model.Song
import com.bumptech.glide.Glide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Opened by a long press on the player's lyrics button. Shows the current song's lyrics as LRC,
 * shifts all their time stamps by 0.1 s or 0.5 s, and downloads them from the lyrics databases.
 * Everything is saved as it happens, so there is no save button.
 */
class LyricsDownloadFragment : AbsMainActivityFragment(R.layout.fragment_lyrics_download) {

    // No toolbar menu here, so no reason to join the shared menu rebuilds
    override val registersMenuProvider: Boolean = false

    private var _binding: FragmentLyricsDownloadBinding? = null
    private val binding get() = _binding!!

    private lateinit var song: Song
    private var savedText = ""
    private var shiftTotalMs = 0L
    private var settingText = false
    private var loadJob: Job? = null
    private var downloadJob: Job? = null

    /** Every source's answer for [song], kept so the list can be reopened without asking again. */
    private var sourceOutcomes: List<SourceOutcome>? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        enterTransition = Fade()
        exitTransition = Fade()
        _binding = FragmentLyricsDownloadBinding.bind(view)

        binding.toolbar.setNavigationOnClickListener { findNavController().navigateUp() }
        ToolbarContentTintHelper.colorBackButton(binding.toolbar)

        val accent = accentColor()
        binding.downloadButton.accentColor()
        binding.progress.setIndicatorColor(accent)
        binding.badge.setCardBackgroundColor(ColorUtils.setAlphaComponent(accent, 0x33))
        binding.badgeText.setTextColor(accent)

        binding.minus05.setOnClickListener { shiftBy(-500L) }
        binding.minus01.setOnClickListener { shiftBy(-100L) }
        binding.plus01.setOnClickListener { shiftBy(100L) }
        binding.plus05.setOnClickListener { shiftBy(500L) }
        binding.downloadButton.setOnClickListener { startDownload() }
        binding.sourcesButton.setOnClickListener { openSources() }
        binding.lyricsEditor.doAfterTextChanged { if (!settingText) refreshMeta() }

        song = MusicPlayerRemote.currentSong
        showSong()
    }

    // ---- Song ---------------------------------------------------------------------------------

    private fun showSong() {
        binding.songTitle.text = song.title
        binding.songArtist.text = song.artistName
        Glide.with(this)
            .load(RetroGlideExtension.getSongModel(song))
            .songCoverOptions(song)
            .dontAnimate()
            .into(binding.cover)
        shiftTotalMs = 0L
        sourceOutcomes = null
        binding.statusText.text = ""
        loadJob?.cancel()
        val requested = song
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val text = LyricsStore.loadEditable(requested)
            if (requested.id != song.id) return@launch
            setEditorText(text)
            savedText = text
        }
    }

    override fun onPlayingMetaChanged() {
        super.onPlayingMetaChanged()
        if (_binding == null || MusicPlayerRemote.currentSong.id == song.id) return
        downloadJob?.cancel()
        setBusy(false)
        saveNow()
        song = MusicPlayerRemote.currentSong
        showSong()
    }

    // ---- Editor ---------------------------------------------------------------------------------

    private fun editorText(): String = binding.lyricsEditor.text?.toString().orEmpty()

    private fun setEditorText(text: String) {
        settingText = true
        binding.lyricsEditor.setText(text)
        settingText = false
        refreshMeta()
    }

    private fun refreshMeta() {
        val text = editorText()
        binding.badgeText.setText(
            when {
                text.isBlank() -> R.string.lyrics_badge_empty
                LrcOffset.hasTimeTags(text) -> R.string.lyrics_badge_synced
                else -> R.string.lyrics_badge_plain
            }
        )
        val count = text.lineSequence().count { it.isNotBlank() }
        binding.lineCount.text = getString(R.string.lyrics_line_count, count)
    }

    private fun shiftBy(deltaMs: Long) {
        val text = editorText()
        if (!LrcOffset.hasTimeTags(text)) {
            Toast.makeText(requireContext(), R.string.lyrics_nothing_to_shift, Toast.LENGTH_SHORT).show()
            return
        }
        val scrollY = binding.editorScroll.scrollY
        setEditorText(LrcOffset.shift(text, deltaMs))
        binding.editorScroll.post { _binding?.editorScroll?.scrollTo(0, scrollY) }
        shiftTotalMs += deltaMs
        binding.statusText.text = getString(
            R.string.lyrics_offset_status,
            String.format(Locale.US, "%+.1f", shiftTotalMs / 1000.0)
        )
        saveNow()
    }

    /** Writes the editor's text if it changed since the last save. */
    private fun saveNow() {
        if (_binding == null || !::song.isInitialized) return
        val text = editorText().trim()
        if (text == savedText.trim()) return
        if (text.isBlank()) {
            LyricsStore.delete(song)
            savedText = ""
        } else if (LyricsStore.write(song, text)) {
            savedText = text
        } else {
            Toast.makeText(requireContext(), R.string.lyrics_save_failed, Toast.LENGTH_SHORT).show()
        }
    }

    // ---- Download -----------------------------------------------------------------------------

    private fun setBusy(busy: Boolean) {
        binding.downloadButton.isEnabled = !busy
        binding.sourcesButton.isEnabled = !busy
        binding.progress.isVisible = busy
    }

    private fun startDownload() {
        if (downloadJob?.isActive == true) return
        setBusy(true)
        val appContext = requireContext().applicationContext
        val requested = song
        val query = lyricsQuery(requested)
        binding.statusText.text = getString(R.string.lyrics_trying, LyricsDownloader.sourceNames.first())
        downloadJob = viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                LyricsDownloader.download(
                    query,
                    onStatus = { source ->
                        _binding?.statusText?.post {
                            _binding?.statusText?.text = appContext.getString(R.string.lyrics_trying, source)
                        }
                    },
                    cancelled = { !isActive }
                )
            }
            if (_binding == null || requested.id != song.id) return@launch
            setBusy(false)
            if (result == null) {
                binding.statusText.setText(R.string.lyrics_not_found)
                return@launch
            }
            applyResult(result)
        }
    }

    private fun applyResult(result: LyricsResult) {
        setEditorText(result.lrc)
        binding.editorScroll.scrollTo(0, 0)
        shiftTotalMs = 0L
        binding.statusText.text = getString(
            if (result.wordSynced) R.string.lyrics_downloaded_words else R.string.lyrics_downloaded_lines,
            result.source
        )
        saveNow()
    }

    private fun lyricsQuery(song: Song) = LyricsQuery(
        title = song.title,
        artist = song.artistName,
        album = song.albumName,
        durationMs = song.duration
    )

    // ---- Sources ------------------------------------------------------------------------------

    /** Asks every source (once per song), then lets the user pick: Auto first, then each source. */
    private fun openSources() {
        if (downloadJob?.isActive == true) return
        sourceOutcomes?.let {
            showSources(it)
            return
        }
        setBusy(true)
        val appContext = requireContext().applicationContext
        val requested = song
        val query = lyricsQuery(requested)
        binding.statusText.setText(R.string.lyrics_checking_sources)
        downloadJob = viewLifecycleOwner.lifecycleScope.launch {
            val outcomes = withContext(Dispatchers.IO) {
                LyricsDownloader.downloadAll(
                    query,
                    onProgress = { done, total ->
                        _binding?.statusText?.post {
                            _binding?.statusText?.text =
                                appContext.getString(R.string.lyrics_checking_sources_progress, done, total)
                        }
                    },
                    cancelled = { !isActive }
                )
            }
            if (_binding == null || requested.id != song.id) return@launch
            setBusy(false)
            binding.statusText.text = ""
            sourceOutcomes = outcomes
            showSources(outcomes)
        }
    }

    private fun showSources(outcomes: List<SourceOutcome>) {
        val auto = outcomes.firstNotNullOfOrNull { it.result }
        if (auto == null) {
            binding.statusText.setText(R.string.lyrics_not_found)
            return
        }
        val labels = ArrayList<String>(outcomes.size + 1)
        val results = ArrayList<LyricsResult?>(outcomes.size + 1)
        labels.add(getString(R.string.lyrics_source_auto, auto.source))
        results.add(auto)
        for (outcome in outcomes) {
            val result = outcome.result
            labels.add(
                when {
                    result == null -> getString(R.string.lyrics_source_none, outcome.source)
                    result.wordSynced -> getString(R.string.lyrics_source_words, outcome.source)
                    else -> getString(R.string.lyrics_source_lines, outcome.source)
                }
            )
            results.add(result)
        }
        // A source with nothing for this song stays in the list, greyed out and not clickable
        val adapter = object : ArrayAdapter<String>(
            requireContext(), android.R.layout.simple_list_item_1, labels
        ) {
            override fun isEnabled(position: Int) = results[position] != null

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                super.getView(position, convertView, parent).also {
                    it.alpha = if (results[position] != null) 1f else 0.4f
                }
        }
        materialDialog(R.string.lyrics_choose_source)
            .setAdapter(adapter) { _, which -> results[which]?.let { applyResult(it) } }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---- Lifecycle ----------------------------------------------------------------------------

    override fun onPause() {
        super.onPause()
        saveNow()
    }

    override fun onDestroyView() {
        saveNow()
        loadJob?.cancel()
        downloadJob?.cancel()
        super.onDestroyView()
        // Same as the lyrics page: bring the player back when leaving
        if (MusicPlayerRemote.playingQueue.isNotEmpty()) mainActivity.expandPanel()
        _binding = null
    }
}
