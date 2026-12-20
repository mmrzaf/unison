package com.darius.unison.storage

import com.darius.unison.model.TrackId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serializes per-track source publication and deletion decisions.
 *
 * Database reference changes and the corresponding file-store delete obligation must be decided
 * against the same track state. The striped mutex is shared by TrackRepository and the background
 * cleanup worker; operations on different tracks still proceed concurrently.
 */
class TrackSourceMutationGate(stripes: Int = DEFAULT_STRIPES) {
    private val locks = Array(stripes.coerceAtLeast(1)) { Mutex() }

    suspend fun <T> withTrack(trackId: TrackId, block: suspend () -> T): T =
        locks[(trackId.value.hashCode() and Int.MAX_VALUE) % locks.size].withLock { block() }

    private companion object {
        const val DEFAULT_STRIPES = 64
    }
}
