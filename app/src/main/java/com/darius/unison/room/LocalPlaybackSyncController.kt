package com.darius.unison.room

import com.darius.unison.model.CanonicalPlaybackState
import com.darius.unison.model.RoomSnapshot
import com.darius.unison.playback.PlaybackSample
import com.darius.unison.playback.PlayerExecutor
import com.darius.unison.playback.PlayerPort
import com.darius.unison.playback.PlayerState
import com.darius.unison.sync.ClockEstimate
import com.darius.unison.sync.ClockSyncEngine
import com.darius.unison.sync.ClockSyncState
import com.darius.unison.sync.PlaybackSyncDecision
import com.darius.unison.sync.PlaybackSyncInput
import com.darius.unison.sync.PlaybackSyncProfile
import com.darius.unison.sync.PlaybackSyncState
import com.darius.unison.sync.PlaybackSyncTuning
import com.darius.unison.sync.SyncAction
import com.darius.unison.util.MonotonicClock
import kotlin.math.abs

/**
 * Owns the local playback feedback loop.
 *
 * Room serialization is deliberately not part of this loop: a slow join, transfer, snapshot or
 * storage operation must not delay sampling enough to manufacture a synchronization failure. The
 * controller reads immutable canonical snapshots and thread-safe clock/session estimates, then
 * submits every Media3 correction through [PlayerExecutor]. Room/network side effects remain with
 * RoomRuntime and are triggered separately at a much lower cadence. The controller is driven from a
 * room actor turn; the synchronization timer only publishes the next due event.
 */
