package com.darius.unison.room

import com.darius.unison.model.TrackId
import com.darius.unison.room.port.PlaybackSource

/**
 * This phone's verified media sources for the current room session. The room actor is its only
 * reader and writer, so player work receives resolved URIs instead of reading storage itself. A
 * missing key means "not probed yet"; a null value means "probed and unavailable".
 */
internal class LocalMediaIndex {
    private val sources = mutableMapOf<TrackId, PlaybackSource?>()

    fun markAvailable(trackId: TrackId, source: PlaybackSource) {
        sources[trackId] = source
    }

    fun markUnavailable(trackId: TrackId) {
        sources[trackId] = null
    }

    fun isProbed(trackId: TrackId): Boolean = sources.containsKey(trackId)

    fun source(trackId: TrackId): PlaybackSource? = sources[trackId]

    fun isAvailable(trackId: TrackId): Boolean = sources[trackId] != null

    fun availableTrackIds(): Set<TrackId> = sources.filterValues { it != null }.keys.toSet()

    fun clear() = sources.clear()
}
