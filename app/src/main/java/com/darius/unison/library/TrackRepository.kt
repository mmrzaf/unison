package com.darius.unison.library

import android.content.ContentResolver
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import androidx.core.net.toUri
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.map as mapPaging
import androidx.room.withTransaction
import com.darius.unison.model.RetentionPolicy
import com.darius.unison.model.TrackDescriptor
import com.darius.unison.model.TrackId
import com.darius.unison.room.port.PlaybackSource
import com.darius.unison.room.port.TrackStore
import com.darius.unison.room.port.UploadSource
import com.darius.unison.storage.ManagedFileLeaseReason
import com.darius.unison.storage.ManagedFileStore
import com.darius.unison.storage.TRACK_SOURCE_LINKED
import com.darius.unison.storage.TRACK_SOURCE_MANAGED
import com.darius.unison.storage.TrackEntity
import com.darius.unison.storage.TrackSourceEntity
import com.darius.unison.storage.TrackSourceMutationGate
import com.darius.unison.storage.UnisonDatabase
import com.darius.unison.util.AudioMimePolicy
import com.darius.unison.util.DiagnosticCategory
import com.darius.unison.util.DiagnosticLog
import java.io.File
import java.io.InputStream
import java.util.Locale
import kotlinx.coroutines.CancellationException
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

/** How an import call left a track stored. */
enum class ImportStorage {
    /** Read in place from the user's document provider. */
    LINKED,

    /** Copied into app-owned storage because the document cannot or should not be linked. */
    COPIED,

    /** Copied because the persisted-grant budget for linked documents is used up. */
    COPIED_LINK_LIMIT,
}

data class ImportedTrack(
    val descriptor: TrackDescriptor,
    val created: Boolean,
    val storage: ImportStorage,
)

