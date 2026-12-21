package com.darius.unison.room.port

import com.darius.unison.model.LocalIdentity
import com.darius.unison.model.RetentionPolicy
import com.darius.unison.model.TrackDescriptor
import com.darius.unison.model.TrackId
import com.darius.unison.storage.ManagedFileLeaseReason
import com.darius.unison.storage.ManagedFileStore
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import kotlinx.coroutines.flow.Flow

/** Durable local identity and the retention default for received tracks. */
interface IdentityStore {
    val retentionPolicy: Flow<RetentionPolicy>

    suspend fun ensureIdentity(): LocalIdentity

    suspend fun rotateIdentity(): LocalIdentity

    suspend fun saveDisplayName(name: String)
}

/** A player-ready local source: a managed file URI or a persisted linked document URI. */
data class PlaybackSource(val uri: String, val sizeBytes: Long)

fun managedPlaybackSource(file: File): PlaybackSource =
    PlaybackSource(file.toURI().toString(), file.length())

/** One opened upload source. The caller must close it to release the managed-file lease. */
interface UploadSource : AutoCloseable {
    val sizeBytes: Long

    fun openInputStream(offset: Long): InputStream
}

private class ManagedUploadSource(
    private val file: File,
    private val lease: ManagedFileStore.LeasedManagedFile,
) : UploadSource {
    override val sizeBytes: Long = file.length()

    override fun openInputStream(offset: Long): InputStream =
        FileInputStream(file).also { it.channel.position(offset) }

    override fun close() = lease.lease.close()
}

/** The verified local library as the room sees it. */
interface TrackStore {
    suspend fun getMany(trackIds: List<TrackId>): List<TrackDescriptor>

    suspend fun requireReadableFile(trackId: TrackId): File?

    suspend fun requireReadableFileWithLease(
        trackId: TrackId,
        reason: ManagedFileLeaseReason,
    ): ManagedFileStore.LeasedManagedFile?

    suspend fun requirePlaybackSource(trackId: TrackId): PlaybackSource? =
        requireReadableFile(trackId)?.let { PlaybackSource(it.toURI().toString(), it.length()) }

    /** The verified linked document source, when this track is linked and still valid. */
    suspend fun linkedPlaybackSource(trackId: TrackId): PlaybackSource? = null

    suspend fun openUploadSource(trackId: TrackId, reason: ManagedFileLeaseReason): UploadSource? {
        val leased = requireReadableFileWithLease(trackId, reason) ?: return null
        return ManagedUploadSource(leased.file, leased)
    }

    suspend fun registerManagedFile(descriptor: TrackDescriptor, retentionPolicy: RetentionPolicy)

    suspend fun hasVerifiedSource(trackId: TrackId): Boolean

    suspend fun touchTemporary(trackId: TrackId)

    suspend fun markPlayed(trackId: TrackId)
}
