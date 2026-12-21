package com.darius.unison.room

import com.darius.unison.model.QueueItem
import com.darius.unison.model.QueueItemId
import com.darius.unison.model.RoomSnapshot
import com.darius.unison.model.TrackId
import com.darius.unison.playback.LocalPlayableItem
import com.darius.unison.playback.PlayerExecutor
import com.darius.unison.playback.PlayerPort
import com.darius.unison.room.port.PlaybackSource
import com.darius.unison.room.port.TrackStore
import com.darius.unison.sync.ClockSyncEngine
import com.darius.unison.util.MonotonicClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Owns player-facing local source resolution, queue refresh, and the playback window. It never
 * writes canonical room state: the room actor decides when to refresh, and this director only
 * validates local sources and turns an already-decided snapshot into one Media3 queue mutation.
 */
internal class PlaybackDirector(
    private val tracks: TrackStore,
    private val player: PlayerPort,
    private val playerExecutor: PlayerExecutor,
    private val clock: MonotonicClock,
    private val clockSync: ClockSyncEngine,
    private val ioDispatcher: CoroutineDispatcher,
    private val isCoordinator: () -> Boolean,
    private val diagnostics: RoomDiagnostics,
) {
    data class RefreshResult(
        val applied: Boolean,
        val newlyAvailableTrackIds: Set<TrackId>,
        val newlyUnavailableTrackIds: Set<TrackId>,
    )

    private val localMedia = LocalMediaIndex()

    fun clearMedia() = localMedia.clear()

    fun markAvailable(trackId: TrackId, source: PlaybackSource) {
        localMedia.markAvailable(trackId, source)
    }

    fun markUnavailable(trackId: TrackId) {
        localMedia.markUnavailable(trackId)
    }

    fun isProbed(trackId: TrackId): Boolean = localMedia.isProbed(trackId)

    fun isAvailable(trackId: TrackId): Boolean = localMedia.isAvailable(trackId)

    fun availableTrackIds(): Set<TrackId> = localMedia.availableTrackIds()

    fun cachedSource(trackId: TrackId): PlaybackSource? = localMedia.source(trackId)

    fun playerWindowQueue(snapshot: RoomSnapshot): List<QueueItem> =
        PlaybackQueuePolicy.playerWindow(
            snapshot = snapshot,
            historyCount = PLAYER_HISTORY_ITEMS,
            upcomingCount =
                maxOf(TrackPrefetchPolicy.DEFAULT_UPCOMING_COUNT + 2, PLAYER_UPCOMING_ITEMS),
        )

    suspend fun resolveSource(trackId: TrackId): PlaybackSource? =
        withContext(ioDispatcher) {
            try {
                tracks.requirePlaybackSource(trackId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                diagnostics.warn(
                    "storage.track.read_failed",
                    error,
                    "track.id" to trackId.value.take(12),
                )
                null
            }
        }

    /**
     * Revalidates every source in the player window before Media3 sees it. Managed files use the
     * file-store verification cache; linked documents are checked against recorded size and
     * modification time. A changed or missing linked source is removed from the queue instead of
     * falling back to another source or silently copying.
     */
    suspend fun refreshPlayerQueue(
        snapshot: RoomSnapshot,
        preparedQueueItemIds: Set<QueueItemId>,
        preferredCurrentQueueItemId: QueueItemId? = null,
        preferredPositionMs: Long? = null,
    ): RefreshResult {
        val windowQueue = playerWindowQueue(snapshot)
        val trackIds = windowQueue.map { it.track.trackId }.distinct()
        val sources =
            withContext(ioDispatcher) {
                trackIds.associateWith { trackId ->
                    try {
                        tracks.requirePlaybackSource(trackId)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        diagnostics.warn(
                            "storage.track.validate_failed",
                            error,
                            "track.id" to trackId.value.take(12),
                        )
                        null
                    }
                }
            }
        val newlyAvailable = linkedSetOf<TrackId>()
        val newlyUnavailable = linkedSetOf<TrackId>()
        for (trackId in trackIds) {
            val source = sources[trackId]
            val wasProbed = localMedia.isProbed(trackId)
            val cached = localMedia.source(trackId)
            if (source != null) {
                localMedia.markAvailable(trackId, source)
                if (!wasProbed || cached == null) newlyAvailable += trackId
            } else {
                localMedia.markUnavailable(trackId)
                if (!wasProbed || cached != null) newlyUnavailable += trackId
            }
        }
        val readableTrackIds = sources.filterValues { it != null }.keys
        val allowedByRoom =
            PlaybackQueuePolicy.playableItems(
                snapshot = snapshot.copy(queue = windowQueue),
                readableTrackIds = readableTrackIds,
                preparedQueueItemIds = preparedQueueItemIds,
            )
        val playable = allowedByRoom.mapNotNull { item ->
            sources[item.track.trackId]?.let { source ->
                LocalPlayableItem(
                    queueItemId = item.queueItemId,
                    track = item.track,
                    uri = source.uri,
                )
            }
        }
        val localBeforeApply = player.state.value
        // Canonical playback changes are published before their synchronized execution time. A
        // preparation or availability refresh during that window may preload the target, but it
        // must not select it early. Protect the currently audible item until the scheduled
        // transport operation settles, then the timestamp-bound refresh selects canonical state.
        val protectedCurrentQueueItemId =
            preferredCurrentQueueItemId
                ?: localBeforeApply.queueItemId.takeIf { playerExecutor.hasPendingTransport }
        val protectedPositionMs =
            preferredPositionMs
                ?: localBeforeApply.positionMs.takeIf { playerExecutor.hasPendingTransport }
        val current =
            protectedCurrentQueueItemId?.takeIf { id -> playable.any { it.queueItemId == id } }
                ?: snapshot.playback.queueItemId?.takeIf { id ->
                    playable.any { it.queueItemId == id }
                }
                ?: playable.firstOrNull()?.queueItemId
        val currentPosition =
            when {
                current == protectedCurrentQueueItemId && protectedPositionMs != null ->
                    protectedPositionMs
                player.state.value.queueItemId == current -> player.state.value.positionMs
                else -> projectedCanonicalPosition(snapshot)
            }
        val applied = playerExecutor.maintenanceIfTransportIdle {
            setQueue(playable, current, currentPosition)
        }
        return RefreshResult(applied, newlyAvailable, newlyUnavailable)
    }

    private fun projectedCanonicalPosition(snapshot: RoomSnapshot): Long {
        val coordinatorNowNs =
            when {
                isCoordinator() -> clock.nowNs()
                clockSync.synchronized -> clockSync.coordinatorNowNs()
                // Before clock lock, the coordinator timestamp has no relationship to this
                // device's monotonic clock. Hold the reference position instead of inventing one.
                else -> snapshot.playback.coordinatorTimestampNs
            }
        return snapshot.playback.projectedPositionMs(coordinatorNowNs)
    }

    private companion object {
        const val PLAYER_HISTORY_ITEMS = 2
        const val PLAYER_UPCOMING_ITEMS = 12
    }
}
