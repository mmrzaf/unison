package com.darius.unison.library

import android.content.ContentResolver
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.map as mapPaging
import androidx.room.withTransaction
import com.darius.unison.model.RetentionPolicy
import com.darius.unison.model.TrackDescriptor
import com.darius.unison.model.TrackId
import com.darius.unison.room.port.TrackStore
import com.darius.unison.storage.ManagedFileLeaseReason
import com.darius.unison.storage.ManagedFileStore
import com.darius.unison.storage.TrackEntity
import com.darius.unison.storage.TrackSourceEntity
import com.darius.unison.storage.TrackSourceMutationGate
import com.darius.unison.storage.UnisonDatabase
import com.darius.unison.util.AudioMimePolicy
import com.darius.unison.util.DiagnosticCategory
import com.darius.unison.util.DiagnosticLog
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

data class StorageSummary(
    val totalBytes: Long = 0L,
    val keptBytes: Long = 0L,
    val temporaryBytes: Long = 0L,
)

enum class LibrarySort {
    RECENT,
    TITLE,
    ARTIST,
    ALBUM,
}

class TrackRepository
internal constructor(
    private val context: Context,
    private val database: UnisonDatabase,
    private val fileStore: ManagedFileStore,
    private val log: DiagnosticLog,
    availableStorageBytes: (() -> Long)? = null,
    private val sourceMutations: TrackSourceMutationGate = TrackSourceMutationGate(),
) : TrackStore {
    private val importStorageGate =
        ImportStorageGate(
            maximumTrackBytes = MAX_TRACK_BYTES,
            reserveBytes = MIN_FREE_SPACE_BYTES,
            availableBytes = availableStorageBytes ?: ::availableManagedStorageBytes,
        )

    fun pagedLibrary(query: String, sort: LibrarySort): Flow<PagingData<TrackDescriptor>> =
        Pager(
                config =
                    PagingConfig(
                        pageSize = LIBRARY_PAGE_SIZE,
                        initialLoadSize = LIBRARY_INITIAL_LOAD_SIZE,
                        prefetchDistance = LIBRARY_PREFETCH_DISTANCE,
                        enablePlaceholders = false,
                    ),
                pagingSourceFactory = {
                    val normalizedQuery = normalizeSearchQuery(query)
                    val dao = database.trackDao()
                    if (normalizedQuery.isEmpty()) {
                        when (sort) {
                            LibrarySort.RECENT -> dao.pagingRecent()
                            LibrarySort.TITLE -> dao.pagingByTitle()
                            LibrarySort.ARTIST -> dao.pagingByArtist()
                            LibrarySort.ALBUM -> dao.pagingByAlbum()
                        }
                    } else {
                        when (sort) {
                            LibrarySort.RECENT -> dao.searchRecent(normalizedQuery)
                            LibrarySort.TITLE -> dao.searchByTitle(normalizedQuery)
                            LibrarySort.ARTIST -> dao.searchByArtist(normalizedQuery)
                            LibrarySort.ALBUM -> dao.searchByAlbum(normalizedQuery)
                        }
                    }
                },
            )
            .flow
            .map { pagingData -> pagingData.mapPaging(TrackEntity::toDescriptor) }

    fun observeLibraryCount(query: String): Flow<Int> {
        val normalizedQuery = normalizeSearchQuery(query)
        return if (normalizedQuery.isEmpty()) {
            database.trackDao().observeLibraryCount()
        } else {
            database.trackDao().observeSearchCount(normalizedQuery)
        }
    }

    suspend fun libraryTrackIds(query: String, limit: Int = Int.MAX_VALUE): Set<TrackId> {
        require(limit >= 0) { "Track limit must not be negative" }
        if (limit == 0) return emptySet()
        val normalizedQuery = normalizeSearchQuery(query)
        val ids =
            if (normalizedQuery.isEmpty()) {
                database.trackDao().libraryTrackIds(limit)
            } else {
                database.trackDao().searchTrackIds(normalizedQuery, limit)
            }
        return ids.mapTo(linkedSetOf(), ::TrackId)
    }

    val temporaryTrackIds: Flow<Set<TrackId>> =
        database.trackSourceDao().observeTemporaryTrackIds().map { ids ->
            ids.mapTo(mutableSetOf(), ::TrackId)
        }
    val storageSummary: Flow<StorageSummary> =
        combine(
            database.trackSourceDao().observeManagedBytes(),
            database.trackSourceDao().observeKeptBytes(),
            database.trackSourceDao().observeTemporaryBytes(),
        ) { total, kept, temporary ->
            StorageSummary(
                totalBytes = total.coerceAtLeast(0L),
                keptBytes = kept.coerceAtLeast(0L),
                temporaryBytes = temporary.coerceAtLeast(0L),
            )
        }

    suspend fun get(trackId: TrackId): TrackDescriptor? =
        database.trackDao().get(trackId.value)?.toDescriptor()

    override suspend fun markPlayed(trackId: TrackId) {
        database.trackDao().markPlayed(trackId.value, System.currentTimeMillis())
    }

    suspend fun findReferenceCandidates(fileName: String, title: String): List<TrackDescriptor> =
        database.trackDao().findReferenceCandidates(fileName, title).map(TrackEntity::toDescriptor)

    override suspend fun getMany(trackIds: List<TrackId>): List<TrackDescriptor> {
        if (trackIds.isEmpty()) return emptyList()
        // Android's SQLite bind-variable limit varies by platform build. Large imported
        // playlists are valid, so query in conservative chunks and restore caller order.
        val idChunks =
            trackIds
                .asSequence()
                .map(TrackId::value)
                .distinct()
                .chunked(SQLITE_BIND_CHUNK_SIZE)
                .toList()
        val entities = mutableListOf<TrackEntity>()
        for (chunk in idChunks) entities += database.trackDao().getMany(chunk)
        val byId = entities.associate { TrackId(it.trackId) to it.toDescriptor() }
        return trackIds.mapNotNull(byId::get)
    }

    override suspend fun hasVerifiedSource(trackId: TrackId): Boolean =
        withContext(Dispatchers.IO) {
            val expectedSize = database.trackDao().get(trackId.value)?.sizeBytes
            verifiedManagedFile(trackId, expectedSize) != null
        }

    override suspend fun requireReadableFile(trackId: TrackId): File? =
        withContext(Dispatchers.IO) {
            val expectedSize = database.trackDao().get(trackId.value)?.sizeBytes
            verifiedManagedFile(trackId, expectedSize)?.also {
                reconcilePendingDeleteWithManagedReference(trackId)
            }
        }

    /**
     * Resolves the verified managed file first, then atomically establishes the requested lease. If
     * deletion wins in the small resolution-to-lease gap, resolution is retried once.
     */
    override suspend fun requireReadableFileWithLease(
        trackId: TrackId,
        reason: ManagedFileLeaseReason,
    ): ManagedFileStore.LeasedManagedFile? =
        withContext(Dispatchers.IO) {
            repeat(2) {
                val resolved = requireReadableFile(trackId) ?: return@withContext null
                val leased =
                    fileStore.acquireExistingFileLease(
                        trackId = trackId,
                        expectedSize = resolved.length(),
                        reason = reason,
                    )
                if (leased != null) return@withContext leased
            }
            null
        }

    override suspend fun registerManagedFile(
        descriptor: TrackDescriptor,
        retentionPolicy: RetentionPolicy,
    ) {
        val normalized = normalizeDescriptor(descriptor)
        sourceMutations.withTrack(normalized.trackId) {
            val publicationLease =
                fileStore.acquireLease(
                    normalized.trackId,
                    ManagedFileLeaseReason.REFERENCE_PUBLICATION,
                )
            try {
                check(
                    fileStore.hasVerified(
                        normalized.trackId,
                        normalized.sizeBytes,
                    )
                ) {
                    "Managed audio is missing or incomplete"
                }
                val now = System.currentTimeMillis()
                database.withTransaction {
                    upsertTrack(normalized, now)
                    val sourceId = "managed:${normalized.trackId.value}"
                    val existing = database.trackSourceDao().get(sourceId)
                    val effectiveRetention =
                        strongerRetention(
                            existing?.retentionPolicy?.let(::retentionPolicyOrNull),
                            retentionPolicy,
                        )
                    database
                        .trackSourceDao()
                        .upsert(
                            TrackSourceEntity(
                                sourceId = sourceId,
                                trackId = normalized.trackId.value,
                                retentionPolicy = effectiveRetention.name,
                                verified = true,
                                lastVerifiedAt = now,
                                expiresAt = effectiveRetention.expiryFrom(now),
                            )
                        )
                }
                fileStore.cancelPendingDelete(normalized.trackId)
                check(database.trackSourceDao().countForTrack(normalized.trackId.value) > 0) {
                    fileStore.requestDelete(normalized.trackId)
                    "Managed registration was superseded by deletion"
                }
            } finally {
                publicationLease.close()
            }
        }
    }

    /**
     * Imports audio into Unison's app-owned content-addressed store. File pickers, the Android
     * share sheet, M3U resolution, playlists, and room additions all use this same path so playback
     * never depends on a short-lived provider permission or a file that can move underneath the
     * room.
     */
    suspend fun importUri(
        uri: Uri,
        retentionPolicy: RetentionPolicy = RetentionPolicy.KEEP_IN_LIBRARY,
    ): TrackDescriptor =
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            val name = queryDisplayName(resolver, uri)
            val providerMime = resolver.getType(uri)
            val metadata = extractMetadata(uri)
            val mimeResolution =
                AudioMimePolicy.resolve(
                    providerMimeType = providerMime,
                    metadataMimeType = metadata.mimeType,
                    fileName = name,
                )
            validateAudioCandidate(name, mimeResolution.mimeType, metadata.durationMs)
            log.debug(
                TAG,
                DiagnosticCategory.STORAGE,
                "storage.track.mime_resolved",
                attributes =
                    mapOf(
                        "track.mime_provider" to providerMime,
                        "track.mime_metadata" to metadata.mimeType,
                        "track.mime_resolved" to mimeResolution.mimeType,
                        "track.mime_source" to mimeResolution.source.name,
                        "track.file_extension" to
                            name?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)?.take(12),
                    ),
            )

            val result =
                copyWithStorageBudget(resolver, uri) { input, copyLimit ->
                    fileStore.copyAndHashWithLease(
                        input = input,
                        maxBytes = copyLimit,
                        reason = ManagedFileLeaseReason.REFERENCE_PUBLICATION,
                    )
                } ?: error("Unable to open selected file")

            try {
                if (result.sizeBytes !in 1..MAX_TRACK_BYTES) {
                    error("The selected audio file is empty or too large")
                }
                val descriptor =
                    normalizeDescriptor(
                        TrackDescriptor(
                            trackId = result.trackId,
                            sizeBytes = result.sizeBytes,
                            mimeType = mimeResolution.mimeType,
                            durationMs = metadata.durationMs,
                            title = metadata.title,
                            artist = metadata.artist,
                            album = metadata.album,
                            originalFileName = name,
                        )
                    )
                registerManagedFile(descriptor, retentionPolicy)
                descriptor
            } finally {
                result.lease.close()
            }
        }

    suspend fun keep(trackId: TrackId) {
        keepMany(listOf(trackId))
    }

    suspend fun keepMany(trackIds: Collection<TrackId>) {
        trackIds
            .asSequence()
            .map(TrackId::value)
            .distinct()
            .chunked(SQLITE_BIND_CHUNK_SIZE)
            .forEach { chunk ->
                database
                    .trackSourceDao()
                    .updateRetentionForTracks(
                        trackIds = chunk,
                        policy = RetentionPolicy.KEEP_IN_LIBRARY.name,
                    )
            }
    }

    override suspend fun touchTemporary(trackId: TrackId) {
        database
            .trackSourceDao()
            .extendTemporary(
                trackId.value,
                System.currentTimeMillis() + TEMPORARY_RETENTION_MS,
            )
    }

    suspend fun deleteTemporary(trackId: TrackId) {
        withContext(Dispatchers.IO) {
            sourceMutations.withTrack(trackId) { deleteTemporarySources(trackId) }
        }
    }

    private suspend fun deleteTemporarySources(trackId: TrackId) {
        var deleteManagedBytes = false
        database.withTransaction {
            val sourceDao = database.trackSourceDao()
            val temporary =
                sourceDao.getForTrack(trackId.value).filter {
                    it.retentionPolicy == RetentionPolicy.TEMPORARY_24_HOURS.name
                }
            for (source in temporary) sourceDao.delete(source)
            deleteManagedBytes = sourceDao.countForTrack(trackId.value) == 0
            if (deleteManagedBytes) database.trackDao().delete(trackId.value)
        }
        if (deleteManagedBytes) fileStore.requestDelete(trackId)
    }

    suspend fun clearTemporary(excludedTrackIds: Set<TrackId> = emptySet()): Int =
        withContext(Dispatchers.IO) {
            val excluded = excludedTrackIds.mapTo(hashSetOf()) { it.value }
            var removed = 0
            var afterTrackId = ""
            while (true) {
                val page =
                    database
                        .trackSourceDao()
                        .temporaryTrackIdsAfter(afterTrackId, TEMPORARY_DELETE_BATCH_SIZE)
                if (page.isEmpty()) break
                afterTrackId = page.last()
                val candidates = page.filterNot(excluded::contains)
                if (candidates.isEmpty()) continue

                candidates.forEach { trackIdValue ->
                    val trackId = TrackId(trackIdValue)
                    sourceMutations.withTrack(trackId) { deleteTemporarySources(trackId) }
                }
                removed += candidates.size
            }
            removed
        }

    private suspend fun reconcilePendingDeleteWithManagedReference(trackId: TrackId) {
        if (!fileStore.isDeletePending(trackId)) return
        sourceMutations.withTrack(trackId) {
            if (!fileStore.isDeletePending(trackId)) return@withTrack
            val publicationLease =
                fileStore.acquireLease(trackId, ManagedFileLeaseReason.REFERENCE_PUBLICATION)
            try {
                if (database.trackSourceDao().countForTrack(trackId.value) > 0) {
                    fileStore.cancelPendingDelete(trackId)
                    if (database.trackSourceDao().countForTrack(trackId.value) == 0) {
                        fileStore.requestDelete(trackId)
                    }
                }
            } finally {
                publicationLease.close()
            }
        }
    }

    private suspend fun verifiedManagedFile(trackId: TrackId, expectedSize: Long?): File? =
        sourceMutations.withTrack(trackId) {
            val file = fileStore.finalFile(trackId)
            if (fileStore.hasVerified(trackId, expectedSize)) return@withTrack file
            val managedSourceId = "managed:${trackId.value}"
            var deleteManagedBytes = false
            database.withTransaction {
                val trackSourceDao = database.trackSourceDao()

                trackSourceDao.get(managedSourceId)?.let { source ->
                    trackSourceDao.delete(source)
                }
                deleteManagedBytes = trackSourceDao.countForTrack(trackId.value) == 0
                if (deleteManagedBytes) database.trackDao().delete(trackId.value)
            }
            if (deleteManagedBytes) fileStore.requestDelete(trackId)
            null
        }

    private fun strongerRetention(
        existing: RetentionPolicy?,
        requested: RetentionPolicy,
    ): RetentionPolicy =
        when {
            existing == RetentionPolicy.KEEP_IN_LIBRARY ||
                requested == RetentionPolicy.KEEP_IN_LIBRARY -> RetentionPolicy.KEEP_IN_LIBRARY
            existing == RetentionPolicy.TEMPORARY_24_HOURS ||
                requested == RetentionPolicy.TEMPORARY_24_HOURS ->
                RetentionPolicy.TEMPORARY_24_HOURS

            else -> requested
        }

    private fun retentionPolicyOrNull(value: String): RetentionPolicy? =
        runCatching { RetentionPolicy.valueOf(value) }.getOrNull()

    private fun RetentionPolicy.expiryFrom(now: Long): Long? =
        if (this == RetentionPolicy.TEMPORARY_24_HOURS) now + TEMPORARY_RETENTION_MS else null

    private suspend fun upsertTrack(descriptor: TrackDescriptor, now: Long) {
        val existing = database.trackDao().get(descriptor.trackId.value)
        database
            .trackDao()
            .upsert(
                descriptor
                    .toEntity(existing?.createdAt ?: now)
                    .copy(
                        lastPlayedAt = existing?.lastPlayedAt,
                        recentSortAt = existing?.recentSortAt ?: now,
                    )
            )
    }

    private suspend fun <T> copyWithStorageBudget(
        resolver: ContentResolver,
        uri: Uri,
        copy: suspend (java.io.InputStream, Long) -> T,
    ): T? =
        importStorageGate.withBudget(querySize(resolver, uri)) { copyLimit ->
            resolver.openInputStream(uri)?.use { input -> copy(input, copyLimit) }
        }

    @Suppress("UsableSpace")
    private fun availableManagedStorageBytes(): Long {
        val storageManager = context.getSystemService(StorageManager::class.java)
        val allocatableBytes =
            runCatching {
                    storageManager.getAllocatableBytes(
                        storageManager.getUuidForPath(context.filesDir)
                    )
                }
                .getOrNull()
        return allocatableBytes ?: context.filesDir.usableSpace
    }

    private fun querySize(resolver: ContentResolver, uri: Uri): Long? =
        runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor
                    ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
                }
            }
            .getOrNull()

    private fun normalizeDescriptor(descriptor: TrackDescriptor): TrackDescriptor {
        require(descriptor.trackId.value.matches(TRACK_ID_PATTERN)) { "Invalid audio identity" }
        require(descriptor.sizeBytes in 1..MAX_TRACK_BYTES) { "Invalid audio size" }
        val normalizedMime =
            AudioMimePolicy.resolve(
                    providerMimeType = descriptor.mimeType,
                    metadataMimeType = null,
                    fileName = descriptor.originalFileName,
                )
                .mimeType
        return descriptor.copy(
            mimeType = normalizedMime.cleanText(MAX_MIME_LENGTH),
            durationMs = descriptor.durationMs.coerceIn(0, MAX_TRACK_DURATION_MS),
            title = descriptor.title.cleanText(MAX_METADATA_LENGTH),
            artist = descriptor.artist.cleanText(MAX_METADATA_LENGTH),
            album = descriptor.album.cleanText(MAX_METADATA_LENGTH),
            originalFileName = descriptor.originalFileName.cleanText(MAX_FILENAME_LENGTH),
        )
    }

    private fun String?.cleanText(maxLength: Int): String? =
        this?.filterNot { it.isISOControl() }?.trim()?.take(maxLength)?.ifBlank { null }

    private fun validateAudioCandidate(name: String?, mimeType: String?, durationMs: Long) {
        val extension = name?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
        val looksLikeAudio =
            mimeType?.startsWith("audio/", ignoreCase = true) == true ||
                extension in SUPPORTED_AUDIO_EXTENSIONS ||
                durationMs > 0
        require(looksLikeAudio) { "The selected file is not recognized as audio" }
    }

    private fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? =
        runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }
            .getOrNull()

    private fun extractMetadata(uri: Uri): AudioMetadata {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            AudioMetadata(
                durationMs =
                    retriever
                        .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull() ?: 0,
                title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE),
                artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                mimeType = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE),
            )
        } catch (error: Exception) {
            log.debug(
                TAG,
                DiagnosticCategory.STORAGE,
                "storage.track.metadata_unavailable",
                throwable = error,
            )
            AudioMetadata()
        } finally {
            runCatching { retriever.release() }
        }
    }

    private data class AudioMetadata(
        val durationMs: Long = 0,
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val mimeType: String? = null,
    )

    companion object {
        private const val TAG = "TrackRepository"
        const val TEMPORARY_RETENTION_MS = 24 * 60 * 60 * 1000L
        private const val MAX_TRACK_BYTES = 1L shl 30
        private const val MAX_TRACK_DURATION_MS = 30L * 24 * 60 * 60 * 1000
        private const val MAX_METADATA_LENGTH = 256
        private const val MAX_FILENAME_LENGTH = 512
        private const val MAX_MIME_LENGTH = 128
        private val TRACK_ID_PATTERN = Regex("[0-9a-f]{64}")
        private const val LIBRARY_PAGE_SIZE = 60
        private const val LIBRARY_INITIAL_LOAD_SIZE = 120
        private const val LIBRARY_PREFETCH_DISTANCE = 20
        private const val SQLITE_BIND_CHUNK_SIZE = 900
        private const val TEMPORARY_DELETE_BATCH_SIZE = 250
        private const val MIN_FREE_SPACE_BYTES = 32L * 1024L * 1024L
        private val SUPPORTED_AUDIO_EXTENSIONS =
            setOf(
                "mp3",
                "m4a",
                "aac",
                "wav",
                "flac",
                "ogg",
                "opus",
                "amr",
                "3gp",
                "mp4",
            )
    }
}

internal fun TrackEntity.toDescriptor() =
    TrackDescriptor(
        trackId = TrackId(trackId),
        sizeBytes = sizeBytes,
        mimeType =
            AudioMimePolicy.resolve(
                    providerMimeType = mimeType,
                    metadataMimeType = null,
                    fileName = originalFileName,
                )
                .mimeType,
        durationMs = durationMs,
        title = title,
        artist = artist,
        album = album,
        originalFileName = originalFileName,
    )

internal fun TrackDescriptor.toEntity(now: Long) =
    TrackEntity(
        trackId = trackId.value,
        sizeBytes = sizeBytes,
        mimeType = mimeType,
        durationMs = durationMs,
        title = title,
        artist = artist,
        album = album,
        originalFileName = originalFileName,
        searchText =
            normalizeSearchText(
                listOfNotNull(title, artist, album, originalFileName).joinToString(" ")
            ),
        sortTitle = normalizeSearchText(title ?: originalFileName.orEmpty()),
        sortArtist = normalizeSearchText(artist.orEmpty()),
        sortAlbum = normalizeSearchText(album.orEmpty()),
        recentSortAt = now,
        createdAt = now,
        lastPlayedAt = null,
    )
