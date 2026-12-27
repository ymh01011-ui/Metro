/*
 * Copyright (c) 2019 Hemanth Savarala.
 *
 * Licensed under the GNU General Public License v3
 *
 * This is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by
 *  the Free Software Foundation either version 3 of the License, or (at your option) any later version.
 *
 * This software is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 */

package code.name.monkey.retromusic.repository

import android.content.Context
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.db.PlaylistWithSongs
import code.name.monkey.retromusic.fragments.search.Filter
import code.name.monkey.retromusic.model.Album
import code.name.monkey.retromusic.model.Artist
import code.name.monkey.retromusic.model.Genre
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.util.PreferenceUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/**
 * Searches a copy of the library kept in memory. Reading MediaStore for every typed letter
 * (and every genre one by one) took seconds; filtering lists takes milliseconds.
 */
class RealSearchRepository(
    private val songRepository: SongRepository,
    private val albumRepository: AlbumRepository,
    private val artistRepository: ArtistRepository,
    private val roomRepository: RoomRepository,
    private val genreRepository: GenreRepository,
) {
    private class Index(
        val songs: List<Song>,
        val artists: List<Artist>,
        val albums: List<Album>,
        val albumArtists: List<Artist>,
        val genres: List<Genre>,
        val playlists: List<PlaylistWithSongs>,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var ready: Index? = null

    @Volatile
    private var building: Deferred<Index>? = null

    /** (Re)reads the library in the background; the previous copy keeps answering meanwhile. */
    fun prepare() {
        pending()
    }

    @Synchronized
    private fun pending(): Deferred<Index> {
        building?.takeIf { it.isActive }?.let { return it }
        return scope.async { build().also { ready = it } }.also { building = it }
    }

    private suspend fun build(): Index {
        // the parts don't depend on each other, so they are read side by side
        val songs = scope.async { songRepository.songs() }
        val artists = scope.async {
            if (PreferenceUtil.multiArtistsEnabled) artistRepository.multiArtists()
            else artistRepository.artists()
        }
        val albums = scope.async { albumRepository.albums() }
        val albumArtists = scope.async { artistRepository.albumArtists() }
        val genres = scope.async { genreRepository.genres() }
        val playlists = scope.async { roomRepository.playlistWithSongs() }
        return Index(
            songs.await(), artists.await(), albums.await(),
            albumArtists.await(), genres.await(), playlists.await()
        )
    }

    suspend fun searchAll(context: Context, query: String?, filter: Filter): MutableList<Any> {
        val results = mutableListOf<Any>()
        if (query.isNullOrBlank()) return results
        val index = ready?.takeIf { it.songs.isNotEmpty() } ?: pending().await()

        fun <T : Any> section(title: Int, wanted: Filter, items: List<T>, name: (T) -> String) {
            if (filter != wanted && filter != Filter.NO_FILTER) return
            val found = items.filter { name(it).contains(query, ignoreCase = true) }
            if (found.isEmpty()) return
            results.add(context.getString(title))
            results.addAll(found)
        }
        section(R.string.songs, Filter.SONGS, index.songs) { it.title }
        section(R.string.artists, Filter.ARTISTS, index.artists) { it.name }
        section(R.string.albums, Filter.ALBUMS, index.albums) { it.title }
        section(R.string.album_artist, Filter.ALBUM_ARTISTS, index.albumArtists) { it.name }
        section(R.string.genres, Filter.GENRES, index.genres) { it.name }
        section(R.string.playlists, Filter.PLAYLISTS, index.playlists) {
            it.playlistEntity.playlistName
        }
        return results
    }
}
