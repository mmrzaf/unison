package com.darius.unison.transfer

import com.darius.unison.model.PeerId

/**
 * Bounds total upload work while guaranteeing that one destination cannot consume parallel slots.
 *
 * Admission never waits. Coordinator scheduling should already have reserved capacity, so an
 * unexpected duplicate or stale socket is rejected rather than sitting in a handshake queue until
 * the destination times out.
 */
internal class TransferUploadGate(
    private val maxConcurrentUploads: Int,
    private val maxConcurrentPerDestination: Int = 1,
) {
    private val lock = Any()
    private val activeUploads = mutableMapOf<PeerId, Int>()

    init {
        require(maxConcurrentUploads > 0) { "Upload concurrency must be positive" }
        require(maxConcurrentPerDestination > 0) {
            "Per-destination upload concurrency must be positive"
        }
        require(maxConcurrentPerDestination <= maxConcurrentUploads) {
            "Per-destination upload concurrency cannot exceed total upload capacity"
        }
    }

    /** Runs [block] when capacity is free; returns false without running it otherwise. */
    suspend fun tryWithPermit(peerId: PeerId, block: suspend () -> Unit): Boolean {
        if (!tryAcquire(peerId)) return false
        try {
            block()
        } finally {
            release(peerId)
        }
        return true
    }

    private fun tryAcquire(peerId: PeerId): Boolean =
        synchronized(lock) {
            val forPeer = activeUploads[peerId] ?: 0
            if (forPeer >= maxConcurrentPerDestination) return@synchronized false
            if (activeUploads.values.sum() >= maxConcurrentUploads) return@synchronized false
            activeUploads[peerId] = forPeer + 1
            true
        }

    private fun release(peerId: PeerId) {
        synchronized(lock) {
            val remaining = checkNotNull(activeUploads[peerId]) - 1
            if (remaining == 0) activeUploads.remove(peerId) else activeUploads[peerId] = remaining
        }
    }
}
