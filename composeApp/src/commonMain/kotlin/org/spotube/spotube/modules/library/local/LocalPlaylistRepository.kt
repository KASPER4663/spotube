/*
 * Copyright (C) 2026 Kingkor Roy Tirtho and Spotube Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.spotube.spotube.modules.library.local

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.core.DataStore
import org.spotube.spotube.core.db.DatabaseKeys
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import kotlin.random.Random
import kotlin.time.Clock

/**
 * Owns the user's local playlists (a JSON document in the local playlists DataStore, following
 * [org.spotube.spotube.modules.library.local_tracks.media.LocalMediaCacheRepository]; wired to
 * [org.spotube.spotube.core.db.Database.localPlaylistsDataStore] in DI).
 *
 * Every mutation reads, transforms and writes the whole document inside a single
 * [androidx.datastore.preferences.core.Preferences.edit] so concurrent writers can't lose data.
 */
class LocalPlaylistRepository(private val store: DataStore<Preferences>) {
    private val json = Json {
        ignoreUnknownKeys = true
    }

    val playlistsFlow: Flow<List<LocalPlaylist>> = store.data
        .map { prefs ->
            prefs[DatabaseKeys.LOCAL_PLAYLISTS_STATE_KEY]?.let { raw ->
                runCatching { json.decodeFromString<List<LocalPlaylist>>(raw) }
                    .getOrDefault(emptyList())
            } ?: emptyList()
        }
        // A corrupted store file must degrade to "no playlists" instead of crashing every
        // collector; the next successful edit rewrites the file.
        .catch { emit(emptyList()) }

