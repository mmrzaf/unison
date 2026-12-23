package com.darius.unison.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import com.darius.unison.library.LibrarySort
import com.darius.unison.model.TrackDescriptor
import com.darius.unison.model.TrackId
import com.darius.unison.storage.PlaylistSummary

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AllMusicScreen(
    tracks: LazyPagingItems<TrackDescriptor>,
    query: String,
    sort: LibrarySort,
    totalCount: Int,
    visibleCount: Int,
    temporaryTrackIds: Set<TrackId>,
    linkedTrackIds: Set<TrackId>,
    unavailableLinkedTrackIds: Set<TrackId>,
    playlists: List<PlaylistSummary>,
    onQueryChange: (String) -> Unit,
    onSortChange: (LibrarySort) -> Unit,
    onChooseFiles: () -> Unit,
    onAddTracksToPlaylists: (Set<String>, List<TrackId>, String?) -> Unit,
    onKeepTracks: (Set<TrackId>) -> Unit,
    onRemoveTemporaryTracks: (Set<TrackId>) -> Unit,
    onRepickTrack: (TrackId) -> Unit,
    onCopyLinkedTrack: (TrackId) -> Unit,
    onRemoveTrack: (TrackId) -> Unit,
    onSelectAll: (String, (Set<TrackId>) -> Unit) -> Unit,
    onBack: () -> Unit,
) {
    var selected by remember { mutableStateOf(setOf<TrackId>()) }
    var sortOpen by remember { mutableStateOf(false) }
    var playlistTargets by remember { mutableStateOf(emptyList<TrackId>()) }
    var rowMenuTrackId by remember { mutableStateOf<TrackId?>(null) }
    var removeConfirmTrack by remember { mutableStateOf<TrackDescriptor?>(null) }
    val stableTracks = tracks.rememberStableRows()
    val refreshState = tracks.loadState.refresh

    BackHandler {
        if (selected.isNotEmpty()) {
            selected = emptySet()
        } else {
            onQueryChange("")
            onBack()
        }
    }

    Column(Modifier.fillMaxSize()) {
        ScreenTopBar(
            title = "All Music",
            subtitle = "$totalCount ${if (totalCount == 1) "song" else "songs"}",
            onBack = {
                onQueryChange("")
                onBack()
            },
        ) {
            IconButton(onClick = onChooseFiles) { Icon(Icons.Default.Add, "Add audio files") }
        }

        if (selected.isNotEmpty()) {
            SelectionToolbar(
                selectedCount = selected.size,
                allSelected = selected.size == visibleCount,
                hasTemporary = selected.any { it in temporaryTrackIds },
                onClose = { selected = emptySet() },
                onSelectAll = {
                    if (selected.size == visibleCount) selected = emptySet()
                    else onSelectAll(query) { selected = it }
                },
                onAddToPlaylist = { playlistTargets = selected.toList() },
                onKeep = {
                    onKeepTracks(selected)
                    selected = emptySet()
                },
                onRemoveTemporary = {
                    val removable = selected.filterTo(mutableSetOf()) { it in temporaryTrackIds }
                    onRemoveTemporaryTracks(removable)
                    selected = emptySet()
                },
            )
        } else {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                UnisonSearchField(
                    value = query,
                    onValueChange = onQueryChange,
                    placeholder = "Search music",
                    modifier = Modifier.weight(1f),
                )
                Box {
                    IconButton(onClick = { sortOpen = true }) {
                        Icon(Icons.AutoMirrored.Filled.Sort, "Sort music")
                    }
                    DropdownMenu(expanded = sortOpen, onDismissRequest = { sortOpen = false }) {
                        LibrarySort.entries.forEach { item ->
                            DropdownMenuItem(
                                text = { Text(item.label()) },
                                trailingIcon = {
                                    if (item == sort) Icon(Icons.Default.Check, null)
                                },
                                onClick = {
                                    sortOpen = false
                                    onSortChange(item)
                                },
                            )
                        }
                    }
                }
            }
        }

        if (refreshState is LoadState.Loading && stableTracks.isNotEmpty()) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }

        when {
            stableTracks.isEmpty() && refreshState is LoadState.Loading ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            stableTracks.isEmpty() && refreshState is LoadState.Error ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    TextButton(onClick = tracks::retry) { Text("Try loading again") }
                }
            stableTracks.isEmpty() ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    EmptyState(
                        title = if (query.isBlank()) "No music yet" else "No songs found",
                        text =
                            if (query.isBlank()) "Add audio files to build your Unison library."
                            else "Try a different title, artist, or album.",
                        icon =
                            if (query.isBlank()) Icons.Default.MusicNote
                            else Icons.Default.SearchOff,
                        actionLabel = "Add audio files".takeIf { query.isBlank() },
                        onAction = onChooseFiles,
                    )
                }
            else ->
                LazyColumn(Modifier.fillMaxSize()) {
                    items(stableTracks, key = { it.trackId.value }) { track ->
                        val isSelected = track.trackId in selected
                        val isLinked = track.trackId in linkedTrackIds
                        val linkedUnavailable = track.trackId in unavailableLinkedTrackIds
                        ListItem(
                            modifier =
                                Modifier.combinedClickable(
                                        onClick = {
                                            if (selected.isNotEmpty()) {
                                                selected =
                                                    if (isSelected) selected - track.trackId
                                                    else selected + track.trackId
                                            } else {
                                                rowMenuTrackId = track.trackId
                                            }
                                        },
                                        onLongClick = {
                                            selected =
                                                if (isSelected) selected - track.trackId
                                                else selected + track.trackId
                                        },
                                    )
                                    .semantics {
                                        if (selected.isNotEmpty()) {
                                            role = Role.Checkbox
                                            toggleableState = ToggleableState(isSelected)
                                        }
                                    },
                            headlineContent = {
                                Text(
                                    track.displayTitle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            supportingContent = {
                                Text(
                                    if (linkedUnavailable) {
                                        // Alone, or the row cuts off the only part that matters.
                                        "File moved or changed"
                                    } else {
                                        listOfNotNull(
                                                track.artist?.takeIf(String::isNotBlank),
                                                formatTrackDuration(track.durationMs),
                                                "Linked".takeIf { isLinked },
                                            )
                                            .joinToString(" · ")
                                    },
                                    maxLines = if (linkedUnavailable) 2 else 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color =
                                        if (linkedUnavailable) MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            leadingContent = {
                                if (selected.isNotEmpty()) {
                                    Checkbox(checked = isSelected, onCheckedChange = null)
                                } else {
                                    TonalIcon(Icons.Default.MusicNote, null)
                                }
                            },
                            trailingContent = {
                                if (selected.isEmpty()) {
                                    Box {
                                        IconButton(onClick = { rowMenuTrackId = track.trackId }) {
                                            Icon(Icons.Default.MoreVert, "Song actions")
                                        }
                                        TrackMenu(
                                            expanded = rowMenuTrackId == track.trackId,
                                            temporary = track.trackId in temporaryTrackIds,
                                            linked = isLinked,
                                            unavailable = linkedUnavailable,
                                            onDismiss = { rowMenuTrackId = null },
                                            onAddToPlaylist = {
                                                playlistTargets = listOf(track.trackId)
                                            },
                                            onKeep = { onKeepTracks(setOf(track.trackId)) },
                                            onCopyLinked = { onCopyLinkedTrack(track.trackId) },
                                            onLocate = { onRepickTrack(track.trackId) },
                                            onRemoveTemporary = {
                                                onRemoveTemporaryTracks(setOf(track.trackId))
                                            },
                                            onRemove = { removeConfirmTrack = track },
                                        )
                                    }
                                }
                            },
                        )
                    }
                    when (tracks.loadState.append) {
                        is LoadState.Loading ->
                            item("append-loading") {
                                Box(
                                    Modifier.fillMaxWidth().padding(16.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CircularProgressIndicator(
                                        Modifier.size(22.dp),
                                        strokeWidth = 2.dp,
                                    )
                                }
                            }
                        is LoadState.Error ->
                            item("append-error") {
                                TextButton(
                                    onClick = tracks::retry,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("Try loading more")
                                }
                            }
                        else -> Unit
                    }
                }
        }
    }

    removeConfirmTrack?.let { track ->
        AlertDialog(
            onDismissRequest = { removeConfirmTrack = null },
            title = { Text("Remove from library?") },
            text = {
                Text(
                    "Unison removes this song from your library and playlists. The file on your phone is not deleted."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        removeConfirmTrack = null
                        onRemoveTrack(track.trackId)
                    }
                ) {
                    Text("Remove")
                }
            },
            dismissButton = {
                TextButton(onClick = { removeConfirmTrack = null }) { Text("Cancel") }
            },
        )
    }

    if (playlistTargets.isNotEmpty()) {
        PlaylistPickerSheet(
            playlists = playlists,
            title = "Add to playlist",
            onDismiss = { playlistTargets = emptyList() },
            onConfirm = { playlistIds, newPlaylistName ->
                onAddTracksToPlaylists(playlistIds, playlistTargets, newPlaylistName)
                playlistTargets = emptyList()
                selected = emptySet()
            },
        )
    }
}

@Composable
private fun TrackMenu(
    expanded: Boolean,
    temporary: Boolean,
    linked: Boolean,
    unavailable: Boolean,
    onDismiss: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onKeep: () -> Unit,
    onCopyLinked: () -> Unit,
    onLocate: () -> Unit,
    onRemoveTemporary: () -> Unit,
    onRemove: () -> Unit,
) {
    @Composable
    fun Action(label: String, icon: ImageVector, action: () -> Unit) {
        DropdownMenuItem(
            text = { Text(label) },
            leadingIcon = { Icon(icon, null) },
            onClick = {
                onDismiss()
                action()
            },
        )
    }

    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        if (unavailable) {
            Action("Locate file", Icons.Default.FolderOpen, onLocate)
            Action("Remove from library", Icons.Default.DeleteOutline, onRemove)
        } else {
            Action("Add to playlist", Icons.AutoMirrored.Filled.PlaylistAdd, onAddToPlaylist)
            if (temporary) Action("Keep on this phone", Icons.Default.DownloadDone, onKeep)
            if (linked) Action("Copy into Unison", Icons.Default.ContentCopy, onCopyLinked)
            if (temporary) {
                Action("Remove temporary copy", Icons.Default.DeleteOutline, onRemoveTemporary)
            }
        }
    }
}

