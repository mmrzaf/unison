package com.darius.unison.playback

import com.darius.unison.model.RoomSnapshot
import com.darius.unison.protocol.ProtocolBody
import com.darius.unison.util.MonotonicClock
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Ordered queue of exact transport effects. Room state (media readiness, the timeline window,
 * transfer demands) is prepared by the room actor; this queue only turns already-decided transport
 * mutations into Media3 work, one at a time and in canonical order.
 *
 * Submission never suspends and never drops work after a canonical commit: the queue is unbounded
 * because its only producer is the room actor, whose exact commands are bounded by user and
 * coordinator commands.
 */
class PlaybackEffectQueue(
    scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val apply: suspend (ProtocolBody, RoomSnapshot, Context) -> Unit,
    private val onFailure: (ProtocolBody, Throwable, Timing) -> Unit,
    private val onTiming: (Timing) -> Unit = {},
) : AutoCloseable {

    data class Metrics(
        val submitted: Long = 0L,
        val applied: Long = 0L,
        val failures: Long = 0L,
    )

    data class Timing(
        val mutationType: String?,
        val submissionToStartNs: Long,
        val applyDurationNs: Long,
    )

    /** Everything the player needs to know, decided by the room actor. */
    data class Context(
        val executable: Boolean,
        val coordinator: Boolean,
        val sessionGeneration: Long = 0L,
    )

    private data class Work(
        val body: ProtocolBody,
        val snapshot: RoomSnapshot,
        val context: Context,
        val submittedNs: Long,
        val generation: Long,
    )

    private val metricsLock = Any()
    private var metrics = Metrics()
    private val generation = AtomicLong(0L)
    private val work = Channel<Work>(Channel.UNLIMITED)
    private val worker: Job = scope.launch {
        for (item in work) {
            if (item.generation == generation.get()) execute(item)
        }
    }

    /** Queues [body] when it is a transport mutation; every other mutation has no exact effect. */
    fun submit(body: ProtocolBody, snapshot: RoomSnapshot, context: Context) {
        if (!body.isExactTransport()) return
        updateMetrics { it.copy(submitted = it.submitted + 1) }
        work.trySend(Work(body, snapshot, context, clock.nowNs(), generation.get()))
    }

    private suspend fun execute(item: Work) {
        val startedNs = clock.nowNs()
        fun timing() =
            Timing(
                mutationType = item.body::class.simpleName,
                submissionToStartNs = (startedNs - item.submittedNs).coerceAtLeast(0L),
                applyDurationNs = (clock.nowNs() - startedNs).coerceAtLeast(0L),
            )
        try {
            apply(item.body, item.snapshot, item.context)
            updateMetrics { it.copy(applied = it.applied + 1) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            updateMetrics { it.copy(failures = it.failures + 1) }
            onFailure(item.body, error, timing())
        }
        onTiming(timing())
    }

    fun metrics(): Metrics = synchronized(metricsLock) { metrics }

    /** Invalidates queued work from the ended room session without disturbing the worker. */
    fun resetForSession() {
        generation.incrementAndGet()
    }

    fun resetMetrics() = updateMetrics { Metrics() }

    override fun close() {
        work.close()
        worker.cancel()
    }

    private fun updateMetrics(transform: (Metrics) -> Metrics) =
        synchronized(metricsLock) { metrics = transform(metrics) }

    private fun ProtocolBody.isExactTransport(): Boolean =
        this is ProtocolBody.PlayScheduled ||
            this is ProtocolBody.PauseScheduled ||
            this is ProtocolBody.SeekScheduled ||
            this is ProtocolBody.CurrentItemChanged
}
