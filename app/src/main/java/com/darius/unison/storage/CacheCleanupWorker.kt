package com.darius.unison.storage

import android.content.Context
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.darius.unison.model.TrackId
import com.darius.unison.util.DiagnosticCategory
import com.darius.unison.util.DiagnosticLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Removes expired temporary sources in bounded batches and never competes with an active room. */
class CacheCleanupWorker(
    appContext: Context,
    params: WorkerParameters,
    private val database: UnisonDatabase,
    private val store: ManagedFileStore,
    private val roomActive: () -> Boolean,
    private val log: DiagnosticLog,
    private val sourceMutations: TrackSourceMutationGate = TrackSourceMutationGate(),
    private val releaseLinkGrant: suspend (String) -> Unit = {},
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result =
        try {
            if (roomActive()) return Result.success()
            val now = System.currentTimeMillis()
            var pendingCleaned = 0
            for (trackId in store.pendingDeleteTrackIds()) {
                if (pendingCleaned >= MAX_PENDING_DELETES_PER_RUN) break
                sourceMutations.withTrack(trackId) {
                    val protected =
                        database.trackSourceDao().countManagedForTrack(trackId.value) > 0
                    if (store.cleanupPendingDelete(trackId, protected = protected)) {
                        pendingCleaned++
                    }
                }
            }
            store.cleanupAbandonedFiles(now - STALE_PARTIAL_AGE_MS, MAX_TEMPORARY_FILES_PER_RUN)
            cleanupLinkedOrphans(database, store, sourceMutations)

            // Cleanup validates metadata (presence and size) only. Cryptographic verification
            // happens at import, transfer completion, and first playback after a change, not in a
            // periodic scan that could make the whole phone feel slow.
            var afterSourceId = ""
            while (true) {
                if (roomActive()) return Result.success()
                val page = database.trackSourceDao().sourcesAfter(afterSourceId, DATABASE_PAGE_SIZE)
                if (page.isEmpty()) break
                afterSourceId = page.last().sourceId
                page.forEach { source -> dropSourceIfFileMissing(source) }
            }

            store
                .storedTrackFiles()
                .asSequence()
                .filter { (_, file) -> file.lastModified() in 1 until now - STALE_PARTIAL_AGE_MS }
                .take(MAX_ORPHAN_FILES_PER_RUN)
                .map { it.key }
                .forEach { trackId ->
                    sourceMutations.withTrack(trackId) {
                        if (
                            database.trackSourceDao().countManagedForTrack(trackId.value) == 0 &&
                                !store.isLeased(trackId)
                        ) {
                            store.delete(trackId)
                        }
                    }
                }

            afterSourceId = ""
            while (true) {
                if (roomActive()) return Result.success()
                val page =
                    database.trackSourceDao().expiredAfter(now, afterSourceId, DATABASE_PAGE_SIZE)
                if (page.isEmpty()) break
                afterSourceId = page.last().sourceId
                page.forEach { candidate -> expireSource(candidate, now) }
            }
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val retry = runAttemptCount < MAX_RETRY_ATTEMPTS
            log.warn(
                TAG,
                DiagnosticCategory.STORAGE,
                "storage.cleanup.failed",
                attributes =
                    mapOf("cleanup.attempt" to runAttemptCount + 1, "cleanup.retry" to retry),
                throwable = error,
            )
            if (retry) Result.retry() else Result.failure()
        }

    private suspend fun dropSourceIfFileMissing(source: TrackSourceEntity) {
        val trackId = TrackId(source.trackId)
        if (source.sourceType == TRACK_SOURCE_LINKED) return
        sourceMutations.withTrack(trackId) {
            if (store.isLeased(trackId)) return@withTrack
            val expectedSize = database.trackDao().get(source.trackId)?.sizeBytes
            if (store.hasStoredFile(trackId, expectedSize)) return@withTrack
            database.withTransaction {
                database.trackSourceDao().get(source.sourceId)?.let {
                    database.trackSourceDao().delete(it)
                }
                if (database.trackSourceDao().countForTrack(source.trackId) == 0) {
                    database.trackDao().delete(source.trackId)
                }
            }
        }
    }

    private suspend fun expireSource(candidate: TrackSourceEntity, now: Long) {
        val trackId = TrackId(candidate.trackId)
        sourceMutations.withTrack(trackId) {
            var deleteManagedBytes = false
            var linkedGrant: String? = null
            database.withTransaction {
                val current =
                    database.trackSourceDao().get(candidate.sourceId) ?: return@withTransaction
                if (current.expiresAt == null || current.expiresAt > now) return@withTransaction
                if (current.sourceType == TRACK_SOURCE_LINKED) linkedGrant = current.grantUri
                database.trackSourceDao().delete(current)
                if (database.trackSourceDao().countForTrack(current.trackId) == 0) {
                    deleteManagedBytes = current.sourceType == TRACK_SOURCE_MANAGED
                    database.trackDao().delete(current.trackId)
                }
            }
            if (deleteManagedBytes) store.requestDelete(trackId)
            linkedGrant?.let { grant -> releaseLinkGrant(grant) }
        }
    }

    companion object {
        private const val TAG = "CacheCleanupWorker"
        private const val STALE_PARTIAL_AGE_MS = 48L * 60 * 60 * 1000
        private const val MAX_RETRY_ATTEMPTS = 3
        private const val DATABASE_PAGE_SIZE = 250
        private const val MAX_ORPHAN_FILES_PER_RUN = 100
        private const val MAX_TEMPORARY_FILES_PER_RUN = 250
        private const val MAX_PENDING_DELETES_PER_RUN = 250

        /**
         * Removes managed files whose track now has only a linked source. Publication holds a lease
         * and the per-track mutation gate, so a recent copy cannot be deleted while it is in use.
         */
        internal suspend fun cleanupLinkedOrphans(
            database: UnisonDatabase,
            store: ManagedFileStore,
            sourceMutations: TrackSourceMutationGate,
            maxFiles: Int = 100,
        ) =
            withContext(Dispatchers.IO) {
                val linkedTrackIds = database.trackSourceDao().linkedTrackIds().toHashSet()
                if (linkedTrackIds.isEmpty()) return@withContext
                var removed = 0
                for ((trackId, _) in store.storedTrackFiles()) {
                    if (removed >= maxFiles) break
                    if (trackId.value !in linkedTrackIds) continue
                    sourceMutations.withTrack(trackId) {
                        if (
                            database.trackSourceDao().countManagedForTrack(trackId.value) == 0 &&
                                !store.isLeased(trackId) &&
                                store.delete(trackId)
                        ) {
                            removed++
                        }
                    }
                }
            }
    }
}
