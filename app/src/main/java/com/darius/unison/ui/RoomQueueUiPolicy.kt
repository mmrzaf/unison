package com.darius.unison.ui

import com.darius.unison.model.MemberTrackState
import com.darius.unison.model.RoomLifecycleState
import com.darius.unison.model.RoomMediaReadiness
import com.darius.unison.model.TransferProgress

/** Pure queue/readiness presentation rules shared by room Compose surfaces and tests. */
internal object RoomQueueUiPolicy {
    data class MediaPresentation(
        val detail: String,
        val tapAction: TapAction,
    )

    enum class TapAction {
        PLAY,
        PREPARE,
        NONE,
    }

    fun mediaPresentation(
        readiness: RoomMediaReadiness,
        transfer: TransferProgress?,
        current: Boolean,
        playing: Boolean,
        blocked: Boolean = false,
    ): MediaPresentation {
        if (playing) return MediaPresentation("Playing", TapAction.PLAY)
        if (blocked) return MediaPresentation("Transfer blocked", TapAction.PREPARE)
        if (current && readiness == RoomMediaReadiness.READY) {
            return MediaPresentation("", TapAction.PLAY)
        }
        when (transfer?.state) {
            MemberTrackState.FAILED ->
                return MediaPresentation("Preparation failed", TapAction.PREPARE)
            MemberTrackState.RECEIVING ->
                return MediaPresentation(
                    "Preparing · ${(transfer.fraction * 100).toInt()}%",
                    TapAction.NONE,
                )
            MemberTrackState.VERIFYING,
            MemberTrackState.PREPARING_PLAYER ->
                return MediaPresentation("Almost ready", TapAction.NONE)
            else -> Unit
        }
        return when (readiness) {
            RoomMediaReadiness.READY -> MediaPresentation("", TapAction.PLAY)
            RoomMediaReadiness.PREPARING -> MediaPresentation("Preparing…", TapAction.NONE)
            RoomMediaReadiness.NEEDS_PREPARATION ->
                MediaPresentation("Needs preparation", TapAction.PREPARE)
        }
    }

    fun queueSummary(
        queueSize: Int,
        readiness: Collection<RoomMediaReadiness>,
        blockedCount: Int = 0,
    ): String {
        if (queueSize <= 0) return "0 songs"
        val blocked = blockedCount.coerceIn(0, queueSize)
        val preparing =
            (readiness.count { it == RoomMediaReadiness.PREPARING } - blocked)
                .coerceAtLeast(0)
                .coerceAtMost((queueSize - blocked).coerceAtLeast(0))
        val songCount = "$queueSize ${if (queueSize == 1) "song" else "songs"}"
        return buildList {
                add(songCount)
                if (preparing > 0) add("$preparing preparing")
                if (blocked > 0) add("$blocked blocked")
            }
            .joinToString(" · ")
    }

    /** A long queue always shows its search field; a short one hides it behind an icon. */
    fun queueSearchCollapses(queueSize: Int): Boolean = queueSize < 8

    fun showQueueSearchField(
        queueSize: Int,
        query: String,
        searchExpanded: Boolean,
    ): Boolean =
        queueSize > 0 && (query.isNotBlank() || searchExpanded || !queueSearchCollapses(queueSize))

    fun roomPresenceLabel(lifecycle: RoomLifecycleState, memberCount: Int): String =
        when (lifecycle) {
            RoomLifecycleState.RECONNECTING -> "Reconnecting…"
            RoomLifecycleState.ENDING -> "Leaving room…"
            RoomLifecycleState.FAILED -> "Room unavailable"
            else -> if (memberCount == 1) "1 in room" else "$memberCount in room"
        }
}
