package com.darius.unison.room

import com.darius.unison.harness.SimulatedPlayer
import com.darius.unison.model.CanonicalPlaybackState
import com.darius.unison.model.CoordinatorTerm
import com.darius.unison.model.MemberSnapshot
import com.darius.unison.model.PeerId
import com.darius.unison.model.QueueItem
import com.darius.unison.model.RetentionPolicy
import com.darius.unison.model.RoomSnapshot
import com.darius.unison.model.TrackDescriptor
import com.darius.unison.model.TrackId
import com.darius.unison.playback.PlayerExecutor
import com.darius.unison.room.port.PlaybackSource
import com.darius.unison.room.port.TrackStore
import com.darius.unison.storage.ManagedFileLeaseReason
import com.darius.unison.storage.ManagedFileStore
import com.darius.unison.sync.ClockSyncEngine
import com.darius.unison.util.DiagnosticLog
import com.darius.unison.util.MonotonicClock
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackDirectorTest {
    @Test
    fun revalidatesSourceBeforePlaybackAndSurfacesDisappearance() = runBlocking {
        val root =
            File(
                System.getProperty("java.io.tmpdir"),
                "unison-playback-director-${System.nanoTime()}",
            )
        root.mkdirs()
        val clock = MonotonicClock(System::nanoTime)
        val log = DiagnosticLog(File(root, "diagnostics.ndjson"), clock)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val trackId = TrackId("a".repeat(64))
            val descriptor =
                TrackDescriptor(
                    trackId = trackId,
                    sizeBytes = 8,
                    mimeType = "audio/wav",
                    durationMs = 1_000,
                    title = "Track",
                )
            val source = PlaybackSource("content://unison/track", descriptor.sizeBytes)
            val store = FakeTrackStore().apply { sources[trackId] = source }
            val player = SimulatedPlayer(clock)
            val executor =
                PlayerExecutor(
                    player = player,
                    clock = clock,
                    clockSync = ClockSyncEngine(clock),
                    scope = scope,
                    dispatcher = Dispatchers.Unconfined,
                    log = log,
                    onError = {},
                )
            val director =
                PlaybackDirector(
                    tracks = store,
                    player = player,
                    playerExecutor = executor,
                    clock = clock,
                    clockSync = ClockSyncEngine(clock),
                    ioDispatcher = Dispatchers.Unconfined,
                    isCoordinator = { true },
                    diagnostics = RoomDiagnostics(log),
                )
            val peer = PeerId("local")
            val item = QueueItem.create(descriptor, peer)
            val snapshot =
                RoomSnapshot(
                    roomId = "room",
                    roomName = "Room",
                    term = CoordinatorTerm(1, peer),
                    sequence = 1,
                    members = listOf(MemberSnapshot(peer, "Local")),
                    queue = listOf(item),
                    playback = CanonicalPlaybackState(item.queueItemId, 0, 0, isPlaying = false),
                )

            val initial = director.refreshPlayerQueue(snapshot, emptySet())
            assertTrue(initial.applied)
            assertTrue(trackId in initial.newlyAvailableTrackIds)
            assertTrue(director.isAvailable(trackId))
            assertEquals(item.queueItemId, player.state.value.queueItemId)

            store.sources.remove(trackId)
            val missing = director.refreshPlayerQueue(snapshot, emptySet())
            assertTrue(missing.applied)
            assertTrue(trackId in missing.newlyUnavailableTrackIds)
            assertFalse(director.isAvailable(trackId))
            assertNull(player.state.value.queueItemId)

            store.sources[trackId] = source
            val restored = director.refreshPlayerQueue(snapshot, emptySet())
            assertTrue(trackId in restored.newlyAvailableTrackIds)
            assertTrue(director.isAvailable(trackId))
            assertEquals(item.queueItemId, player.state.value.queueItemId)
        } finally {
            log.close()
            scope.cancel()
            root.deleteRecursively()
        }
    }

    private class FakeTrackStore : TrackStore {
        val sources = mutableMapOf<TrackId, PlaybackSource>()

        override suspend fun getMany(trackIds: List<TrackId>): List<TrackDescriptor> = emptyList()

        override suspend fun requireReadableFile(trackId: TrackId): File? = null

        override suspend fun requireReadableFileWithLease(
            trackId: TrackId,
            reason: ManagedFileLeaseReason,
        ): ManagedFileStore.LeasedManagedFile? = null

        override suspend fun requirePlaybackSource(trackId: TrackId): PlaybackSource? =
            sources[trackId]

        override suspend fun registerManagedFile(
            descriptor: TrackDescriptor,
            retentionPolicy: RetentionPolicy,
        ) = Unit

        override suspend fun hasVerifiedSource(trackId: TrackId): Boolean = sources[trackId] != null

        override suspend fun touchTemporary(trackId: TrackId) = Unit

        override suspend fun markPlayed(trackId: TrackId) = Unit
    }
}