internal class LocalPlaybackSyncController(
    private val player: PlayerPort,
    private val playerExecutor: PlayerExecutor,
    private val clock: MonotonicClock,
    private val clockSync: ClockSyncEngine,
    private val playbackSession: PlaybackSessionCoordinator,
    private val synchronization: PlaybackSynchronizationRuntime,
) {
    private var soloCoordinatorMode = false

    sealed interface TickResult {
        data class Evaluated(
            val sample: PlaybackSample,
            val canonical: CanonicalPlaybackState,
            val sampleCoordinatorNs: Long,
            val clockEstimate: ClockEstimate,
            val decision: PlaybackSyncDecision,
            val canonicalPositionMs: Long?,
        ) : TickResult

        data class Reacquiring(val reason: String) : TickResult

        /** An exact transport owns the player; do not evaluate or record a correction. */
        data object AwaitingTransport : TickResult
    }

    val tuning: PlaybackSyncTuning
        get() = synchronization.tuning

    val state: PlaybackSyncState
        get() = synchronization.state

    fun intervalMs(snapshot: RoomSnapshot?, playerState: PlayerState): Long? =
        PlaybackSyncCadencePolicy.intervalMs(
            queueItemPresent = snapshot?.playback?.queueItemId != null,
            canonicalPlaying = snapshot?.playback?.isPlaying == true,
            scheduledCommandPresent = playerExecutor.hasPendingTransport,
            localBuffering = playerState.buffering,
            syncState = state,
            tuning = tuning,
        )

    suspend fun tick(
        snapshot: RoomSnapshot,
        coordinator: Boolean,
        connected: Boolean,
    ): TickResult {
        if (playerExecutor.hasPendingTransport) return TickResult.AwaitingTransport
        val sample = player.samplePlayback()
        val canonical = playbackSession.canonicalForTick(snapshot, coordinator)
        if (playbackSession.observeOutputRoute(sample.outputRoute)) {
            // Output-route latency/decoder history changed, not the network clock. Reacquire only
            // playback convergence; throwing away a healthy coordinator clock here creates
            // avoidable
            // transport unavailability after headphones/Bluetooth changes.
            resetPlaybackConvergence(
                canonical = canonical.takeIf { coordinator },
                preserveLearnedBaseline = false,
            )
            return TickResult.Reacquiring("audio_route_change")
        }

        val clockEstimate: ClockEstimate
        val sampleCoordinatorNs: Long
        if (coordinator) {
            sampleCoordinatorNs = sample.sampledAtLocalNs
            clockEstimate =
                ClockEstimate(
                    offsetNs = 0L,
                    rate = 1.0,
                    rttNs = 0L,
                    rttVariationNs = 0L,
                    uncertaintyNs = 0L,
                    sampledAtLocalNs = sample.sampledAtLocalNs,
                    lastGoodSampleLocalNs = sample.sampledAtLocalNs,
                    sampleAgeNs = 0L,
                    acceptedSampleCount = Int.MAX_VALUE,
                    rejectedSampleCount = 0,
                    state = ClockSyncState.LOCKED,
                )
        } else {
            clockEstimate = clockSync.estimate(sample.sampledAtLocalNs)
            sampleCoordinatorNs =
                if (clockEstimate.state == ClockSyncState.LOCKED) {
                    clockSync.toCoordinatorTimeWithUncertainty(sample.sampledAtLocalNs).timeNs
                } else {
                    // Before lock, local and coordinator monotonic clocks are unrelated. Hold the
                    // canonical reference timestamp rather than projecting through the wrong
                    // domain.
                    canonical.coordinatorTimestampNs
                }
        }

        val clockUsableForProjection = coordinator || clockEstimate.state == ClockSyncState.LOCKED
        val futureCommand =
            clockUsableForProjection &&
                canonical.coordinatorTimestampNs > sampleCoordinatorNs + FUTURE_COMMAND_TOLERANCE_NS
        val projectedPositionMs =
            if (clockUsableForProjection) {
                canonical.projectedPositionMs(sampleCoordinatorNs)
            } else {
                canonical.positionAtTimestampMs
            }
        val decision =
            if (futureCommand) {
                synchronization.holdForFutureCommand()
            } else {
                synchronization.evaluate(
                    PlaybackSyncInput(
                        canonicalQueueItemId = canonical.queueItemId,
                        expectedPositionMs = projectedPositionMs,
                        sample = sample,
                        connected = connected,
                        clockState = clockEstimate.state,
                        clockUncertaintyNs = clockEstimate.uncertaintyNs,
                        coordinatorUsesLocalClock = coordinator,
                        // Route-specific latency stays zero until Unison has a measured source.
                        outputLatencyOffsetMs = 0L,
                    )
                )
            }
        applyDecision(decision, sample.playbackSpeed)
        return TickResult.Evaluated(
            sample = sample,
            canonical = canonical,
            sampleCoordinatorNs = sampleCoordinatorNs,
            clockEstimate = clockEstimate,
            decision = decision,
            canonicalPositionMs =
                if (futureCommand || !clockUsableForProjection) null else projectedPositionMs,
        )
    }

    fun shouldReportPlaybackStatus(sampledAtLocalNs: Long): Boolean =
        playbackSession.shouldReportPlaybackStatus(sampledAtLocalNs)

    fun shouldBroadcastPlaybackReference(nowCoordinatorNs: Long): Boolean =
        playbackSession.shouldBroadcastPlaybackReference(
            nowCoordinatorNs = nowCoordinatorNs,
            intervalNs = tuning.referenceIntervalMs * 1_000_000L,
        )

    suspend fun resetPlaybackConvergence(
        canonical: CanonicalPlaybackState?,
        preserveLearnedBaseline: Boolean,
    ) {
        soloCoordinatorMode = false
        synchronization.reset(preserveLearnedBaseline)
        playbackSession.resetAfterDiscontinuity(canonical)
        normalizeSpeed()
    }

    /**
     * A coordinator with no other active listener has nobody to synchronize against. Entering this
     * mode clears feedback-loop history and normalizes the player to exactly 1x. Leaving it
     * performs the same clean reacquisition before the next real multi-listener sample is
     * evaluated.
     *
     * Returns true only when the mode changed, allowing RoomRuntime to keep diagnostics quiet.
     */
    suspend fun setSoloCoordinatorMode(
        enabled: Boolean,
        canonical: CanonicalPlaybackState?,
    ): Boolean {
        if (soloCoordinatorMode == enabled) return false
        soloCoordinatorMode = enabled
        synchronization.reset(preserveLearnedBaseline = false)
        playbackSession.resetAfterDiscontinuity(canonical)
        normalizeSpeed()
        return true
    }

    suspend fun updateProfile(profile: PlaybackSyncProfile): Boolean {
        if (!synchronization.updateProfile(profile)) return false
        normalizeSpeed()
        return true
    }

    suspend fun resetTracking(preserveLearnedBaseline: Boolean) {
        synchronization.reset(preserveLearnedBaseline)
        normalizeSpeed()
    }

    fun resetRuntime(preserveLearnedBaseline: Boolean = false) {
        soloCoordinatorMode = false
        synchronization.reset(preserveLearnedBaseline)
    }

    private suspend fun applyDecision(decision: PlaybackSyncDecision, actualSpeed: Float) {
        val applied =
            when (val action = decision.action) {
                is SyncAction.SetSpeed -> applySpeedTarget(action.speed, actualSpeed)
                is SyncAction.Seek -> {
                    val speedApplied = applySpeedTarget(decision.baselineSpeed, actualSpeed)
                    val seekApplied = playerExecutor.synchronize { seekTo(action.positionMs) }
                    speedApplied && seekApplied
                }
                is SyncAction.Hold -> applySpeedTarget(action.baselineSpeed, actualSpeed)
            }
        if (!applied) {
            // The player mutation was declined (a transport took ownership in the tiny window
            // after the pre-check). Discard the recorded seek cooldown / speed gate advancement.
            synchronization.reset(preserveLearnedBaseline = true)
        }
    }

    private suspend fun applySpeedTarget(targetSpeed: Float, actualSpeed: Float): Boolean {
        val selected =
            synchronization.selectSpeed(
                requestedSpeed = targetSpeed,
                actualSpeed = actualSpeed,
                nowNs = clock.nowNs(),
            ) ?: return true
        return playerExecutor.synchronize { setPlaybackSpeed(selected) }
    }

    private suspend fun normalizeSpeed() {
        val actualSpeed = player.state.value.playbackSpeed
        if (abs(actualSpeed - 1f) > PLAYBACK_SPEED_EPSILON) {
            playerExecutor.synchronize { setPlaybackSpeed(1f) }
        }
    }

    private companion object {
        const val FUTURE_COMMAND_TOLERANCE_NS = 25_000_000L
        const val PLAYBACK_SPEED_EPSILON = 0.0001f
    }
}
