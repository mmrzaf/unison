package com.darius.unison.library

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Owns persisted SAF read grants and the in-memory ledger that protects grants used by in-flight
 * operations. All grant mutations are serialized so startup reconciliation, folder scans, linked
 * source publication and background expiry cannot release a grant another operation is taking or
 * publishing.
 */
class PersistedUriPermissionManager(
    private val resolver: ContentResolver,
    private val ledger: UriPermissionLedger = UriPermissionLedger(),
) {
    private val grantMutex = Mutex()

    /**
     * Takes one ledger reference for [grantKey] and ensures [uri] has a persisted read grant.
     * [admit] runs under the grant lock before a new grant is persisted and receives the currently
     * active ledger grants.
     */
    suspend fun acquireReadGrant(
        uri: Uri,
        grantKey: String = uri.toString(),
        admit: suspend (activeGrants: Set<String>) -> Boolean = { true },
    ): Boolean =
        withContext(Dispatchers.IO) {
            grantMutex.withLock {
                ledger.acquire(grantKey)
                try {
                    val admitted = admit(ledger.activeUris())
                    if (!admitted) {
                        ledger.release(grantKey)
                        return@withLock false
                    }
                    if (
                        !hasPersistedReadGrantLocked(grantKey) &&
                            !persistReadGrantLocked(uri, grantKey)
                    ) {
                        ledger.release(grantKey)
                        return@withLock false
                    }
                    true
                } catch (error: Exception) {
                    ledger.release(grantKey)
                    throw error
                }
            }
        }

    suspend fun hasPersistedReadGrant(grantKey: String): Boolean =
        withContext(Dispatchers.IO) { hasPersistedReadGrantLocked(grantKey) }

    suspend fun persistReadPermission(uri: Uri): Boolean =
        withContext(Dispatchers.IO) {
            grantMutex.withLock {
                val key = uri.toString()
                hasPersistedReadGrantLocked(key) || persistReadGrantLocked(uri)
            }
        }

    /** Releases one ledger reference and removes the persisted grant when nothing still uses it. */
    suspend fun releaseReadGrant(grantKey: String, stillReferenced: suspend () -> Boolean) {
        if (!ledger.release(grantKey)) return
        releaseIfUnused(grantKey, stillReferenced)
    }

    /** Removes the persisted grant when no operation or durable reference still uses it. */
    suspend fun releaseIfUnused(grantKey: String, stillReferenced: suspend () -> Boolean) {
        withContext(Dispatchers.IO + NonCancellable) {
            grantMutex.withLock {
                if (ledger.isActive(grantKey) || stillReferenced()) return@withLock
                val uri = runCatching { grantKey.toUri() }.getOrNull() ?: return@withLock
                releaseReadPermissionLocked(uri)
            }
        }
    }

    suspend fun <T> withTemporaryReadPermission(
        uri: Uri,
        keep: suspend (String) -> Boolean = { false },
        block: suspend () -> T,
    ): T {
        val key = uri.toString()
        withContext(Dispatchers.IO) {
            grantMutex.withLock {
                if (ledger.acquire(key) && !hasPersistedReadGrantLocked(key)) {
                    persistReadGrantLocked(uri)
                }
            }
        }
        try {
            return block()
        } finally {
            if (ledger.release(key)) {
                withContext(Dispatchers.IO + NonCancellable) {
                    grantMutex.withLock {
                        if (!ledger.isActive(key) && !keep(key)) {
                            val parsed = runCatching { key.toUri() }.getOrNull()
                            if (parsed != null) releaseReadPermissionLocked(parsed)
                        }
                    }
                }
            }
        }
    }

    /** Releases persisted grants left behind by operations that no longer reference them. */
    suspend fun reconcile(keep: suspend () -> Set<String>) =
        withContext(Dispatchers.IO) {
            grantMutex.withLock {
                val keepUris = keep()
                resolver.persistedUriPermissions
                    .asSequence()
                    .filter {
                        it.isReadPermission &&
                            !ledger.isActive(it.uri.toString()) &&
                            it.uri.toString() !in keepUris
                    }
                    .map { it.uri }
                    .toList()
                    .forEach(::releaseReadPermissionLocked)
            }
        }

    private fun hasPersistedReadGrantLocked(grantKey: String): Boolean =
        resolver.persistedUriPermissions.any { permission ->
            permission.isReadPermission && permission.uri.toString() == grantKey
        }

    private fun persistReadGrantLocked(
        uri: Uri,
        grantKey: String = uri.toString(),
    ): Boolean {
        if (hasPersistedReadGrantLocked(grantKey)) return true
        val taken =
            runCatching {
                    resolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                    true
                }
                .getOrDefault(false)
        return taken && hasPersistedReadGrantLocked(grantKey)
    }

    private fun releaseReadPermissionLocked(uri: Uri) {
        runCatching {
            resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
