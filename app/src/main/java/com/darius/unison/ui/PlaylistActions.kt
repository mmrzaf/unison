package com.darius.unison.ui

import android.app.Application
import android.net.Uri
import com.darius.unison.app.AppContainer
import com.darius.unison.library.M3uCodec
import com.darius.unison.library.M3uEntry
import com.darius.unison.library.PlaylistDetail
import com.darius.unison.model.TrackId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Playlist CRUD/export state holder. MainViewModel only wires its flow into the screen state. */
internal class PlaylistActions(
    private val application: Application,
    private val container: AppContainer,
    private val scope: CoroutineScope,
    private val activeOperationCount: MutableStateFlow<Int>,
    private val message: MutableStateFlow<String?>,
    private val availableQueueSlots: () -> Int?,
    private val queueSelection: QueueSelectionCoordinator,
) {
    private val _selectedPlaylist = MutableStateFlow<PlaylistDetail?>(null)
    val selectedPlaylist = _selectedPlaylist.asStateFlow()

    fun create(name: String, trackIds: List<TrackId>) {
        scope.launch {
            withBusyOperation { userResult { container.playlistRepository.create(name, trackIds) } }
                .onSuccess { message.value = "Playlist created" }
                .onFailure { message.value = "Could not create playlist" }
        }
    }

    fun open(playlistId: String) {
        scope.launch {
            withBusyOperation { userResult { container.playlistRepository.get(playlistId) } }
                .onSuccess { playlist ->
                    _selectedPlaylist.value = playlist
                    if (playlist == null) message.value = "This playlist is no longer available"
                }
                .onFailure { message.value = "Could not open playlist" }
        }
    }

    fun close() {
        _selectedPlaylist.value = null
    }

    fun rename(playlistId: String, name: String) {
        scope.launch {
            userResult {
                    container.playlistRepository.rename(playlistId, name)
                    refreshSelected(playlistId)
                }
                .onFailure { message.value = "Could not rename playlist" }
        }
    }

    fun replaceTracks(playlistId: String, trackIds: List<TrackId>) {
        scope.launch {
            userResult {
                    container.playlistRepository.replaceTracks(playlistId, trackIds)
                    refreshSelected(playlistId)
                }
                .onSuccess { message.value = "Playlist updated" }
                .onFailure { message.value = "Could not update playlist" }
        }
    }

    fun addTracks(playlistId: String, trackIds: List<TrackId>) {
        if (trackIds.isEmpty()) return
        scope.launch {
            userResult {
                    val result = container.playlistRepository.appendTracks(playlistId, trackIds)
                    refreshSelected(playlistId)
                    result
                }
                .onSuccess { result ->
                    message.value =
                        when {
                            result.addedCount == 0 && result.skippedCount > 0 ->
                                "Those songs are already in this playlist"

                            result.skippedCount > 0 ->
                                "Added ${result.addedCount}; skipped ${result.skippedCount} duplicate${if (result.skippedCount == 1) "" else "s"}"

                            else -> "Songs added"
                        }
                }
                .onFailure { message.value = "Could not update playlist" }
        }
    }

    fun addTracksToPlaylists(
        playlistIds: Set<String>,
        trackIds: List<TrackId>,
        newPlaylistName: String?,
    ) {
        if (trackIds.isEmpty()) return
        val existingIds = playlistIds.filter(String::isNotBlank).distinct()
        val normalizedNewName = newPlaylistName?.trim()?.takeIf(String::isNotEmpty)
        if (existingIds.isEmpty() && normalizedNewName == null) {
            message.value = "Choose a playlist"
            return
        }
        scope.launch {
            activeOperationCount.update { it + 1 }
            try {
                var succeeded = 0
                var failed = 0
                var skipped = 0
                existingIds.forEach { playlistId ->
                    userResult { container.playlistRepository.appendTracks(playlistId, trackIds) }
                        .onSuccess { result ->
                            succeeded += 1
                            skipped += result.skippedCount
                        }
                        .onFailure { failed += 1 }
                }
                normalizedNewName?.let { name ->
                    userResult { container.playlistRepository.create(name, trackIds) }
                        .onSuccess { succeeded += 1 }
                        .onFailure { failed += 1 }
                }
                _selectedPlaylist.value
                    ?.playlistId
                    ?.takeIf { it in existingIds }
                    ?.let { refreshSelected(it) }
                val base =
                    when {
                        succeeded == 0 -> "Could not update playlists"
                        failed > 0 ->
                            "Added songs; $failed playlist${if (failed == 1) "" else "s"} could not be updated"
                        succeeded == 1 -> "Songs added to playlist"
                        else -> "Songs added to $succeeded playlists"
                    }
                message.value =
                    if (succeeded > 0 && skipped > 0) {
                        "$base; skipped $skipped duplicate${if (skipped == 1) "" else "s"}"
                    } else {
                        base
                    }
            } finally {
                activeOperationCount.update { (it - 1).coerceAtLeast(0) }
            }
        }
    }

    fun moveTrack(playlistId: String, fromIndex: Int, toIndex: Int) {
        scope.launch {
            userResult {
                    container.playlistRepository.moveTrack(playlistId, fromIndex, toIndex)
                    refreshSelected(playlistId)
                }
                .onFailure { message.value = "Could not move this song" }
        }
    }

    fun removeTracks(playlistId: String, indices: Collection<Int>) {
        if (indices.isEmpty()) return
        scope.launch {
            userResult {
                    container.playlistRepository.removeTracksAt(playlistId, indices)
                    refreshSelected(playlistId)
                }
                .onSuccess {
                    message.value = if (indices.size == 1) "Song removed" else "Songs removed"
                }
                .onFailure { message.value = "Could not remove songs" }
        }
    }

    fun delete(playlistId: String) {
        scope.launch {
            userResult { container.playlistRepository.delete(playlistId) }
                .onSuccess {
                    if (_selectedPlaylist.value?.playlistId == playlistId)
                        _selectedPlaylist.value = null
                    message.value = "Playlist deleted"
                }
                .onFailure { message.value = "Could not delete playlist" }
        }
    }

    fun addToRoom(playlistId: String) {
        scope.launch {
            withBusyOperation { userResult { container.playlistRepository.get(playlistId) } }
                .onSuccess { detail ->
                    when {
                        detail == null -> message.value = "This playlist is no longer available"
                        detail.tracks.isEmpty() -> message.value = "This playlist is empty"
                        else ->
                            queueSelection.request(
                                title = "Add ${detail.name} to room",
                                trackIds = detail.tracks.map { it.trackId },
                                insertAfterCurrent = false,
                            )
                    }
                }
                .onFailure { message.value = "Could not open playlist" }
        }
    }

    fun addSelectionToRoom(
        includeAllMusic: Boolean,
        playlistIds: List<String>,
        trackIds: List<TrackId>,
        insertAfterCurrent: Boolean = false,
    ) {
        if (!includeAllMusic && playlistIds.isEmpty() && trackIds.isEmpty()) {
            message.value = "Choose music to add"
            return
        }
        val availableSlots = availableQueueSlots() ?: return
        scope.launch {
            withBusyOperation {
                    userResult {
                        val allMusicTracks =
                            if (includeAllMusic) {
                                container.trackRepository.libraryTrackIds("")
                            } else {
                                emptySet()
                            }
                        val details =
                            playlistIds.distinct().mapNotNull { playlistId ->
                                container.playlistRepository.get(playlistId)
                            }
                        QueueAddSelectionPolicy.merge(allMusicTracks, details, trackIds)
                    }
                }
                .onSuccess { candidates ->
                    if (candidates.isEmpty()) {
                        message.value = "The selected music is empty"
                    } else {
                        queueSelection.request(
                            title = "Add selected music to room",
                            trackIds = candidates,
                            insertAfterCurrent = insertAfterCurrent,
                        )
                    }
                }
                .onFailure { message.value = "Could not add this music" }
        }
    }

    fun export(playlistId: String, destination: Uri) {
        scope.launch {
            withBusyOperation {
                    userResult {
                        val detail =
                            container.playlistRepository.get(playlistId)
                                ?: error("Playlist not found")
                        val text =
                            M3uCodec.encode(
                                detail.tracks.map { track ->
                                    M3uEntry(
                                        // Managed audio lives in app-private storage that no
                                        // other app can read, so the portable reference is the
                                        // original filename relative to the exported playlist.
                                        reference =
                                            track.originalFileName?.takeIf(String::isNotBlank)
                                                ?: "${track.displayTitle.safeFileName().ifBlank { "track" }}.audio",
                                        durationSeconds =
                                            track.durationMs.takeIf { it > 0 }?.div(1000),
                                        displayTitle =
                                            listOfNotNull(track.artist, track.displayTitle)
                                                .joinToString(" - "),
                                    )
                                }
                            )
                        application.contentResolver
                            .openOutputStream(destination, "wt")
                            ?.bufferedWriter(Charsets.UTF_8)
                            ?.use { it.write(text) } ?: error("Could not create export file")
                    }
                }
                .onSuccess { message.value = "Playlist exported" }
                .onFailure { message.value = "Could not export playlist" }
        }
    }

    private suspend fun refreshSelected(playlistId: String) {
        if (_selectedPlaylist.value?.playlistId == playlistId) {
            _selectedPlaylist.value = container.playlistRepository.get(playlistId)
        }
    }

    private suspend fun <T> withBusyOperation(block: suspend () -> T): T {
        activeOperationCount.update { it + 1 }
        return try {
            block()
        } finally {
            activeOperationCount.update { (it - 1).coerceAtLeast(0) }
        }
    }

    private suspend fun <T> userResult(block: suspend () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
}