    suspend fun create(
        name: String,
        description: String? = null,
        coverBase64: String? = null,
        trackPaths: List<String> = emptyList(),
        items: List<LocalPlaylistItem> = emptyList()): LocalPlaylist {
        val initialItems = if (items.isNotEmpty()) items else trackPaths.distinct().map { LocalPlaylistItem.Local(it) }
        val playlist = LocalPlaylist(
            id = newLocalPlaylistId(),
            name = name.trim(),
            description = description?.trim()?.takeIf { it.isNotBlank() },
            coverBase64 = coverBase64?.takeIf { it.isNotBlank() },
            trackPaths = initialItems.filterIsInstance<LocalPlaylistItem.Local>().map { it.path },
            items = initialItems,
            createdAtEpochMs = Clock.System.now().toEpochMilliseconds()
        mutate { it + playlist }
        return playlist
    }

    /**
     * Applies [transform] to the playlist with [id]. Returning null from the transform removes
     * the playlist. The store is only written when the playlist was found (and changed).
     */
    suspend fun update(id: String, transform: (LocalPlaylist) -> LocalPlaylist?) {
        mutate { playlists ->
            val index = playlists.indexOfFirst { it.id == id }
            if (index < 0) return@mutate playlists
            val updated = transform(playlists[index]) ?: return@mutate playlists.filterNot { it.id == id }
            playlists.toMutableList().apply { set(index, updated) }
        }
    }

    suspend fun rename(id: String, name: String, description: String?, coverBase64: String?) =
        update(id) { playlist ->
            playlist.copy(
                name = name.trim().ifBlank { playlist.name },
                description = description?.trim()?.takeIf { it.isNotBlank() },
                // A null coverBase64 keeps the current cover; an empty string removes it.
                coverBase64 = when (coverBase64) {
                    null -> playlist.coverBase64
                    "" -> null
                    else -> coverBase64
                })
        }

    suspend fun delete(id: String) {
        mutate { playlists -> playlists.filterNot { it.id == id } }
    }

    /** Appends tracks that aren't in the playlist yet, keeping the existing order. */
    suspend fun addTracks(id: String, trackPaths: List<String>) {
        if (trackPaths.isEmpty()) return
        update(id) { playlist ->
            val existingPaths = playlist.orderedItems()
                .filterIsInstance<LocalPlaylistItem.Local>()
                .map { it.path }
                .toSet()
            val additions = trackPaths.distinct()
                .filterNot { it in existingPaths }
                .map { LocalPlaylistItem.Local(it) }
            val nextItems = playlist.orderedItems() + additions
            playlist.copy(
                trackPaths = nextItems.filterIsInstance<LocalPlaylistItem.Local>().map { it.path },
                items = nextItems
            )
        }
    }

    /** Appends provider tracks to any device playlist, preserving order and avoiding duplicates. */
    suspend fun addStreamingTracks(id: String, tracks: List<MetadataTrack>) {
        if (tracks.isEmpty()) return
        update(id) { playlist ->
            val existingIds = playlist.orderedItems()
                .filterIsInstance<LocalPlaylistItem.Streaming>()
                .map { it.track.id }
                .toSet()
            val additions = tracks.distinctBy { it.id }
                .filterNot { it.id in existingIds }
                .map { LocalPlaylistItem.Streaming(it) }
            val nextItems = playlist.orderedItems() + additions
            playlist.copy(
                trackPaths = nextItems.filterIsInstance<LocalPlaylistItem.Local>().map { it.path },
                items = nextItems
            )
        }
    }

    /** Removes an item by its stable local path or provider track id. */
    suspend fun removeItem(id: String, item: LocalPlaylistItem) {
        update(id) { playlist ->
            val next = playlist.orderedItems().filterNot { it == item }
            playlist.copy(
                items = next,
                trackPaths = next.filterIsInstance<LocalPlaylistItem.Local>().map { it.path }
            )
        }
    }

    /** Moves an item within the mixed playlist without separating local and online tracks. */
    suspend fun moveItem(id: String, fromIndex: Int, toIndex: Int) {
        update(id) { playlist ->
            val items = playlist.orderedItems().toMutableList()
            if (fromIndex !in items.indices || toIndex !in items.indices) return@update playlist
            items.add(toIndex, items.removeAt(fromIndex))
            playlist.copy(
                items = items,
                trackPaths = items.filterIsInstance<LocalPlaylistItem.Local>().map { it.path }
            )
        }
    }

    suspend fun removeTrack(id: String, trackPath: String) {
        update(id) { playlist ->
            val nextItems = playlist.orderedItems().filterNot {
                it is LocalPlaylistItem.Local && it.path == trackPath
            }
            playlist.copy(
                trackPaths = playlist.trackPaths.filterNot { it == trackPath },
                items = nextItems
            )
        }
    }

    /** Rewrite references after physical file moves, without changing playlist order. */
    suspend fun remapMovedTracks(destinations: Map<String, String>) {
        if (destinations.isEmpty()) return
        mutate { playlists ->
            playlists.map { playlist ->
                val remappedItems = playlist.orderedItems().map { item ->
                    if (item is LocalPlaylistItem.Local) item.copy(path = destinations[item.path] ?: item.path) else item
                }.distinct()
                playlist.copy(
                    trackPaths = playlist.trackPaths.map { destinations[it] ?: it }.distinct(),
                    items = remappedItems
                )
            }
        }
    }

    suspend fun moveTrack(id: String, fromIndex: Int, toIndex: Int) {
        update(id) { playlist ->
            val items = playlist.orderedItems().toMutableList()
            val localItems = items.filterIsInstance<LocalPlaylistItem.Local>()
            if (fromIndex !in localItems.indices || toIndex !in localItems.indices) return@update playlist
            val fromPath = localItems[fromIndex].path
            val toPath = localItems[toIndex].path
            val fromItemIndex = items.indexOfFirst { it is LocalPlaylistItem.Local && it.path == fromPath }
            val toItemIndex = items.indexOfFirst { it is LocalPlaylistItem.Local && it.path == toPath }
            items.add(toItemIndex, items.removeAt(fromItemIndex))
            playlist.copy(
                trackPaths = items.filterIsInstance<LocalPlaylistItem.Local>().map { it.path },
                items = items
            )
        }
    }

    private suspend fun mutate(transform: (List<LocalPlaylist>) -> List<LocalPlaylist>) {
        store.edit { prefs ->
            val current = prefs[DatabaseKeys.LOCAL_PLAYLISTS_STATE_KEY]?.let { raw ->
                runCatching { json.decodeFromString<List<LocalPlaylist>>(raw) }.getOrNull()
            } ?: emptyList()
            val next = transform(current)
            prefs[DatabaseKeys.LOCAL_PLAYLISTS_STATE_KEY] = json.encodeToString(next)
        }
    }

    private fun newLocalPlaylistId(): String =
        LOCAL_PLAYLIST_ID_PREFIX + Random.Default.nextBytes(16).joinToString("") {
            it.toString(16).padStart(2, '0')
        }
}
