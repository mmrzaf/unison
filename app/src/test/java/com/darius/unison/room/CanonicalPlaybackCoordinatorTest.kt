package com.darius.unison.room

import com.darius.unison.harness.SimClock
import com.darius.unison.harness.SimulatedPlayer
import com.darius.unison.model.CanonicalPlaybackState
import com.darius.unison.model.CoordinatorTerm
import com.darius.unison.model.PeerId
import com.darius.unison.model.QueueItem
import com.darius.unison.model.RoomSnapshot
import com.darius.unison.model.TrackDescriptor
import com.darius.unison.model.TrackId
import com.darius.unison.model.TransportCommandPhase
import com.darius.unison.playback.PlayerExecutor
import com.darius.unison.protocol.ProtocolBody
import com.darius.unison.sync.ClockSyncEngine
import com.darius.unison.util.DiagnosticLog
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class CanonicalPlaybackCoordinatorTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    /**
     * A recovery reference can repeat a command this phone is still waiting to run. Scheduling a
     * repair for it would supersede the command and flush the decoder a second time.
     */
    @Test
    fun aReferenceInsideTheLeadTimeLeavesTheScheduledCommandAlone() = runTest {
        val guest = Guest(this, temporaryFolder)
        guest.player.setQueue(emptyList(), guest.item.queueItemId, 0L)
        val executeAtNs = guest.clockSync.coordinatorNowNs() + LEAD_NS
        val canonical =
            CanonicalPlaybackState(
                queueItemId = guest.item.queueItemId,
                positionAtTimestampMs = 0L,
                coordinatorTimestampNs = executeAtNs,
                isPlaying = true,
                revision = 2L,
            )
        guest.snapshot = guest.snapshot.copy(sequence = 2L, playback = canonical)
        guest.executor.schedulePlay(guest.item.queueItemId, 0L, executeAtNs, COMMAND_ID)

        guest.coordinator.applyRemoteSync(
            ProtocolBody.PlaybackStateSync(
                playback = canonical,
                canonicalSequence = 2L,
                queueRevision = guest.snapshot.queueRevision,
                recovery = true,
            )
        )
        advanceTimeBy(1_000L)

        assertEquals(
            listOf(TransportCommandPhase.SETTLED),
            guest.phases.filter(TransportCommandPhase::isTerminal),
        )
        assertEquals(1, guest.player.playCalls.get())
        assertEquals(0, guest.player.seekItemCalls.get())
    }

    private class Guest(scope: TestScope, folder: TemporaryFolder) {
        private val clock = SimClock(scope.testScheduler)
        private val log = DiagnosticLog(folder.newFile("diagnostics.log"), clock)
        val phases = mutableListOf<TransportCommandPhase>()
        val player = SimulatedPlayer(clock)
        val clockSync = ClockSyncEngine(clock)
        val executor =
            PlayerExecutor(
                player = player,
                clock = clock,
                dispatcher = StandardTestDispatcher(scope.testScheduler),
                clockSync = clockSync,
                scope = scope.backgroundScope,
                log = log,
                onError = {},
                onCommandPhase = { id, phase, _ -> if (id == COMMAND_ID) phases += phase },
                usesLocalCoordinatorClock = { false },
            )
        val item =
            QueueItem.create(
                TrackDescriptor(TrackId("a".repeat(64)), sizeBytes = 1L, durationMs = 60_000L),
                HOST,
            )
        var snapshot =
            RoomSnapshot(
                roomId = "room",
                roomName = "Room",
                term = CoordinatorTerm(1L, HOST),
                sequence = 1L,
                queue = listOf(item),
            )
        val coordinator =
            CanonicalPlaybackCoordinator(
                player = player,
                playerExecutor = executor,
                clock = clock,
                clockSync = clockSync,
                playbackSession =
                    PlaybackSessionCoordinator(
                        playbackStatusReportIntervalNs = 1L,
                        clockQualityReportIntervalNs = 1L,
                    ),
                localPeerId = { PeerId("guest") },
                isCoordinator = { false },
                snapshotProvider = { snapshot },
                refreshPlayerQueue = {},
                isQueueItemExecutable = { true },
                scheduleQueueRefresh = {},
                requestSnapshot = {},
                send = { _, _ -> },
                log = log,
                futureCommandToleranceNs = 5_000_000L,
            )

        init {
            repeat(CLOCK_SAMPLES) {
                scope.advanceTimeBy(100L)
                val ping = clockSync.createPing()
                val now = clock.nowNs()
                clockSync.recordPong(ping.pingId, ping.localSendNs, now, now, now)
            }
            assertTrue("the guest clock is synchronized", clockSync.synchronized)
        }
    }

    private companion object {
        val HOST = PeerId("host")
        const val COMMAND_ID = "play"
        const val LEAD_NS = 200_000_000L
        const val CLOCK_SAMPLES = 8
    }
}