@Composable
private fun SelectionToolbar(
    selectedCount: Int,
    allSelected: Boolean,
    hasTemporary: Boolean,
    onClose: () -> Unit,
    onSelectAll: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onKeep: () -> Unit,
    onRemoveTemporary: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Exit selection") }
                Text(
                    "$selectedCount selected",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).wrapContentWidth(Alignment.Start),
                )
                TextButton(onClick = onSelectAll) {
                    Text(if (allSelected) "Clear all" else "Select all")
                }
            }
            val buttonPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilledTonalButton(
                    onClick = onAddToPlaylist,
                    contentPadding = buttonPadding,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.AutoMirrored.Filled.PlaylistAdd, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Playlist")
                }
                FilledTonalButton(
                    onClick = onKeep,
                    enabled = hasTemporary,
                    contentPadding = buttonPadding,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.DownloadDone, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Keep")
                }
                FilledTonalButton(
                    onClick = onRemoveTemporary,
                    enabled = hasTemporary,
                    contentPadding = buttonPadding,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.DeleteOutline, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Remove")
                }
            }
        }
    }
}

private fun LibrarySort.label(): String =
    when (this) {
        LibrarySort.RECENT -> "Recently added"
        LibrarySort.TITLE -> "Title"
        LibrarySort.ARTIST -> "Artist"
        LibrarySort.ALBUM -> "Album"
    }
