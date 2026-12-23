package com.darius.unison.playback

import com.darius.unison.model.CoordinatorTerm
import com.darius.unison.model.PeerId
import com.darius.unison.model.QueueItemId
import com.darius.unison.model.RoomSnapshot
import com.darius.unison.protocol.ProtocolBody
import com.darius.unison.util.MonotonicClock
import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackEffectQueueTest {
    private val item = QueueItemId("item")

    @Test
    fun transportMutationsApplyOneAtATimeInCanonicalOrder() = runBlocking {
        val applied = Collections.synchronizedList(mutableListOf<String>())
        withQueue(apply = { body, _, _ -> applied += body::class.simpleName.orEmpty() }) { queue ->
            queue.submit(ProtocolBody.PlayScheduled(item, 0, 0, "play"))
            queue.submit(ProtocolBody.PauseScheduled(item, 0, 0, "pause"))
            queue.submit(ProtocolBody.SeekScheduled(item, 500, true, 0, "seek"))

            awaitUntil { queue.metrics().applied == 3L }
            assertEquals(
                listOf("PlayScheduled", "PauseScheduled", "SeekScheduled"),
                applied.toList(),
            )
        }
    }

    @Test
    fun mutationsWithoutAnExactPlayerEffectAreNeverQueued() = runBlocking {
        val applied = Collections.synchronizedList(mutableListOf<String>())
        withQueue(apply = { body, _, _ -> applied += body::class.simpleName.orEmpty() }) { queue ->
            queue.submit(ProtocolBody.ClockReady(true))
            queue.submit(ProtocolBody.QueueItemsAdded(emptyList()))
            queue.submit(ProtocolBody.QueueItemMoved(item, 0))
            queue.submit(ProtocolBody.QueueCleared)
            queue.submit(ProtocolBody.PauseScheduled(item, 0, 0, "pause"))

            awaitUntil { queue.metrics().applied == 1L }
            assertEquals(listOf("PauseScheduled"), applied.toList())
            assertEquals(1L, queue.metrics().submitted)
        }
    }

    @Test
    fun aFailedEffectIsReportedAndTheQueueContinues() = runBlocking {
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        withQueue(
            apply = { body, _, _ -> if (body is ProtocolBody.PlayScheduled) error("broken") },
            onFailure = { _, error, _ -> failures += error },
        ) { queue ->
            queue.submit(ProtocolBody.PlayScheduled(item, 0, 0, "play"))
            queue.submit(ProtocolBody.PauseScheduled(item, 0, 0, "pause"))

            awaitUntil { queue.metrics().applied == 1L }
            assertEquals("broken", failures.single().message)
            assertEquals(1L, queue.metrics().failures)
        }
    }

    @Test
    fun timingSeparatesQueueWaitFromApplyDuration() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val pauseTiming = CompletableDeferred<PlaybackEffectQueue.Timing>()
        withQueue(
            apply = { body, _, _ ->
                if (body is ProtocolBody.PlayScheduled) {
                    started.complete(Unit)
                    release.await()
                }
            },
            onTiming = { if (it.mutationType == "PauseScheduled") pauseTiming.complete(it) },
        ) { queue ->
            queue.submit(ProtocolBody.PlayScheduled(item, 0, 0, "play"))
            withTimeout(2_000) { started.await() }
            queue.submit(ProtocolBody.PauseScheduled(item, 0, 0, "pause"))
            delay(20)
            release.complete(Unit)

            val timing = withTimeout(2_000) { pauseTiming.await() }
            assertTrue(timing.submissionToStartNs >= 20_000_000L)
            assertTrue(timing.applyDurationNs < timing.submissionToStartNs)
        }
    }

    @Test
    fun resetForSessionDropsQueuedWorkFromTheEndedSession() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val applied = Collections.synchronizedList(mutableListOf<String>())
        withQueue(
            apply = { body, _, _ ->
                val commandId = (body as ProtocolBody.PauseScheduled).commandId.orEmpty()
                applied += commandId
                if (commandId == "old-1") {
                    started.complete(Unit)
                    release.await()
                }
            }
        ) { queue ->
            queue.submit(ProtocolBody.PauseScheduled(item, 0, 0, "old-1"))
            withTimeout(2_000) { started.await() }
            queue.submit(ProtocolBody.PauseScheduled(item, 0, 0, "old-2"))

            queue.resetForSession()
            queue.submit(ProtocolBody.PauseScheduled(item, 0, 0, "new-1"))
            release.complete(Unit)

            awaitUntil { queue.metrics().applied == 2L }
            assertEquals(listOf("old-1", "new-1"), applied.toList())
        }
    }

    private suspend fun withQueue(
        apply: suspend (ProtocolBody, RoomSnapshot, PlaybackEffectQueue.Context) -> Unit,
        onFailure: (ProtocolBody, Throwable, PlaybackEffectQueue.Timing) -> Unit = { _, error, _ ->
            throw error
        },
        onTiming: (PlaybackEffectQueue.Timing) -> Unit = {},
        block: suspend (PlaybackEffectQueue) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val queue =
            PlaybackEffectQueue(
                scope = scope,
                clock = MonotonicClock(System::nanoTime),
                apply = apply,
                onFailure = onFailure,
                onTiming = onTiming,
            )
        try {
            block(queue)
        } finally {
            queue.close()
            scope.cancel()
        }
    }

    private suspend fun awaitUntil(condition: () -> Boolean) =
        withTimeout(2_000) { while (!condition()) delay(5) }

    private fun PlaybackEffectQueue.submit(body: ProtocolBody) =
        submit(body, SNAPSHOT, PlaybackEffectQueue.Context(executable = true, coordinator = true))

    private companion object {
        val SNAPSHOT =
            RoomSnapshot(
                roomId = "room",
                roomName = "Room",
                term = CoordinatorTerm(1, PeerId("peer")),
                sequence = 1,
            )
    }
}
