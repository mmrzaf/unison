package com.darius.unison.library

import androidx.room.withTransaction
import com.darius.unison.model.TrackDescriptor
import com.darius.unison.model.TrackId
import com.darius.unison.storage.PlaylistEntity
import com.darius.unison.storage.PlaylistEntryEntity
import com.darius.unison.storage.PlaylistSummary
import com.darius.unison.storage.UnisonDatabase
import java.util.UUID
import kotlinx.coroutines.flow.Flow

data class PlaylistDetail(
    val playlistId: String,
    val name: String,
    val tracks: List<TrackDescriptor>,
)

data class PlaylistAppendResult(val addedCount: Int, val skippedCount: Int)

class PlaylistRepository(
    private val database: UnisonDatabase,
    private val tracks: TrackRepository,
) {
    val playlists: Flow<List<PlaylistSummary>> = database.playlistDao().observeAll()

    suspend fun create(name: String, trackIds: List<TrackId>): String {
        val normalizedTrackIds = validateTrackIds(trackIds)
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        database.withTransaction {
            database.playlistDao().upsert(PlaylistEntity(id, normalizeName(name), now, now))
            replaceTracksInTransaction(id, normalizedTrackIds, now)
        }
        return id
    }

    suspend fun rename(playlistId: String, name: String) {
        database.withTransaction {
            val dao = database.playlistDao()
            val current = dao.get(playlistId) ?: return@withTransaction
            dao.upsert(
                current.copy(
                    name = normalizeName(name, current.name),
                    updatedAt = System.currentTimeMillis(),
                )
            )
        }
    }

    suspend fun replaceTracks(playlistId: String, trackIds: List<TrackId>) {
        val normalizedTrackIds = validateTrackIds(trackIds)
        database.withTransaction {
            checkNotNull(database.playlistDao().get(playlistId)) { "Playlist does not exist" }
            replaceTracksInTransaction(playlistId, normalizedTrackIds, System.currentTimeMillis())
        }
    }

    suspend fun appendTracks(playlistId: String, trackIds: List<TrackId>): PlaylistAppendResult {
        if (trackIds.isEmpty()) return PlaylistAppendResult(0, 0)
        val dao = database.playlistDao()
        return database.withTransaction {
            val playlist = checkNotNull(dao.get(playlistId)) { "Playlist does not exist" }
            val existingIds = dao.entries(playlistId).mapTo(hashSetOf()) { it.trackId }
            val newIds =
                trackIds
                    .asSequence()
                    .map(TrackId::value)
                    .distinct()
                    .filterNot(existingIds::contains)
                    .toList()
            if (newIds.isEmpty()) {
                return@withTransaction PlaylistAppendResult(0, trackIds.size)
            }
            val startPosition = dao.entryCount(playlistId)
            require(startPosition + newIds.size <= MAX_PLAYLIST_TRACKS) {
                "A playlist can contain at most $MAX_PLAYLIST_TRACKS tracks"
            }
            tracks.keepMany(newIds.map(::TrackId))
            dao.insertEntries(
                newIds.mapIndexed { index, trackId ->
                    PlaylistEntryEntity(
                        entryId = UUID.randomUUID().toString(),
                        playlistId = playlistId,
                        trackId = trackId,
                        position = startPosition + index,
                    )
                }
            )
            dao.upsert(playlist.copy(updatedAt = System.currentTimeMillis()))
            PlaylistAppendResult(
                addedCount = newIds.size,
                skippedCount = trackIds.size - newIds.size,
            )
        }
    }

    suspend fun moveTrack(playlistId: String, fromIndex: Int, toIndex: Int) {
        if (fromIndex == toIndex) return
        val dao = database.playlistDao()
        database.withTransaction {
            val playlist = checkNotNull(dao.get(playlistId)) { "Playlist does not exist" }
            val entries = dao.entries(playlistId)
            require(fromIndex in entries.indices && toIndex in entries.indices) {
                "Invalid playlist position"
            }
            val reordered = entries.toMutableList()
            val moved = reordered.removeAt(fromIndex)
            reordered.add(toIndex, moved)
            val affectedStart = minOf(fromIndex, toIndex)
            val affectedEnd = maxOf(fromIndex, toIndex)
            val affected = reordered.subList(affectedStart, affectedEnd + 1)

            // Park every affected row at a unique negative position before assigning final
            // positions. This keeps the (playlistId, position) unique index valid for the entire
            // transaction, including long-distance moves in either direction.
            affected.forEachIndexed { index, entry ->
                dao.updateEntryPosition(entry.entryId, PARKED_POSITION_BASE + index)
            }
            affected.forEachIndexed { index, entry ->
                dao.updateEntryPosition(entry.entryId, affectedStart + index)
            }
            dao.upsert(playlist.copy(updatedAt = System.currentTimeMillis()))
        }
    }

    suspend fun removeTracksAt(playlistId: String, indices: Collection<Int>) {
        if (indices.isEmpty()) return
        val dao = database.playlistDao()
        database.withTransaction {
            val playlist = checkNotNull(dao.get(playlistId)) { "Playlist does not exist" }
            val count = dao.entryCount(playlistId)
            val normalized = indices.asSequence().distinct().sortedDescending().toList()
            require(normalized.all { it in 0 until count }) { "Invalid playlist position" }
            normalized.forEach { position ->
                dao.deleteEntryAt(playlistId, position)
                dao.parkEntriesAfterRemoval(playlistId, position)
                dao.restoreEntriesAfterRemoval(playlistId)
            }
            dao.upsert(playlist.copy(updatedAt = System.currentTimeMillis()))
        }
    }

    private suspend fun replaceTracksInTransaction(
        playlistId: String,
        trackIds: List<TrackId>,
        updatedAt: Long,
    ) {
        tracks.keepMany(trackIds)
        database
            .playlistDao()
            .replaceEntries(
                playlistId,
                trackIds.mapIndexed { index, id ->
                    PlaylistEntryEntity(UUID.randomUUID().toString(), playlistId, id.value, index)
                },
            )
        val playlist =
            checkNotNull(database.playlistDao().get(playlistId)) { "Playlist does not exist" }
        database.playlistDao().upsert(playlist.copy(updatedAt = updatedAt))
    }

    private fun validateTrackIds(trackIds: List<TrackId>): List<TrackId> {
        val distinct = trackIds.distinct()
        require(distinct.size <= MAX_PLAYLIST_TRACKS) {
            "A playlist can contain at most $MAX_PLAYLIST_TRACKS tracks"
        }
        return distinct
    }

    private fun normalizeName(name: String, fallback: String = "Playlist"): String =
        name
            .filterNot { it.isISOControl() }
            .trim()
            .take(MAX_PLAYLIST_NAME_LENGTH)
            .ifBlank { fallback.take(MAX_PLAYLIST_NAME_LENGTH) }

    suspend fun get(playlistId: String): PlaylistDetail? {
        val entity = database.playlistDao().get(playlistId) ?: return null
        val entries = database.playlistDao().entries(playlistId)
        val descriptorsById =
            tracks.getMany(entries.map { TrackId(it.trackId) }).associateBy { it.trackId }
        return PlaylistDetail(
            entity.playlistId,
            entity.name,
            entries.mapNotNull { descriptorsById[TrackId(it.trackId)] },
        )
    }

    suspend fun delete(playlistId: String) = database.playlistDao().delete(playlistId)

    private companion object {
        const val MAX_PLAYLIST_TRACKS = 10_000
        const val MAX_PLAYLIST_NAME_LENGTH = 128
        const val PARKED_POSITION_BASE = -20_000
    }
}
