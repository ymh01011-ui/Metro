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
package code.name.monkey.retromusic.lyrics.translate

import android.content.Context
import android.view.View
import android.widget.Toast
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.lyrics.word.AppleLyricsView
import code.name.monkey.retromusic.lyrics.word.WordLyrics
import code.name.monkey.retromusic.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The translate button of the lyrics view, as in Apple Music. Every song starts with the
 * translation off (the button is faded). One tap on the button turns the translation on (full
 * button) and each line gets its translation under it; another tap turns it off again.
 */
class LyricsTranslationController(
    private val context: Context,
    private val lyricsView: AppleLyricsView,
    private val button: View,
    private val scope: CoroutineScope
) {

    private var song: Song? = null
    private var base: WordLyrics? = null
    private var job: Job? = null
    private var shownLanguage = ""

    /** Whether the translation is on for the current song. Never kept for the next song. */
    private var enabled = false
    private var stateSongId = -1L

    /** Whether the lyrics are on screen; the button is only there then. */
    var panelVisible = true
        set(value) {
            field = value
            updateButton()
            if (value) refresh()
        }

    init {
        button.setOnClickListener { toggle() }
        updateButton()
    }

    /** The lyrics of [song] were loaded ([lyrics] is null when it has none). */
    fun onLyrics(song: Song, lyrics: WordLyrics?) {
        job?.cancel()
        // A new song always starts with the translation off
        if (song.id != stateSongId) {
            stateSongId = song.id
            enabled = false
        }
        this.song = song
        base = lyrics
        shownLanguage = ""
        updateButton()
        // The lines appear at once; translations join them when ready
        if (lyrics != null) show(LyricsTranslator.apply(lyrics, null))
        render()
    }

    /** The song changed: forget its lyrics. */
    fun clear() {
        job?.cancel()
        base = null
        song = null
        updateButton()
    }

    /** Re-reads the language setting (it may have changed while the lyrics were on screen). */
    fun refresh() {
        if (base != null && enabled && shownLanguage != LyricsTranslator.targetLanguage()) render()
    }

    private fun updateButton() {
        button.visibility = if (panelVisible && base != null) View.VISIBLE else View.GONE
        // Faded while the translation is off, normal while it is on
        button.alpha = if (enabled) 1f else 0.5f
    }

    private fun toggle() {
        enabled = !enabled
        updateButton()
        render()
    }

    private fun render() {
        val lyrics = base ?: return
        val song = song ?: return
        job?.cancel()
        if (!enabled) {
            shownLanguage = ""
            show(LyricsTranslator.apply(lyrics, null))
            return
        }
        val saved = LyricsTranslator.cached(context, song, lyrics)
        if (saved != null) {
            shownLanguage = LyricsTranslator.targetLanguage()
            show(LyricsTranslator.apply(lyrics, saved))
            return
        }
        // Not translated yet: the lines stay as they are until the translation arrives
        job = scope.launch {
            val translated = LyricsTranslator.translate(context, song, lyrics)
            if (translated == null) {
                // Off again, so one tap tries once more
                enabled = false
                updateButton()
                val reason = LyricsTranslator.lastError
                if (reason.isNotBlank()) {
                    Toast.makeText(context, reason, Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(context, R.string.lyrics_translation_failed, Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            updateButton()
            shownLanguage = LyricsTranslator.targetLanguage()
            show(LyricsTranslator.apply(lyrics, translated))
        }
    }

    private fun show(lyrics: WordLyrics) {
        lyricsView.setLyrics(lyrics)
        lyricsView.prebuild()
    }
}