class TrackRepository
internal constructor(
    private val context: Context,
    private val database: UnisonDatabase,
    private val fileStore: ManagedFileStore,
    private val log: DiagnosticLog,
    availableStorageBytes: (() -> Long)? = null,
    private val sourceMutations: TrackSourceMutationGate = TrackSourceMutationGate(),
    private val persistedGrants: PersistedUriPermissionManager =
        PersistedUriPermissionManager(ContentResolverGrantStore(context.contentResolver)),
    private val maxLinkedGrants: Int = MAX_LINKED_GRANTS,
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

    val linkedTrackIds: Flow<Set<TrackId>> =
        database.trackSourceDao().observeLinkedTrackIds().map { ids ->
            ids.mapTo(linkedSetOf(), ::TrackId)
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
            val linked = database.trackSourceDao().linkedSourceForTrack(trackId.value)
            if (linked != null) return@withContext isLinkedSourceValid(linked)
            val expectedSize = database.trackDao().get(trackId.value)?.sizeBytes
            verifiedManagedFile(trackId, expectedSize) != null
        }

    override suspend fun requirePlaybackSource(trackId: TrackId): PlaybackSource? =
        withContext(Dispatchers.IO) {
            linkedPlaybackSource(trackId) ?: super.requirePlaybackSource(trackId)
        }

    override suspend fun linkedPlaybackSource(trackId: TrackId): PlaybackSource? =
        withContext(Dispatchers.IO) {
            val linked =
                database.trackSourceDao().linkedSourceForTrack(trackId.value)
                    ?: return@withContext null
            if (!isLinkedSourceValid(linked)) return@withContext null
            val uri = linked.uri ?: return@withContext null
            val size = linked.documentSizeBytes ?: return@withContext null
            PlaybackSource(uri, size)
        }

    override suspend fun openUploadSource(
        trackId: TrackId,
        reason: ManagedFileLeaseReason,
    ): UploadSource? =
        withContext(Dispatchers.IO) {
            val linked = database.trackSourceDao().linkedSourceForTrack(trackId.value)
            if (linked == null) return@withContext super.openUploadSource(trackId, reason)
            if (!isLinkedSourceValid(linked)) return@withContext null
            val uri = linked.uri?.toUri() ?: return@withContext null
            val size = linked.documentSizeBytes ?: return@withContext null
            LinkedUploadSource(context.contentResolver, uri, size)
        }

    suspend fun linkedGrantUris(): Set<String> = database.trackSourceDao().linkedGrantUris().toSet()

    /** Releases persisted grants that no active linked track references. */
    suspend fun reconcileLinkedGrants() {
        persistedGrants.reconcile { database.trackSourceDao().linkedGrantUris().toSet() }
    }

    /**
     * Returns linked tracks whose document is missing or no longer matches its recorded identity.
     */
    suspend fun validateLinkedSources(): Set<TrackId> =
        withContext(Dispatchers.IO) {
            val grantKeys = persistedGrants.persistedReadGrantKeys()
            database
                .trackSourceDao()
                .linkedSources()
                .filterNot { source -> isLinkedSourceValid(source, grantKeys) }
                .mapTo(linkedSetOf()) { source -> TrackId(source.trackId) }
        }

    /**
     * Replaces a linked document after the user picks the same bytes from a new URI. The content
     * hash must still match the track id; a different file is rejected instead of becoming a second
     * source.
     */
    suspend fun repickLinkedSource(trackId: TrackId, uri: Uri): TrackDescriptor =
        withContext(Dispatchers.IO) {
            val source =
                database.trackSourceDao().linkedSourceForTrack(trackId.value)
                    ?: error("Only linked songs can be located again")
            val entity =
                database.trackDao().get(trackId.value)
                    ?: error("This song is no longer in the library")
            val link =
                when (val preparation = prepareLinkedBase(uri)) {
                    is LinkPreparation.Ready -> preparation.base
                    is LinkPreparation.Ineligible ->
                        error(
                            if (preparation.reason == LinkIneligibility.GRANT_LIMIT) {
                                "Unison is already remembering as many files as Android allows"
                            } else {
                                "Choose a local audio file that can stay linked"
                            }
                        )
                }
            try {
                if (link.trackId != trackId || link.sizeBytes != entity.sizeBytes) {
                    error("Choose the same audio file to restore this song")
                }
                registerLinkedDocument(
                    descriptor = entity.toDescriptor(),
                    uri = link.uri,
                    grantUri = link.grantUri,
                    sizeBytes = link.sizeBytes,
                    lastModified = link.lastModified,
                    retentionPolicy =
                        retentionPolicyOrNull(source.retentionPolicy)
                            ?: RetentionPolicy.KEEP_IN_LIBRARY,
                )
                entity.toDescriptor()
            } finally {
                finishGrantReference(link.grantUri.toString())
            }
        }

    /** Copies a linked document into app-owned storage, replacing its linked source. */
    suspend fun copyLinkedToManaged(trackId: TrackId): TrackDescriptor =
        withContext(Dispatchers.IO) {
            val linked =
                database.trackSourceDao().linkedSourceForTrack(trackId.value)
                    ?: error("This song is not linked to a local file")
            if (!isLinkedSourceValid(linked)) error("The linked file has moved or changed")
            val entity =
                database.trackDao().get(trackId.value)
                    ?: error("This song is no longer in the library")
            val uri = linked.uri?.toUri() ?: error("The linked file is unavailable")
            val result =
                copyWithStorageBudget(context.contentResolver, uri) { input, copyLimit ->
                    fileStore.copyAndHashWithLease(
                        input = input,
                        maxBytes = copyLimit,
                        reason = ManagedFileLeaseReason.REFERENCE_PUBLICATION,
                    )
                } ?: error("Unable to open the linked file")
            try {
                if (result.trackId != trackId || result.sizeBytes != entity.sizeBytes) {
                    error("The linked file changed while it was being copied")
                }
                val descriptor = entity.toDescriptor()
                registerManagedFile(descriptor, RetentionPolicy.KEEP_IN_LIBRARY)
                descriptor
            } finally {
                result.lease.close()
            }
        }

    /** Removes a song from the library, releasing its linked grant when it is no longer used. */
    suspend fun removeTrack(trackId: TrackId) {
        withContext(Dispatchers.IO) {
            sourceMutations.withTrack(trackId) {
                var deleteManagedBytes = false
                val grantsToRelease = mutableListOf<String?>()
                database.withTransaction {
                    val sourceDao = database.trackSourceDao()
                    val sources = sourceDao.getForTrack(trackId.value)
                    deleteManagedBytes = sources.any { it.sourceType == TRACK_SOURCE_MANAGED }
                    sources
                        .filter { it.sourceType == TRACK_SOURCE_LINKED }
                        .mapTo(grantsToRelease) { it.grantUri }
                    sourceDao.deleteForTrack(trackId.value)
                    database.trackDao().delete(trackId.value)
                }
                if (deleteManagedBytes) fileStore.requestDelete(trackId)
                grantsToRelease.forEach { grant -> releaseGrantIfUnused(grant) }
            }
        }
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
        registerManagedFileInternal(descriptor, retentionPolicy, skipIfExistingValid = false)
    }

    private suspend fun registerManagedFileInternal(
        descriptor: TrackDescriptor,
        retentionPolicy: RetentionPolicy,
        skipIfExistingValid: Boolean,
    ): Boolean {
        val normalized = normalizeDescriptor(descriptor)
        return sourceMutations.withTrack(normalized.trackId) {
            if (skipIfExistingValid) {
                val existingSources =
                    database.trackSourceDao().getForTrack(normalized.trackId.value)
                val existing = existingSources.firstOrNull()
                if (existing != null && isStoredSourceValid(existing, normalized.sizeBytes)) {
                    if (existing.sourceType == TRACK_SOURCE_LINKED) {
                        // The duplicate import created an unreferenced managed copy; discard it.
                        fileStore.requestDelete(normalized.trackId)
                    }
                    keepIfRequested(normalized.trackId, retentionPolicy)
                    return@withTrack false
                }
            }
            val publicationLease =
                fileStore.acquireLease(
                    normalized.trackId,
                    ManagedFileLeaseReason.REFERENCE_PUBLICATION,
                )
            try {
                check(fileStore.hasVerified(normalized.trackId, normalized.sizeBytes)) {
                    "Managed audio is missing or incomplete"
                }
                val now = System.currentTimeMillis()
                var created = false
                val grantsToRelease = mutableListOf<String?>()
                database.withTransaction {
                    val sourceDao = database.trackSourceDao()
                    created = database.trackDao().get(normalized.trackId.value) == null
                    upsertTrack(normalized, now)
                    val sourceId = "managed:${normalized.trackId.value}"
                    val existing = sourceDao.get(sourceId)
                    val effectiveRetention =
                        strongerRetention(
                            existing?.retentionPolicy?.let(::retentionPolicyOrNull),
                            retentionPolicy,
                        )
                    val linked = sourceDao.linkedSourceForTrack(normalized.trackId.value)
                    if (linked != null) {
                        grantsToRelease += linked.grantUri
                        sourceDao.delete(linked)
                    }
                    sourceDao.upsert(
                        TrackSourceEntity(
                            sourceId = sourceId,
                            trackId = normalized.trackId.value,
                            sourceType = TRACK_SOURCE_MANAGED,
                            uri = null,
                            grantUri = null,
                            documentSizeBytes = null,
                            documentLastModified = null,
                            retentionPolicy = effectiveRetention.name,
                            verified = true,
                            lastVerifiedAt = now,
                            expiresAt = effectiveRetention.expiryFrom(now),
                        )
                    )
                }
                grantsToRelease.forEach { grant -> releaseGrantIfUnused(grant) }
                fileStore.cancelPendingDelete(normalized.trackId)
                check(database.trackSourceDao().countForTrack(normalized.trackId.value) > 0) {
                    fileStore.requestDelete(normalized.trackId)
                    "Managed registration was superseded by deletion"
                }
                created
            } finally {
                publicationLease.close()
            }
        }
    }

    private suspend fun isStoredSourceValid(
        source: TrackSourceEntity,
        expectedSize: Long,
    ): Boolean =
        when (source.sourceType) {
            TRACK_SOURCE_LINKED -> isLinkedSourceValid(source)
            TRACK_SOURCE_MANAGED -> fileStore.hasVerified(TrackId(source.trackId), expectedSize)
            else -> false
        }

    /**
     * Imports audio into Unison. Eligible local documents picked by the user become linked sources;
     * share-intent audio, cloud/virtual documents and non-persistable documents are copied into
     * app-owned storage. There is never a source fallback chain or copy-on-read. Duplicate track
     * ids keep their existing valid source and are reported as skipped, but adding a temporary song
     * to the library still keeps it.
     */
    suspend fun importUri(
        uri: Uri,
        retentionPolicy: RetentionPolicy = RetentionPolicy.KEEP_IN_LIBRARY,
        allowLinked: Boolean = true,
        grantHint: Uri? = null,
    ): TrackDescriptor =
        importUriWithStatus(uri, retentionPolicy, allowLinked, grantHint).descriptor

    suspend fun importUriWithStatus(
        uri: Uri,
        retentionPolicy: RetentionPolicy = RetentionPolicy.KEEP_IN_LIBRARY,
        allowLinked: Boolean = true,
        grantHint: Uri? = null,
    ): ImportedTrack =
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

            var copiedStorage = ImportStorage.COPIED
            if (allowLinked && uri.scheme == ContentResolver.SCHEME_CONTENT) {
                when (val preparation = prepareLinkedBase(uri, grantHint)) {
                    is LinkPreparation.Ready -> {
                        val base = preparation.base
                        try {
                            val descriptor =
                                normalizeDescriptor(
                                    TrackDescriptor(
                                        trackId = base.trackId,
                                        sizeBytes = base.sizeBytes,
                                        mimeType = mimeResolution.mimeType,
                                        durationMs = metadata.durationMs,
                                        title = metadata.title,
                                        artist = metadata.artist,
                                        album = metadata.album,
                                        originalFileName = name,
                                    )
                                )
                            val existing =
                                database
                                    .trackSourceDao()
                                    .getForTrack(descriptor.trackId.value)
                                    .firstOrNull()
                            if (
                                existing != null &&
                                    existing.sourceType == TRACK_SOURCE_LINKED &&
                                    isStoredSourceValid(existing, descriptor.sizeBytes)
                            ) {
                                keepIfRequested(descriptor.trackId, retentionPolicy)
                                return@withContext ImportedTrack(
                                    descriptor,
                                    created = false,
                                    storage = ImportStorage.LINKED,
                                )
                            }
                            val created =
                                registerLinkedDocument(
                                    descriptor,
                                    base.uri,
                                    base.grantUri,
                                    base.sizeBytes,
                                    base.lastModified,
                                    retentionPolicy,
                                )
                            return@withContext ImportedTrack(
                                descriptor,
                                created,
                                ImportStorage.LINKED,
                            )
                        } finally {
                            finishGrantReference(base.grantUri.toString())
                        }
                    }
                    is LinkPreparation.Ineligible -> {
                        logLinkIneligible(preparation.reason)
                        if (preparation.reason == LinkIneligibility.GRANT_LIMIT) {
                            copiedStorage = ImportStorage.COPIED_LINK_LIMIT
                        }
                    }
                }
            }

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
                val created =
                    registerManagedFileInternal(
                        descriptor,
                        retentionPolicy,
                        skipIfExistingValid = true,
                    )
                ImportedTrack(descriptor, created, copiedStorage)
            } finally {
                result.lease.close()
            }
        }

    private suspend fun keepIfRequested(trackId: TrackId, requested: RetentionPolicy) {
        if (requested == RetentionPolicy.KEEP_IN_LIBRARY) keep(trackId)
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
            .extendTemporary(trackId.value, System.currentTimeMillis() + TEMPORARY_RETENTION_MS)
    }

    suspend fun deleteTemporary(trackId: TrackId) {
        withContext(Dispatchers.IO) {
            sourceMutations.withTrack(trackId) { deleteTemporarySources(trackId) }
        }
    }

    private suspend fun deleteTemporarySources(trackId: TrackId) {
        var deleteManagedBytes = false
        val linkedGrantsToRelease = mutableListOf<String?>()
        database.withTransaction {
            val sourceDao = database.trackSourceDao()
            val temporary =
                sourceDao.getForTrack(trackId.value).filter {
                    it.retentionPolicy == RetentionPolicy.TEMPORARY_24_HOURS.name
                }
            for (source in temporary) {
                if (source.sourceType == TRACK_SOURCE_LINKED)
                    linkedGrantsToRelease += source.grantUri
                sourceDao.delete(source)
            }
            deleteManagedBytes = sourceDao.countForTrack(trackId.value) == 0
            if (deleteManagedBytes) database.trackDao().delete(trackId.value)
        }
        if (deleteManagedBytes) fileStore.requestDelete(trackId)
        linkedGrantsToRelease.forEach { grant -> releaseGrantIfUnused(grant) }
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

    /**
     * Returns the verified managed file, or retracts a published source whose bytes are gone. A
     * track that was never published here is only absent: the room probes those constantly, and
     * their partial download must survive so an interrupted transfer can resume.
     */
    private suspend fun verifiedManagedFile(trackId: TrackId, expectedSize: Long?): File? =
        sourceMutations.withTrack(trackId) {
            val file = fileStore.finalFile(trackId)
            if (fileStore.hasVerified(trackId, expectedSize)) return@withTrack file
            var deleteManagedBytes = false
            database.withTransaction {
                val trackSourceDao = database.trackSourceDao()
                val published =
                    trackSourceDao.get("managed:${trackId.value}") ?: return@withTransaction
                trackSourceDao.delete(published)
                deleteManagedBytes = trackSourceDao.countForTrack(trackId.value) == 0
                if (deleteManagedBytes) database.trackDao().delete(trackId.value)
            }
            if (deleteManagedBytes) fileStore.requestDelete(trackId)
            null
        }

    private data class LinkedBase(
        val uri: Uri,
        val grantUri: Uri,
        val trackId: TrackId,
        val sizeBytes: Long,
        val lastModified: Long,
    )

    private data class LinkedDocumentMetadata(val sizeBytes: Long, val lastModified: Long)

    private data class ProviderDocumentMetadata(
        val sizeBytes: Long?,
        val lastModified: Long?,
        val virtual: Boolean,
    )

    private enum class LinkIneligibility(val diagnosticReason: String) {
        NOT_LINKABLE("metadata_or_seek"),
        GRANT_LIMIT("grant_limit"),
        GRANT_UNAVAILABLE("grant_unavailable"),
        UNREADABLE("unreadable"),
        CHANGED_WHILE_READING("size_changed"),
    }

    private sealed interface LinkPreparation {
        /** Holds one grant-ledger reference; the caller must finish it after publication. */
        data class Ready(val base: LinkedBase) : LinkPreparation

        data class Ineligible(val reason: LinkIneligibility) : LinkPreparation
    }

    /**
     * Shared eligibility path: local non-virtual document, size/modification metadata, seekable
     * descriptor, persisted read grant within the cap, and content hash computed without copying.
     */
    private suspend fun prepareLinkedBase(uri: Uri, grantHint: Uri? = null): LinkPreparation {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
            return LinkPreparation.Ineligible(LinkIneligibility.NOT_LINKABLE)
        }
        val document =
            queryLinkedDocumentMetadata(uri, proveSeekable = true)
                ?: return LinkPreparation.Ineligible(LinkIneligibility.NOT_LINKABLE)
        val grantUri = grantHint ?: uri
        val grantKey = grantUri.toString()
        val dao = database.trackSourceDao()
        var limitReached = false
        val admitted =
            persistedGrants.acquireReadGrant(uri = grantUri, grantKey = grantKey) { activeGrants ->
                val allowed =
                    LinkedGrantPolicy.allows(
                        grantKey = grantKey,
                        existingGrants = dao.linkedGrantUris().toSet(),
                        activeGrants = activeGrants,
                        maxGrants = maxLinkedGrants,
                    )
                limitReached = !allowed
                allowed
            }
        if (!admitted) {
            return LinkPreparation.Ineligible(
                if (limitReached) LinkIneligibility.GRANT_LIMIT
                else LinkIneligibility.GRANT_UNAVAILABLE
            )
        }
        var transferred = false
        try {
            val hashed =
                context.contentResolver.openInputStream(uri)?.use { input ->
                    try {
                        fileStore.hash(input, MAX_TRACK_BYTES)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                } ?: return LinkPreparation.Ineligible(LinkIneligibility.UNREADABLE)
            if (hashed.sizeBytes != document.sizeBytes) {
                return LinkPreparation.Ineligible(LinkIneligibility.CHANGED_WHILE_READING)
            }
            transferred = true
            return LinkPreparation.Ready(
                LinkedBase(
                    uri = uri,
                    grantUri = grantUri,
                    trackId = hashed.trackId,
                    sizeBytes = hashed.sizeBytes,
                    lastModified = document.lastModified,
                )
            )
        } finally {
            if (!transferred) finishGrantReference(grantKey)
        }
    }

    private fun logLinkIneligible(reason: LinkIneligibility) {
        log.debug(
            TAG,
            DiagnosticCategory.STORAGE,
            if (reason == LinkIneligibility.GRANT_LIMIT) "storage.track.link_cap_reached"
            else "storage.track.link_ineligible",
            attributes = mapOf("reason" to reason.diagnosticReason),
        )
    }

    private suspend fun registerLinkedDocument(
        descriptor: TrackDescriptor,
        uri: Uri,
        grantUri: Uri,
        sizeBytes: Long,
        lastModified: Long,
        retentionPolicy: RetentionPolicy,
    ): Boolean =
        sourceMutations.withTrack(descriptor.trackId) {
            var removeManagedBytes = false
            var created = false
            val grantsToRelease = mutableListOf<String?>()
            val now = System.currentTimeMillis()
            database.withTransaction {
                val sourceDao = database.trackSourceDao()
                created = database.trackDao().get(descriptor.trackId.value) == null
                upsertTrack(descriptor, now)
                val existing = sourceDao.getForTrack(descriptor.trackId.value)
                existing.forEach { source ->
                    if (source.sourceType == TRACK_SOURCE_MANAGED) removeManagedBytes = true
                    if (
                        source.sourceType == TRACK_SOURCE_LINKED &&
                            source.grantUri != grantUri.toString()
                    ) {
                        grantsToRelease += source.grantUri
                    }
                    sourceDao.delete(source)
                }
                val sourceId = "linked:${descriptor.trackId.value}"
                val existingRetention =
                    existing
                        .mapNotNull { source -> retentionPolicyOrNull(source.retentionPolicy) }
                        .reduceOrNull { left, right -> strongerRetention(left, right) }
                val effectiveRetention = strongerRetention(existingRetention, retentionPolicy)
                sourceDao.upsert(
                    TrackSourceEntity(
                        sourceId = sourceId,
                        trackId = descriptor.trackId.value,
                        sourceType = TRACK_SOURCE_LINKED,
                        uri = uri.toString(),
                        grantUri = grantUri.toString(),
                        documentSizeBytes = sizeBytes,
                        documentLastModified = lastModified,
                        retentionPolicy = effectiveRetention.name,
                        verified = true,
                        lastVerifiedAt = now,
                        expiresAt = effectiveRetention.expiryFrom(now),
                    )
                )
            }
            if (removeManagedBytes) fileStore.requestDelete(descriptor.trackId)
            grantsToRelease.forEach { grant -> releaseGrantIfUnused(grant) }
            created
        }

    /**
     * Reads the document identity recorded for a linked source. Linking proves the descriptor is
     * seekable ([proveSeekable]); later validation trusts the provider columns and opens the
     * document only when the provider omits size or modification time, so checking a large library
     * never makes a cloud-backed provider fetch every file.
     */
    private fun queryLinkedDocumentMetadata(
        uri: Uri,
        proveSeekable: Boolean,
    ): LinkedDocumentMetadata? {
        val provider = queryProviderDocumentMetadata(uri) ?: return null
        if (provider.virtual) return null
        val providerSize = provider.sizeBytes?.takeIf { it in 1..MAX_TRACK_BYTES }
        val providerModified = provider.lastModified?.takeIf { it > 0L }
        val stat =
            if (proveSeekable || providerSize == null || providerModified == null) {
                statSeekableDocument(uri) ?: return null
            } else {
                null
            }
        val size = providerSize ?: stat?.sizeBytes ?: return null
        val modified = providerModified ?: stat?.lastModified ?: return null
        if (size !in 1..MAX_TRACK_BYTES || modified <= 0L) return null
        return LinkedDocumentMetadata(size, modified)
    }

    private fun queryProviderDocumentMetadata(uri: Uri): ProviderDocumentMetadata? =
        queryProviderDocumentMetadata(uri, null)
            ?: queryProviderDocumentMetadata(
                uri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                    DocumentsContract.Document.COLUMN_FLAGS,
                ),
            )

    private fun queryProviderDocumentMetadata(
        uri: Uri,
        projection: Array<String>?,
    ): ProviderDocumentMetadata? =
        runCatching {
                context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use null
                    val sizeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    val modifiedIndex =
                        cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    val flagsIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
                    val size =
                        if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex)
                        else null
                    val modified =
                        if (modifiedIndex >= 0 && !cursor.isNull(modifiedIndex))
                            cursor.getLong(modifiedIndex)
                        else null
                    val flags =
                        if (flagsIndex >= 0 && !cursor.isNull(flagsIndex)) cursor.getInt(flagsIndex)
                        else 0
                    ProviderDocumentMetadata(
                        sizeBytes = size,
                        lastModified = modified,
                        virtual = flags and DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT != 0,
                    )
                }
            }
            .getOrNull()

    /**
     * Proves the document has a seekable descriptor and supplies size/modification metadata when
     * the provider omits the optional document columns.
     */
    private fun statSeekableDocument(uri: Uri): LinkedDocumentMetadata? =
        runCatching {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
                    Os.lseek(descriptor.fileDescriptor, 0L, OsConstants.SEEK_CUR)
                    val stat = Os.fstat(descriptor.fileDescriptor)
                    LinkedDocumentMetadata(
                        sizeBytes = stat.st_size,
                        lastModified = stat.st_mtime.takeIf { it > 0L }?.times(1_000L) ?: 0L,
                    )
                }
            }
            .getOrNull()

    private suspend fun isLinkedSourceValid(source: TrackSourceEntity): Boolean =
        isLinkedSourceValid(source, persistedGrants.persistedReadGrantKeys())

    private fun isLinkedSourceValid(
        source: TrackSourceEntity,
        persistedGrantKeys: Set<String>,
    ): Boolean {
        val uri = source.uri?.toUri() ?: return false
        if (source.grantUri !in persistedGrantKeys) return false
        val expectedSize = source.documentSizeBytes ?: return false
        val expectedModified = source.documentLastModified ?: return false
        val metadata = queryLinkedDocumentMetadata(uri, proveSeekable = false) ?: return false
        return metadata.sizeBytes == expectedSize && metadata.lastModified == expectedModified
    }

    private suspend fun finishGrantReference(grantKey: String) {
        persistedGrants.releaseReadGrant(grantKey) {
            database.trackSourceDao().countLinkedByGrant(grantKey) > 0
        }
    }

    /** Releases a persisted grant when no active linked track or in-flight import still uses it. */
    suspend fun releaseGrantIfUnused(grantKey: String?) {
        val key = grantKey?.takeIf(String::isNotEmpty) ?: return
        persistedGrants.releaseIfUnused(key) {
            database.trackSourceDao().countLinkedByGrant(key) > 0
        }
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

    /** The document's user-visible file name; provider URIs often end in an opaque id instead. */
    internal fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? =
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

        // Android 11+ keeps at most 512 persisted grants per app and silently evicts the oldest
        // beyond that, which would orphan linked songs. Half the limit leaves room for folder
        // trees and M3U music folders while letting a large multi-file pick stay linked.
        internal const val MAX_LINKED_GRANTS = 256
        private val SUPPORTED_AUDIO_EXTENSIONS =
            setOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "amr", "3gp", "mp4")
    }
}

/** Streams a linked document through a seekable descriptor so resumes never re-read the prefix. */
private class LinkedUploadSource(
    private val resolver: ContentResolver,
    private val uri: Uri,
    override val sizeBytes: Long,
) : UploadSource {
    override fun openInputStream(offset: Long): InputStream {
        val descriptor =
            resolver.openFileDescriptor(uri, "r") ?: error("Linked document is unavailable")
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).also { input ->
            try {
                input.channel.position(offset)
            } catch (error: Exception) {
                input.close()
                throw error
            }
        }
    }

    override fun close() = Unit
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
