package com.darius.unison.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.paging.PagingData
import com.darius.unison.model.LocalPlaybackInhibitionReason
import com.darius.unison.model.LocalPlaybackParticipation
import com.darius.unison.model.MemberTrackState
import com.darius.unison.model.QueueItemId
import com.darius.unison.model.RoomIssueCode
import com.darius.unison.model.RoomMediaReadiness
import com.darius.unison.model.RoomUiState
import com.darius.unison.model.TrackDescriptor
import com.darius.unison.model.TrackId
import com.darius.unison.model.TransportAction
import com.darius.unison.room.QueueSearchIndex
import com.darius.unison.room.QueueShufflePolicy
import com.darius.unison.storage.PlaylistSummary
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The complete music-first in-room experience. Healthy networking and transfer machinery stay out
 * of the primary surface; the player, queue and user intent dominate the room.
 */
@Composable
internal fun SharedRoomScreen(
    room: RoomUiState,
    playlists: List<PlaylistSummary>,
    libraryTotalCount: Int,
    temporaryTrackIds: Set<TrackId>,
    playbackPositionFlow: StateFlow<Long>,
    pickerTracksFlow: Flow<PagingData<TrackDescriptor>>,
    pickerQueryState: StateFlow<String>,
    diagnosticRevision: StateFlow<Long>,
    actions: SharedRoomActions,
    linkedTrackIds: Set<TrackId> = emptySet(),
) {
    val snapshot = room.snapshot
    if (snapshot == null) {
        EmptyState("No active room", "Create a room or join someone nearby.", Icons.Default.Groups)
        return
    }

    // The visible player always follows canonical room intent. Local Media3 state is health
    // telemetry only and must never redefine the room's song or play/pause icon.
    val displayedQueueItemId = snapshot.playback.queueItemId
    val nowPlaying = displayedQueueItemId?.let { id ->
        snapshot.queue.firstOrNull { it.queueItemId == id }
    }
    val hasSeekableDuration = (nowPlaying?.track?.durationMs ?: 0L) > 0L
    val transportStatus = room.transportStatus
    val localOutputInhibited =
        room.localPlaybackParticipation == LocalPlaybackParticipation.OUTPUT_INHIBITED
    val currentReadiness =
        nowPlaying?.queueItemId?.let { room.mediaReadiness[it] }
            ?: RoomMediaReadiness.NEEDS_PREPARATION
    val currentTransfer = nowPlaying?.track?.trackId?.let(room.transfers::get)
    val blockedQueueItemId =
        room.issue?.takeIf { it.code == RoomIssueCode.TRANSFER_BLOCKED }?.queueItemId
    val pendingSuccessorItem =
        room.pendingSuccessorQueueItemId?.let { queueItemId ->
            snapshot.queue.firstOrNull { it.queueItemId == queueItemId }
        }
    val pendingSuccessorTransfer = pendingSuccessorItem?.track?.trackId?.let(room.transfers::get)
    val transportControls =
        remember(
            nowPlaying?.queueItemId,
            hasSeekableDuration,
            snapshot.playback.isPlaying,
            room.localPlaybackParticipation,
            room.localPlaybackInhibitionReason,
            room.localAutomaticRejoinAllowed,
            currentReadiness,
            currentTransfer,
            room.pendingSuccessorQueueItemId,
            pendingSuccessorTransfer,
            room.issue,
            transportStatus,
        ) {
            RoomPlaybackUiPolicy.controls(
                hasCurrentItem = nowPlaying != null,
                hasSeekableDuration = hasSeekableDuration,
                canonicalIsPlaying = snapshot.playback.isPlaying,
                localParticipation = room.localPlaybackParticipation,
                localInhibitionReason = room.localPlaybackInhibitionReason,
                localAutomaticRejoinAllowed = room.localAutomaticRejoinAllowed,
                currentQueueItemId = nowPlaying?.queueItemId,
                currentReadiness = currentReadiness,
                currentTransfer = currentTransfer,
                pendingSuccessorQueueItemId = room.pendingSuccessorQueueItemId,
                pendingSuccessorTransfer = pendingSuccessorTransfer,
                issue = room.issue,
                status = transportStatus,
            )
        }
    val displayedPlaying = transportControls.displayedPlaying
    var optimisticAction by remember(snapshot.roomId) { mutableStateOf<TransportAction?>(null) }
    var optimisticQueueItemId by remember(snapshot.roomId) { mutableStateOf<QueueItemId?>(null) }
    val canonicalActiveStatus = transportStatus?.takeIf { it.active }
    val feedbackAction = canonicalActiveStatus?.action ?: optimisticAction
    val feedbackQueueItemId = canonicalActiveStatus?.queueItemId ?: optimisticQueueItemId

    LaunchedEffect(transportStatus?.commandId, transportStatus?.phase) {
        if (transportStatus?.active == true || transportStatus?.phase?.isTerminal == true) {
            optimisticAction = null
            optimisticQueueItemId = null
        }
    }
    LaunchedEffect(optimisticAction) {
        val pending = optimisticAction ?: return@LaunchedEffect
        delay(1_500)
        if (optimisticAction == pending) {
            optimisticAction = null
            optimisticQueueItemId = null
        }
    }

    fun submitTransport(
        action: TransportAction,
        enabled: Boolean,
        queueItemId: QueueItemId? = null,
        command: () -> Unit,
    ) {
        if (!enabled) return
        optimisticAction = action
        optimisticQueueItemId = queueItemId
        command()
    }

    val requestPrimaryControl: () -> Unit = {
        when (transportControls.primaryControl) {
            RoomPlaybackUiPolicy.PrimaryControl.PLAY,
            RoomPlaybackUiPolicy.PrimaryControl.REJOIN ->
                submitTransport(TransportAction.PLAY, transportControls.primaryActionEnabled) {
                    actions.playback.play()
                }
            RoomPlaybackUiPolicy.PrimaryControl.PAUSE ->
                submitTransport(TransportAction.PAUSE, transportControls.primaryActionEnabled) {
                    actions.playback.pause()
                }
            RoomPlaybackUiPolicy.PrimaryControl.PREPARE ->
                nowPlaying?.let { item ->
                    if (transportControls.primaryActionEnabled) {
                        if (item.queueItemId == blockedQueueItemId) {
                            actions.session.retryIssue()
                        } else {
                            actions.playback.prepareQueueItem(item.queueItemId)
                        }
                    }
                }
            RoomPlaybackUiPolicy.PrimaryControl.NONE,
            RoomPlaybackUiPolicy.PrimaryControl.PREPARING,
            RoomPlaybackUiPolicy.PrimaryControl.WAITING_FOR_NEXT,
            RoomPlaybackUiPolicy.PrimaryControl.RECOVERING -> Unit
        }
    }
    val requestPrevious = {
        submitTransport(
            action = TransportAction.PREVIOUS,
            enabled = transportControls.canNavigate,
            command = actions.playback.previous,
        )
    }
    val requestNext = {
        submitTransport(
            action = TransportAction.NEXT,
            enabled = transportControls.canNavigate,
            command = actions.playback.next,
        )
    }
    val requestQueueItem: (QueueItemId) -> Unit = { itemId ->
        if (itemId == blockedQueueItemId) {
            actions.session.retryIssue()
        } else if (room.mediaReadiness[itemId] == RoomMediaReadiness.READY) {
            submitTransport(
                action = TransportAction.PLAY_ITEM,
                enabled = transportControls.canSelectItem,
                queueItemId = itemId,
            ) {
                actions.playback.playQueueItem(itemId)
            }
        } else if (transportControls.canSelectItem) {
            actions.playback.prepareQueueItem(itemId)
        }
    }

    val transitionPresentation =
        remember(
            snapshot,
            room.lifecycle,
            transportStatus,
            room.transfers,
            room.pendingSuccessorQueueItemId,
            room.issue,
            room.localPlaybackParticipation,
            room.localPlaybackInhibitionReason,
            room.localAutomaticRejoinAllowed,
        ) {
            RoomPlaybackUiPolicy.transition(
                snapshot = snapshot,
                lifecycle = room.lifecycle,
                status = transportStatus,
                transfers = room.transfers,
                pendingSuccessorQueueItemId = room.pendingSuccessorQueueItemId,
                issue = room.issue,
                localParticipation = room.localPlaybackParticipation,
                localInhibitionReason = room.localPlaybackInhibitionReason,
                localAutomaticRejoinAllowed = room.localAutomaticRejoinAllowed,
            )
        }
    val currentIndex =
        remember(snapshot.queueRevision, displayedQueueItemId) {
            snapshot.queue.indexOfFirst { it.queueItemId == displayedQueueItemId }
        }
    val immediateNext =
        remember(snapshot.queueRevision, currentIndex) {
            snapshot.queue.getOrNull(currentIndex + 1)
        }

    val listState = rememberLazyListState()
    val compactPlayerVisible by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex > 0 &&
                listState.layoutInfo.visibleItemsInfo.none { it.key == "room-player" }
        }
    }
    val localRoomCode = room.localRoomPin
    var showListeners by remember { mutableStateOf(false) }
    var showLogs by remember { mutableStateOf(false) }
    var showAddMusic by remember { mutableStateOf(false) }
    var saveQueueOpen by remember { mutableStateOf(false) }
    var confirmClearQueue by remember { mutableStateOf(false) }
    var confirmLeave by remember { mutableStateOf(false) }
    var queueQuery by rememberSaveable(snapshot.roomId) { mutableStateOf("") }
    var queueSearchOpen by rememberSaveable(snapshot.roomId) { mutableStateOf(false) }
    val showQueueSearch =
        RoomQueueUiPolicy.showQueueSearchField(
            queueSize = snapshot.queue.size,
            query = queueQuery,
            searchExpanded = queueSearchOpen,
        )
    val queueSearchIndex = remember(snapshot.queue) { QueueSearchIndex(snapshot.queue) }
    val filteredQueue =
        remember(queueSearchIndex, queueQuery) {
            if (queueQuery.isBlank()) emptyList() else queueSearchIndex.search(queueQuery)
        }

    fun openAddMusic() {
        actions.queue.pickerQueryChange("")
        showAddMusic = true
    }

    var reorderMode by rememberSaveable(snapshot.roomId) { mutableStateOf(false) }
    val queueIndexByLazyKey =
        remember(snapshot.queue) {
            snapshot.queue
                .mapIndexed { index, item -> "queue:${item.queueItemId.value}" to index }
                .toMap()
        }
    val drag =
        rememberDragReorderState(listState, snapshot.queue.size) { item ->
            queueIndexByLazyKey[item.key]
        }

    LaunchedEffect(snapshot.queueRevision) { if (drag.draggedIndex != null) drag.reset() }
    LaunchedEffect(snapshot.queue.isEmpty()) {
        if (snapshot.queue.isEmpty()) {
            queueQuery = ""
            queueSearchOpen = false
            reorderMode = false
        }
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "room-header") {
                RoomHeader(
                    roomName = snapshot.roomName,
                    roomCode = localRoomCode,
                    connectedListeners = snapshot.members.size,
                    lifecycle = room.lifecycle,
                    onShowListeners = { showListeners = true },
                    onShowLogs = { showLogs = true },
                    onShowAbout = actions.session.showAbout,
                    onLeave = { confirmLeave = true },
                )
            }

            item(key = "room-player") {
                Column(
                    Modifier.fillMaxWidth()
                        .padding(start = 6.dp, top = 24.dp, end = 6.dp, bottom = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (nowPlaying != null) {
                        Text(
                            RoomPlaybackUiPolicy.nowPlayingLabel(transportControls),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Text(
                        nowPlaying?.track?.displayTitle ?: "Nothing playing",
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                    val byline =
                        when {
                            nowPlaying != null -> nowPlaying.track.artist.orEmpty()
                            snapshot.queue.isEmpty() -> "Add music to start listening together"
                            else -> "Choose a song from the queue"
                        }
                    if (byline.isNotBlank()) {
                        Text(
                            byline,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }
                    // The pressed button already shows a short transition; a pill for it would push
                    // the controls away under the finger. A failure with its own card needs no
                    // pill.
                    transitionPresentation
                        ?.takeUnless {
                            it.kind == RoomPlaybackUiPolicy.TransitionKind.TRANSITIONING ||
                                it.kind == RoomPlaybackUiPolicy.TransitionKind.FAILED &&
                                    room.issue != null
                        }
                        ?.let { PlaybackTransitionStatus(it) }
                    immediateNext?.let { next ->
                        if (transitionPresentation?.queueItemId != next.queueItemId) {
                            UpNextStatus(
                                track = next.track,
                                transfer = room.transfers[next.track.trackId],
                                readiness =
                                    room.mediaReadiness[next.queueItemId]
                                        ?: RoomMediaReadiness.NEEDS_PREPARATION,
                                blocked = next.queueItemId == blockedQueueItemId,
                            )
                        }
                    }
                    if (localOutputInhibited && snapshot.playback.isPlaying) {
                        val interruption =
                            when (room.localPlaybackInhibitionReason) {
                                LocalPlaybackInhibitionReason.BECOMING_NOISY ->
                                    "Your audio output disconnected"
                                LocalPlaybackInhibitionReason.AUDIO_FOCUS ->
                                    "Your audio was interrupted"
                                LocalPlaybackInhibitionReason.UNSUITABLE_OUTPUT ->
                                    "Your audio output is unavailable"
                                LocalPlaybackInhibitionReason.SYSTEM_POLICY ->
                                    "Your phone paused audio"
                                null -> "Audio is paused on this phone"
                            }
                        val roomState =
                            if (
                                transportControls.primaryControl ==
                                    RoomPlaybackUiPolicy.PrimaryControl.REJOIN
                            )
                                "The room is still playing. Tap below to rejoin."
                            else "The room is still playing."
                        StatusPill("$interruption. $roomState")
                    }
                    if (nowPlaying != null) {
                        MediaControls {
                            RoomSeekSlider(
                                playbackPositionFlow = playbackPositionFlow,
                                trackDurationMs = nowPlaying.track.durationMs,
                                enabled = transportControls.canSeek,
                                transportStatus = transportStatus,
                                onSeek = actions.playback.seek,
                            )
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceEvenly,
                            ) {
                                TransportControlButton(
                                    active = feedbackAction == TransportAction.PREVIOUS,
                                    enabled = transportControls.canNavigate,
                                    onClick = requestPrevious,
                                    contentDescription = "Previous",
                                ) {
                                    Icon(Icons.Default.SkipPrevious, null, Modifier.size(32.dp))
                                }
                                TransportPrimaryButton(
                                    control = transportControls.primaryControl,
                                    pending =
                                        feedbackAction == TransportAction.PLAY ||
                                            feedbackAction == TransportAction.PAUSE,
                                    enabled = transportControls.primaryActionEnabled,
                                    onClick = requestPrimaryControl,
                                )
                                TransportControlButton(
                                    active = feedbackAction == TransportAction.NEXT,
                                    enabled = transportControls.canNavigate,
                                    onClick = requestNext,
                                    contentDescription = "Next",
                                ) {
                                    Icon(Icons.Default.SkipNext, null, Modifier.size(32.dp))
                                }
                            }
                        }
                    } else if (snapshot.queue.isNotEmpty()) {
                        val firstItem = snapshot.queue.first()
                        val firstReadiness =
                            room.mediaReadiness[firstItem.queueItemId]
                                ?: RoomMediaReadiness.NEEDS_PREPARATION
                        val firstPreparationFailed =
                            room.transfers[firstItem.track.trackId]?.state ==
                                MemberTrackState.FAILED ||
                                firstItem.queueItemId == blockedQueueItemId
                        FilledTonalButton(
                            onClick = { requestQueueItem(firstItem.queueItemId) },
                            enabled =
                                firstReadiness != RoomMediaReadiness.PREPARING ||
                                    firstPreparationFailed,
                        ) {
                            Text(
                                when {
                                    firstReadiness == RoomMediaReadiness.READY -> "Play first song"
                                    firstPreparationFailed -> "Retry preparing first song"
                                    firstReadiness == RoomMediaReadiness.PREPARING ->
                                        "Preparing first song…"
                                    else -> "Prepare first song"
                                }
                            )
                        }
                    } else {
                        FilledTonalButton(onClick = ::openAddMusic) {
                            Icon(Icons.Default.Add, null)
                            Text("Add music", modifier = Modifier.padding(start = 6.dp))
                        }
                    }
                }
            }

            room.issue?.let { issue ->
                item(key = "room-issue") {
                    PersistentRoomIssueCard(
                        issue = issue,
                        transportStatus = room.transportStatus,
                        onDismiss = { actions.session.dismissIssue(issue.message) },
                        onRetryTransport = actions.session.retryIssue,
                        onChooseFiles = actions.queue.chooseFiles,
                        onLeaveRoom = { confirmLeave = true },
                    )
                }
            }

            item(key = "queue-title") {
                SectionHeader(
                    title = "Queue",
                    subtitle =
                        if (snapshot.queue.isEmpty()) {
                            null
                        } else if (queueQuery.isBlank()) {
                            RoomQueueUiPolicy.queueSummary(
                                queueSize = snapshot.queue.size,
                                readiness =
                                    snapshot.queue.map { item ->
                                        room.mediaReadiness[item.queueItemId]
                                            ?: RoomMediaReadiness.NEEDS_PREPARATION
                                    },
                                blockedCount =
                                    if (
                                        blockedQueueItemId != null &&
                                            snapshot.queue.any {
                                                it.queueItemId == blockedQueueItemId
                                            }
                                    ) {
                                        1
                                    } else {
                                        0
                                    },
                            )
                        } else {
                            "${filteredQueue.size} matching"
                        },
                    modifier = Modifier.padding(top = 6.dp),
                    action =
                        if (snapshot.queue.isEmpty()) {
                            null
                        } else {
                            {
                                Row {
                                    if (reorderMode) {
                                        TextButton(
                                            onClick = {
                                                drag.reset()
                                                reorderMode = false
                                            }
                                        ) {
                                            Text("Done")
                                        }
                                    } else {
                                        if (
                                            RoomQueueUiPolicy.queueSearchCollapses(
                                                snapshot.queue.size
                                            )
                                        ) {
                                            IconButton(
                                                onClick = {
                                                    queueSearchOpen = !showQueueSearch
                                                    queueQuery = ""
                                                }
                                            ) {
                                                Icon(Icons.Default.Search, "Search queue")
                                            }
                                        }
                                        IconButton(onClick = ::openAddMusic) {
                                            Icon(Icons.Default.Add, "Add music")
                                        }
                                        QueueOptionsMenu(
                                            repeatMode = snapshot.repeatMode,
                                            shuffleAvailable =
                                                QueueShufflePolicy.canShuffle(
                                                    snapshot.queue,
                                                    displayedQueueItemId,
                                                ),
                                            canClearPlayed =
                                                snapshot.queue.indexOfFirst {
                                                    it.queueItemId == snapshot.playback.queueItemId
                                                } > 0,
                                            onReorder = {
                                                queueQuery = ""
                                                drag.reset()
                                                reorderMode = true
                                            },
                                            onShuffle = actions.queue.shuffle,
                                            onRepeat = {
                                                actions.queue.repeat(snapshot.repeatMode.next())
                                            },
                                            onSaveQueue = { saveQueueOpen = true },
                                            onClearPlayed = actions.queue.clearPlayed,
                                            onClearQueue = { confirmClearQueue = true },
                                        )
                                    }
                                }
                            }
                        },
                )
            }

            if (showQueueSearch && !reorderMode) {
                item(key = "queue-search") {
                    UnisonSearchField(
                        value = queueQuery,
                        onValueChange = { queueQuery = it.take(80) },
                        placeholder = "Search queue",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            when {
                snapshot.queue.isEmpty() ->
                    item(key = "queue-empty") {
                        Text(
                            "Songs you add will appear here.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                        )
                    }
                queueQuery.isNotBlank() && filteredQueue.isEmpty() ->
                    item(key = "queue-no-results") {
                        Text(
                            "No queue matches",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                queueQuery.isBlank() ->
                    itemsIndexed(
                        items = snapshot.queue,
                        key = { _, item -> "queue:${item.queueItemId.value}" },
                        contentType = { _, _ -> "queue-row" },
                    ) { index, item ->
                        QueueRow(
                            index = index,
                            lastIndex = snapshot.queue.lastIndex,
                            track = item.track,
                            current = item.queueItemId == displayedQueueItemId,
                            playing = item.queueItemId == displayedQueueItemId && displayedPlaying,
                            temporary = item.track.trackId in temporaryTrackIds,
                            pending = item.queueItemId == feedbackQueueItemId,
                            transfer = room.transfers[item.track.trackId],
                            readiness =
                                room.mediaReadiness[item.queueItemId]
                                    ?: RoomMediaReadiness.NEEDS_PREPARATION,
                            blocked = item.queueItemId == blockedQueueItemId,
                            drag = drag.takeIf { reorderMode },
                            onMove = { actions.queue.moveQueueItem(item.queueItemId, it) },
                            playEnabled =
                                transportControls.canSelectItem &&
                                    (room.mediaReadiness[item.queueItemId] !=
                                        RoomMediaReadiness.PREPARING ||
                                        room.transfers[item.track.trackId]?.state ==
                                            MemberTrackState.FAILED ||
                                        item.queueItemId == blockedQueueItemId),
                            onPlay = { requestQueueItem(item.queueItemId) },
                            onMoveNext = { actions.queue.moveQueueItemNext(item.queueItemId) },
                            onRemove = { actions.queue.removeQueueItem(item.queueItemId) },
                            onKeep = { actions.queue.keepTrack(item.track.trackId) },
                        )
                    }
                else ->
                    items(
                        items = filteredQueue,
                        key = { match -> "queue:${match.item.queueItemId.value}" },
                        contentType = { "queue-row" },
                    ) { match ->
                        val item = match.item
                        val index = match.originalIndex
                        QueueRow(
                            index = index,
                            lastIndex = snapshot.queue.lastIndex,
                            track = item.track,
                            current = item.queueItemId == displayedQueueItemId,
                            playing = item.queueItemId == displayedQueueItemId && displayedPlaying,
                            temporary = item.track.trackId in temporaryTrackIds,
                            pending = item.queueItemId == feedbackQueueItemId,
                            transfer = room.transfers[item.track.trackId],
                            readiness =
                                room.mediaReadiness[item.queueItemId]
                                    ?: RoomMediaReadiness.NEEDS_PREPARATION,
                            blocked = item.queueItemId == blockedQueueItemId,
                            drag = null,
                            onMove = { actions.queue.moveQueueItem(item.queueItemId, it) },
                            playEnabled =
                                transportControls.canSelectItem &&
                                    (room.mediaReadiness[item.queueItemId] !=
                                        RoomMediaReadiness.PREPARING ||
                                        room.transfers[item.track.trackId]?.state ==
                                            MemberTrackState.FAILED ||
                                        item.queueItemId == blockedQueueItemId),
                            onPlay = { requestQueueItem(item.queueItemId) },
                            onMoveNext = { actions.queue.moveQueueItemNext(item.queueItemId) },
                            onRemove = { actions.queue.removeQueueItem(item.queueItemId) },
                            onKeep = { actions.queue.keepTrack(item.track.trackId) },
                        )
                    }
            }
        }

        if (compactPlayerVisible && nowPlaying != null) {
            SharedCompactPlayer(
                track = nowPlaying.track,
                isPlaying = displayedPlaying,
                primaryControl = transportControls.primaryControl,
                pendingAction = feedbackAction,
                statusText =
                    transitionPresentation?.let { transition ->
                        transition.progressFraction?.let {
                            "${transition.message} · ${(it * 100).toInt()}%"
                        } ?: transition.message
                    },
                onPrevious = requestPrevious,
                onPrimary = requestPrimaryControl,
                onNext = requestNext,
                navigationEnabled = transportControls.canNavigate,
                primaryEnabled = transportControls.primaryActionEnabled,
                modifier =
                    Modifier.align(Alignment.TopCenter)
                        .zIndex(2f)
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }

    if (showAddMusic) {
        RoomAddMusicSheet(
            pickerTracksFlow = pickerTracksFlow,
            pickerQueryState = pickerQueryState,
            playlists = playlists,
            libraryTotalCount = libraryTotalCount,
            linkedTrackIds = linkedTrackIds,
            onPickerQueryChange = actions.queue.pickerQueryChange,
            onChooseFiles = {
                showAddMusic = false
                actions.queue.chooseFiles()
            },
            onImportM3u = {
                showAddMusic = false
                actions.queue.importM3u()
            },
            onImportFolder = {
                showAddMusic = false
                actions.queue.importFolder()
            },
            onSelectAllTracks = actions.queue.selectAllTracks,
            onAddSelection = { includeAllMusic, playlistIds, trackIds, insertAfterCurrent ->
                showAddMusic = false
                actions.queue.addLibrarySelectionToRoom(
                    includeAllMusic,
                    playlistIds,
                    trackIds,
                    insertAfterCurrent,
                )
            },
            onDismiss = { showAddMusic = false },
        )
    }

    if (showListeners) {
        RoomListenersSheet(
            members = snapshot.members,
            memberRuntime = room.memberRuntime,
            localPeerId = room.localIdentity?.peerId,
            isCoordinator = room.isCoordinator,
            lifecycle = room.lifecycle,
            hotspot = room.hotspot,
            onDismiss = { showListeners = false },
        )
    }

    if (showLogs) {
        RoomLogsDialog(
            revision = diagnosticRevision,
            loadEvents = actions.diagnostics.loadLogs,
            onClear = actions.diagnostics.clearLogs,
            onDismiss = { showLogs = false },
        )
    }

    if (saveQueueOpen) {
        SaveQueueDialog(
            initialName = "${snapshot.roomName} queue",
            onSave = { name ->
                saveQueueOpen = false
                actions.queue.saveQueue(name, snapshot.queue.map { it.track.trackId })
            },
            onDismiss = { saveQueueOpen = false },
        )
    }

    if (confirmClearQueue) {
        RoomConfirmationDialog(
            title = "Clear queue?",
            text = "Playback stops for everyone and all queued songs are removed.",
            confirmLabel = "Clear",
            dismissLabel = "Cancel",
            onConfirm = {
                confirmClearQueue = false
                actions.queue.clearQueue()
            },
            onDismiss = { confirmClearQueue = false },
        )
    }

    if (confirmLeave) {
        RoomConfirmationDialog(
            title = "Leave room?",
            text = "Playback and transfers on this phone will stop.",
            confirmLabel = "Leave",
            dismissLabel = "Stay",
            onConfirm = {
                confirmLeave = false
                actions.session.leave()
            },
            onDismiss = { confirmLeave = false },
        )
    }
}
