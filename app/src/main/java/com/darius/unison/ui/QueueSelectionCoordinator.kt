package com.darius.unison.ui

import com.darius.unison.model.TrackId
import kotlin.random.Random
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shows the All / First N / Random N chooser only when a queue addition is oversized or comes from
 * a folder scan. Small selections go straight to the room through the same dedupe path.
 */
internal class QueueSelectionCoordinator(
    private val roomActions: RoomSessionActions,
    private val message: MutableStateFlow<String?>,
) {
    private data class Pending(
        val id: Long,
        val title: String,
        val trackIds: List<TrackId>,
        val availableSlots: Int,
        val insertAfterCurrent: Boolean,
    )

    private var nextId = 1L
    private var pending: Pending? = null
    private val _pendingSelection = MutableStateFlow<PendingQueueSelection?>(null)
    val pendingSelection = _pendingSelection.asStateFlow()

    fun request(
        title: String,
        trackIds: List<TrackId>,
        insertAfterCurrent: Boolean = false,
        alwaysOfferChoice: Boolean = false,
    ) {
        val unique = trackIds.distinct()
        if (unique.isEmpty()) {
            message.value = "No songs are available to add"
            return
        }
        val availableSlots = roomActions.availableQueueSlots() ?: return
        val queued = roomActions.queuedTrackIds()
        val candidates = unique.filterNot { it in queued }
        if (candidates.isEmpty()) {
            message.value = "Those songs are already in the queue"
            return
        }
        if (!alwaysOfferChoice && candidates.size <= availableSlots) {
            // Let the queue writer report any skipped duplicate ids from the original request.
            roomActions.addTracksToRoom(unique, insertAfterCurrent)
            return
        }
        val next =
            Pending(
                id = nextId++,
                title = title,
                trackIds = candidates,
                availableSlots = availableSlots,
                insertAfterCurrent = insertAfterCurrent,
            )
        pending = next
        _pendingSelection.value =
            PendingQueueSelection(
                id = next.id,
                title = next.title,
                totalCount = candidates.size,
                availableSlots = availableSlots,
            )
    }

    fun confirm(mode: QueueSelectionMode, count: Int?) {
        val current = pending ?: return
        val spec = QueueSelectionSpec(mode = mode, count = count, seed = Random.Default.nextLong())
        val selected = QueueSelectionPolicy.select(current.trackIds, current.availableSlots, spec)
        pending = null
        _pendingSelection.value = null
        if (selected.isEmpty()) {
            message.value = "No songs were selected"
            return
        }
        roomActions.addTracksToRoom(selected, current.insertAfterCurrent)
    }

    fun dismiss() {
        pending = null
        _pendingSelection.value = null
    }
}
