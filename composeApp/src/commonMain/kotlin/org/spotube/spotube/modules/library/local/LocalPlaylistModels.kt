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

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack

/**
 * A single ordered item in a device-stored playlist. Streaming tracks retain their provider
 * metadata so the playlist remains independent of the provider's playlist API.
 */
@Serializable
sealed interface LocalPlaylistItem {
    @Serializable
    @SerialName("local")
    data class Local(val path: String) : LocalPlaylistItem

    @Serializable
    @SerialName("streaming")
    data class Streaming(val track: MetadataTrack) : LocalPlaylistItem
}

/**
 * A user-created playlist stored on this device. Older local playlists continue to use
 * [trackPaths]; [items] is populated for hybrid playlists and stores mixed order.
 */
@Serializable
data class LocalPlaylist(
    /** Stable unique id, always prefixed with [LOCAL_PLAYLIST_ID_PREFIX] to never collide with online playlist ids. */
    val id: String,
    val name: String,
    val description: String? = null,
    /** Downscaled JPEG cover, base64-encoded; `null` falls back to the first track's embedded art. */
    val coverBase64: String? = null,
    /** Legacy/local-only track paths in user-chosen order. Kept for backwards compatibility. */
    val trackPaths: List<String> = emptyList(),
    val createdAtEpochMs: Long = 0,
    /** True when this device-stored playlist can contain both local and online tracks. */
    val isHybrid: Boolean = false,
    /** Ordered mixed items. Empty on older local playlists, which are read from [trackPaths]. */
    val items: List<LocalPlaylistItem> = emptyList()
) {
    /** Returns the authoritative order, transparently migrating legacy local-only playlists. */
    fun orderedItems(): List<LocalPlaylistItem> =
        if (items.isNotEmpty()) items
        else trackPaths.map { LocalPlaylistItem.Local(it) }
}

const val LOCAL_PLAYLIST_ID_PREFIX = "local:"

fun isLocalPlaylistId(id: String): Boolean = id.startsWith(LOCAL_PLAYLIST_ID_PREFIX)
