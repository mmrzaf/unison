package com.darius.unison.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.IntentCompat
import com.darius.unison.app.AppContainer
import com.darius.unison.library.LibraryImportProgress
import com.darius.unison.library.LibraryImportStage
import com.darius.unison.library.M3uResolutionPolicy
import com.darius.unison.library.M3uUnresolvedEntry
import com.darius.unison.model.RetentionPolicy
import com.darius.unison.model.TrackId
import com.darius.unison.util.DiagnosticCategory
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Owns import jobs, progress, shared-file routing, and unresolved M3U decisions. */
internal class LibraryImportCoordinator(
    private val application: Application,
    private val container: AppContainer,
    private val scope: CoroutineScope,
    private val activeOperationCount: MutableStateFlow<Int>,
    private val message: MutableStateFlow<String?>,
    private val queueSelection: QueueSelectionCoordinator,
) {
    private val _importProgress = MutableStateFlow<ImportProgress?>(null)
    val importProgress = _importProgress.asStateFlow()
    private val _pendingM3uResolution = MutableStateFlow<PendingM3uResolution?>(null)
    val pendingM3uResolution = _pendingM3uResolution.asStateFlow()
    private val _pendingMusicImport = MutableStateFlow<PendingMusicImport?>(null)
    val pendingMusicImport = _pendingMusicImport.asStateFlow()
    private var importJob: Job? = null

    fun importMusic(uris: List<Uri>, toRoom: Boolean) {
        val uniqueUris = uris.distinct()
        if (uniqueUris.isEmpty()) return
        _pendingMusicImport.value =
            PendingMusicImport(
                uris = uniqueUris,
                isM3u = false,
                defaultSaveToLibrary = !toRoom,
                defaultAddToRoom = toRoom,
                sharedFromAnotherApp = false,
            )
    }

    fun cancel() {
        val job = importJob ?: return
        _importProgress.update { current ->
            current?.copy(headline = "Cancelling…", detail = "Stopping folder and metadata work")
        }
        message.value = "Import cancelled"
        job.cancel()
    }

    fun importFolder(treeUri: Uri, toRoom: Boolean) {
        if (importJob?.isActive == true) {
            message.value = "Finish or cancel the current import first"
            return
        }
        importJob = scope.launch {
            activeOperationCount.update { it + 1 }
            _importProgress.value = ImportProgress(0, 0, "Scanning folder")
            var handedOff = false
            container.persistedUriPermissions.persistReadPermission(treeUri)
            try {
                val uris = container.importManager.listAudioUris(treeUri)
                if (uris.isEmpty()) {
                    message.value = "No supported audio found in this folder"
                    return@launch
                }
                _pendingMusicImport.value =
                    PendingMusicImport(
                        uris = uris,
                        isM3u = false,
                        defaultSaveToLibrary = true,
                        defaultAddToRoom = toRoom,
                        sharedFromAnotherApp = false,
                        isFolder = true,
                        folderGrantUri = treeUri,
                    )
                handedOff = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logImportFailure(
                    eventName = "library.import.folder_failed",
                    error = error,
                    attributes = mapOf("import.folder_permission" to true),
                )
                message.value = "Unison could not read this folder"
            } finally {
                if (!handedOff) {
                    container.trackRepository.releaseGrantIfUnused(treeUri.toString())
                }
                _importProgress.value = null
                activeOperationCount.update { (it - 1).coerceAtLeast(0) }
                importJob = null
            }
        }
    }

    fun importM3u(uri: Uri, toRoom: Boolean) {
        _pendingMusicImport.value =
            PendingMusicImport(
                uris = listOf(uri),
                isM3u = true,
                defaultSaveToLibrary = true,
                defaultAddToRoom = toRoom,
                sharedFromAnotherApp = false,
            )
    }

    fun resolvePendingM3u(treeUri: Uri) {
        val pending = _pendingM3uResolution.value ?: return
        startM3uImport(
            pending.sourceUri,
            pending.toRoom,
            treeUri,
            pending.playlistId,
            pending.manualSelections,
            pending.allowLinked,
        )
    }

    fun choosePendingM3uCandidate(entryIndex: Int, trackId: TrackId) {
        val pending = _pendingM3uResolution.value ?: return
        val ambiguity = pending.ambiguous.firstOrNull { it.entryIndex == entryIndex } ?: return
        val selected = ambiguity.candidates.firstOrNull { it.trackId == trackId } ?: return
        scope.launch {
            withBusyOperation {
                    userResult {
                        val resolved =
                            checkNotNull(
                                M3uResolutionPolicy.choose(
                                    pending.resolvedEntries,
                                    ambiguity,
                                    selected.trackId,
                                )
                            )
                        container.playlistRepository.replaceTracks(
                            pending.playlistId,
                            M3uResolutionPolicy.orderedTrackIds(resolved),
                        )
                        pending.copy(
                            resolvedEntries = resolved,
                            ambiguous = pending.ambiguous.filterNot { it.entryIndex == entryIndex },
                            manualSelections = pending.manualSelections + (entryIndex to trackId),
                        )
                    }
                }
                .onSuccess(::updatePendingM3u)
                .onFailure { error ->
                    logImportFailure(
                        eventName = "library.import.playlist_match_update_failed",
                        error = error,
                        attributes = mapOf("import.operation" to "resolve_ambiguous_match"),
                    )
                    message.value = "Could not update this playlist match"
                }
        }
    }

    fun skipPendingM3uAmbiguity(entryIndex: Int) {
        val pending = _pendingM3uResolution.value ?: return
        val ambiguity = pending.ambiguous.firstOrNull { it.entryIndex == entryIndex } ?: return
        updatePendingM3u(
            pending.copy(
                ambiguous = pending.ambiguous.filterNot { it.entryIndex == entryIndex },
                unresolved =
                    (pending.unresolved +
                            M3uUnresolvedEntry(
                                entryIndex = entryIndex,
                                entry = ambiguity.entry,
                                reason = "Ambiguous match skipped",
                            ))
                        .sortedBy(M3uUnresolvedEntry::entryIndex),
            )
        )
    }

    fun finishPendingM3uWithoutFolder() {
        val pending = _pendingM3uResolution.value ?: return
        _pendingM3uResolution.value = null
        if (pending.toRoom && pending.availableTracks.isNotEmpty()) {
            queueSelection.request(
                "Add playlist to room",
                pending.availableTracks.map { it.trackId },
            )
        }
        val skippedUnavailable = pending.unresolved.size + pending.ambiguous.size
        val skippedDuplicates = pending.skippedDuplicateCount
        message.value =
            when {
                pending.availableTracks.isEmpty() -> "No playlist tracks were available"
                skippedUnavailable > 0 || skippedDuplicates > 0 ->
                    buildString {
                        append("Imported ${pending.availableTracks.size}")
                        if (skippedUnavailable > 0) {
                            append("; skipped $skippedUnavailable unavailable")
                        }
                        if (skippedDuplicates > 0) {
                            append("; skipped $skippedDuplicates duplicate")
                            if (skippedDuplicates != 1) append('s')
                        }
                    }
                else ->
                    "Imported ${pending.availableTracks.size} track${if (pending.availableTracks.size == 1) "" else "s"}"
            }
    }

    fun handleIntent(intent: Intent?) {
        if (intent == null) return
        val uris =
            when (intent.action) {
                Intent.ACTION_SEND,
                Intent.ACTION_SEND_MULTIPLE -> intent.readSharedUris()
                else -> emptyList()
            }
        if (uris.isEmpty()) return
        val isPlaylist = uris.size == 1 && isM3u(intent.type, uris.single())
        _pendingMusicImport.value =
            PendingMusicImport(
                uris = uris,
                isM3u = isPlaylist,
                defaultSaveToLibrary = true,
                defaultAddToRoom = false,
                sharedFromAnotherApp = true,
            )
    }

    fun resolvePendingImport(destination: MusicDestination?) {
        val pending = _pendingMusicImport.value ?: return
        _pendingMusicImport.value = null
        if (destination == null || !destination.hasDestination) {
            pending.folderGrantUri?.let { grant ->
                scope.launch { container.trackRepository.releaseGrantIfUnused(grant.toString()) }
            }
            return
        }
        if (pending.isM3u) {
            startM3uImport(
                sourceUri = pending.uris.single(),
                toRoom = destination.addToRoom,
                treeUri = null,
                existingPlaylistId = null,
                manualSelections = emptyMap(),
                allowLinked = !pending.sharedFromAnotherApp,
            )
            return
        }
        startAudioImport(
            uris = pending.uris,
            destination = destination,
            allowLinked = !pending.sharedFromAnotherApp,
            isFolder = pending.isFolder,
            folderGrantUri = pending.folderGrantUri,
        )
    }

    private fun startM3uImport(
        sourceUri: Uri,
        toRoom: Boolean,
        treeUri: Uri?,
        existingPlaylistId: String?,
        manualSelections: Map<Int, TrackId>,
        allowLinked: Boolean = true,
    ) {
        if (importJob?.isActive == true) {
            message.value = "Finish or cancel the current import first"
            return
        }
        importJob = scope.launch {
            activeOperationCount.update { it + 1 }
            _importProgress.value = ImportProgress(0, 0, "Reading playlist")
            try {
                val block: suspend () -> com.darius.unison.library.M3uImportResult = {
                    container.importManager.importM3u(
                        uri = sourceUri,
                        musicTreeUri = treeUri,
                        existingPlaylistId = existingPlaylistId,
                        manualSelections = manualSelections,
                        allowLinked = allowLinked,
                        onProgress = { progress ->
                            _importProgress.value = progress.toUiProgress()
                        },
                    )
                }
                val result =
                    if (treeUri == null) block()
                    else {
                        container.persistedUriPermissions.withTemporaryReadPermission(
                            treeUri,
                            keep = { key ->
                                container.trackRepository.linkedGrantUris().contains(key)
                            },
                            block = block,
                        )
                    }
                updatePendingM3u(
                    PendingM3uResolution(
                        sourceUri = sourceUri,
                        playlistId = result.playlistId,
                        toRoom = toRoom,
                        resolvedEntries = result.resolvedEntries,
                        unresolved = result.unresolved,
                        ambiguous = result.ambiguous,
                        manualSelections = manualSelections,
                        allowLinked = allowLinked,
                    )
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logImportFailure(
                    eventName = "library.import.m3u_failed",
                    error = error,
                    attributes =
                        mapOf(
                            "import.folder_permission" to (treeUri != null),
                            "import.manual_selection_count" to manualSelections.size,
                        ),
                )
                message.value =
                    if (treeUri == null) {
                        "Unison could not import this playlist"
                    } else {
                        "Unison could not read this folder"
                    }
            } finally {
                _importProgress.value = null
                activeOperationCount.update { (it - 1).coerceAtLeast(0) }
                importJob = null
            }
        }
    }

    private fun updatePendingM3u(pending: PendingM3uResolution) {
        if (pending.ambiguous.isEmpty() && pending.unresolved.isEmpty()) {
            _pendingM3uResolution.value = null
            if (pending.toRoom && pending.availableTracks.isNotEmpty()) {
                queueSelection.request(
                    "Add playlist to room",
                    pending.availableTracks.map { it.trackId },
                )
            }
            val skippedDuplicates = pending.skippedDuplicateCount
            message.value =
                if (skippedDuplicates > 0) {
                    "Imported ${pending.availableTracks.size}; skipped $skippedDuplicates duplicate${if (skippedDuplicates == 1) "" else "s"}"
                } else {
                    "Imported ${pending.availableTracks.size} track${if (pending.availableTracks.size == 1) "" else "s"}"
                }
        } else {
            _pendingM3uResolution.value = pending
            message.value =
                when {
                    pending.ambiguous.isNotEmpty() ->
                        "${pending.ambiguous.size} playlist match${if (pending.ambiguous.size == 1) " needs" else "es need"} review"
                    else ->
                        "${pending.unresolved.size} playlist track${if (pending.unresolved.size == 1) " needs" else "s need"} their music folder"
                }
        }
    }

    private fun startAudioImport(
        uris: List<Uri>,
        destination: MusicDestination,
        allowLinked: Boolean,
        isFolder: Boolean = false,
        folderGrantUri: Uri? = null,
    ) {
        val uniqueUris = uris.distinct()
        if (uniqueUris.isEmpty()) {
            folderGrantUri?.let { grant ->
                scope.launch { container.trackRepository.releaseGrantIfUnused(grant.toString()) }
            }
            return
        }
        if (importJob?.isActive == true) {
            message.value = "Finish or cancel the current import first"
            folderGrantUri?.let { grant ->
                scope.launch { container.trackRepository.releaseGrantIfUnused(grant.toString()) }
            }
            return
        }
        importJob = scope.launch {
            activeOperationCount.update { it + 1 }
            _importProgress.value = ImportProgress(0, uniqueUris.size)
            try {
                val retention =
                    if (destination.keepsInLibrary) {
                        RetentionPolicy.KEEP_IN_LIBRARY
                    } else {
                        RetentionPolicy.TEMPORARY_24_HOURS
                    }
                val result =
                    container.importManager.importAudio(
                        uniqueUris,
                        retention,
                        allowLinked = allowLinked,
                        grantHint = folderGrantUri,
                    ) { completed, total ->
                        _importProgress.value = ImportProgress(completed, total)
                    }
                val trackIds = result.tracks.map { it.trackId }.distinct()
                var skippedCount = result.skippedCount
                if (destination.addToRoom && trackIds.isNotEmpty()) {
                    queueSelection.request(
                        title = if (isFolder) "Add folder to room" else "Add music to room",
                        trackIds = trackIds,
                        alwaysOfferChoice = isFolder,
                    )
                }

                var playlistFailures = 0
                if (trackIds.isNotEmpty()) {
                    destination.playlistIds.distinct().forEach { playlistId ->
                        try {
                            val appended =
                                container.playlistRepository.appendTracks(playlistId, trackIds)
                            skippedCount += appended.skippedCount
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            playlistFailures += 1
                            logImportFailure(
                                eventName = "library.import.playlist_update_failed",
                                error = error,
                                attributes =
                                    mapOf(
                                        "import.operation" to "append",
                                        "import.track_count" to trackIds.size,
                                    ),
                            )
                        }
                    }
                    destination.newPlaylistName?.trim()?.takeIf(String::isNotEmpty)?.let { name ->
                        try {
                            container.playlistRepository.create(name, trackIds)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            playlistFailures += 1
                            logImportFailure(
                                eventName = "library.import.playlist_update_failed",
                                error = error,
                                attributes =
                                    mapOf(
                                        "import.operation" to "create",
                                        "import.track_count" to trackIds.size,
                                    ),
                            )
                        }
                    }
                }

                if (result.errors.isNotEmpty()) {
                    container.diagnostics.warn(
                        component = TAG,
                        category = DiagnosticCategory.STORAGE,
                        eventName = "library.import.audio_partial_failure",
                        attributes =
                            mapOf(
                                "import.requested_count" to uniqueUris.size,
                                "import.imported_count" to trackIds.size,
                                "import.skipped_count" to skippedCount,
                                "import.error_count" to result.errors.size,
                            ),
                    )
                }

                message.value =
                    importCompletionMessage(
                        importedCount = trackIds.size,
                        linkedCount = result.linkedCount,
                        copiedCount = result.copiedCount,
                        linkLimitedCount = result.linkLimitedCount,
                        skippedCount = skippedCount,
                        importErrorCount = result.errors.size,
                        playlistFailures = playlistFailures,
                        destination = destination,
                        firstImportError = result.errors.firstOrNull(),
                    )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logImportFailure(
                    eventName = "library.import.audio_failed",
                    error = error,
                    attributes =
                        mapOf(
                            "import.requested_count" to uniqueUris.size,
                            "import.keep_in_library" to destination.keepsInLibrary,
                            "import.add_to_room" to destination.addToRoom,
                            "import.playlist_count" to destination.playlistIds.distinct().size,
                            "import.create_playlist" to
                                !destination.newPlaylistName.isNullOrBlank(),
                        ),
                )
                message.value = "Unison could not add this music"
            } finally {
                folderGrantUri?.let { grant ->
                    container.trackRepository.releaseGrantIfUnused(grant.toString())
                }
                _importProgress.value = null
                activeOperationCount.update { (it - 1).coerceAtLeast(0) }
                importJob = null
            }
        }
    }

    private fun importCompletionMessage(
        importedCount: Int,
        linkedCount: Int,
        copiedCount: Int,
        linkLimitedCount: Int,
        skippedCount: Int,
        importErrorCount: Int,
        playlistFailures: Int,
        destination: MusicDestination,
        firstImportError: String?,
    ): String {
        if (importedCount == 0) return firstImportError ?: "Unison could not add this music"
        if (playlistFailures > 0) return "Added $importedCount; some playlists could not be updated"
        if (importErrorCount > 0)
            return "Added $importedCount; $importErrorCount could not be opened"

        val places = buildList {
            if (destination.keepsInLibrary) add("your library")
            val playlistCount =
                destination.playlistIds.size +
                    if (destination.newPlaylistName.isNullOrBlank()) 0 else 1
            if (playlistCount == 1) add("a playlist")
            else if (playlistCount > 1) add("$playlistCount playlists")
            if (destination.addToRoom) add("the room")
        }
        val suffix =
            when (places.size) {
                0 -> ""
                1 -> places.single()
                2 -> places.joinToString(" and ")
                else -> places.dropLast(1).joinToString(", ") + ", and " + places.last()
            }
        val base =
            if (suffix.isBlank()) {
                "Added $importedCount ${if (importedCount == 1) "song" else "songs"}"
            } else {
                "Added $importedCount ${if (importedCount == 1) "song" else "songs"} to $suffix"
            }
        val notes = buildList {
            val copiedTotal = copiedCount + linkLimitedCount
            if (copiedTotal > 0) {
                add(
                    if (linkedCount > 0) "$linkedCount linked, $copiedTotal copied"
                    else "$copiedTotal copied"
                )
            }
            if (linkLimitedCount > 0) {
                add("Android limits remembered files; add a folder to link more")
            }
            if (skippedCount > 0) {
                add("skipped $skippedCount duplicate${if (skippedCount == 1) "" else "s"}")
            }
        }
        return if (notes.isEmpty()) base else "$base; ${notes.joinToString("; ")}"
    }

    private fun LibraryImportProgress.toUiProgress(): ImportProgress {
        val headline =
            when (stage) {
                LibraryImportStage.READING_PLAYLIST -> "Reading playlist"
                LibraryImportStage.INDEXING_FOLDER -> "Scanning music folder"
                LibraryImportStage.RESOLVING_ENTRIES -> "Matching playlist music"
                LibraryImportStage.IMPORTING_AUDIO -> "Importing playlist music"
                LibraryImportStage.FINALIZING -> "Saving playlist"
            }
        val detail =
            when (stage) {
                LibraryImportStage.INDEXING_FOLDER ->
                    buildString {
                        append("$documentsScanned documents scanned")
                        currentDirectory?.takeIf(String::isNotBlank)?.let {
                            append(" • ").append(it.takeLast(80))
                        }
                        append(" • ").append(elapsedMs / 1_000L).append('s')
                    }
                LibraryImportStage.RESOLVING_ENTRIES,
                LibraryImportStage.IMPORTING_AUDIO,
                LibraryImportStage.FINALIZING ->
                    "$tracksResolved matched • $unresolvedEntries missing • $ambiguousEntries ambiguous • ${elapsedMs / 1_000L}s"
                LibraryImportStage.READING_PLAYLIST -> null
            }
        return ImportProgress(
            completed = playlistEntriesProcessed,
            total = totalPlaylistEntries,
            headline = headline,
            detail = detail,
        )
    }

    private fun isM3u(mimeType: String?, uri: Uri): Boolean {
        if (mimeType in M3U_MIME_TYPES) return true
        val name =
            runCatching {
                    application.contentResolver
                        .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                }
                .getOrNull()
        return name?.lowercase(Locale.ROOT)?.let { it.endsWith(".m3u") || it.endsWith(".m3u8") } ==
            true
    }

    private fun Intent.readSharedUris(): List<Uri> {
        val fromExtras =
            when (action) {
                Intent.ACTION_SEND,
                Intent.ACTION_SEND_MULTIPLE ->
                    // Some senders incorrectly label a single Uri as ACTION_SEND_MULTIPLE.
                    // Use type-safe compatibility accessors for both valid representations.
                    listOfNotNull(
                            IntentCompat.getParcelableExtra(
                                this,
                                Intent.EXTRA_STREAM,
                                Uri::class.java,
                            )
                        )
                        .ifEmpty {
                            IntentCompat.getParcelableArrayListExtra(
                                    this,
                                    Intent.EXTRA_STREAM,
                                    Uri::class.java,
                                )
                                .orEmpty()
                        }

                else -> emptyList()
            }
        val fromClip = buildList {
            val value = clipData ?: return@buildList
            for (index in 0 until value.itemCount) value.getItemAt(index).uri?.let(::add)
        }
        return (fromExtras + fromClip + listOfNotNull(data)).distinct()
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

    private fun logImportFailure(
        eventName: String,
        error: Throwable,
        attributes: Map<String, Any?> = emptyMap(),
    ) {
        container.diagnostics.warn(
            component = TAG,
            category = DiagnosticCategory.STORAGE,
            eventName = eventName,
            attributes = attributes,
            throwable = error,
        )
    }

    private companion object {
        const val TAG = "LibraryImport"
        val M3U_MIME_TYPES =
            setOf("audio/x-mpegurl", "application/vnd.apple.mpegurl", "application/x-mpegurl")
    }
}
