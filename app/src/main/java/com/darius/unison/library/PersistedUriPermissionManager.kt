package com.darius.unison.library

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Tracks SAF grants used during one operation and releases orphaned grants at startup. Linked
 * sources keep their grant while a library row references it; operation-scoped folder scans only
 * keep the grant when they publish at least one linked source.
 */
class PersistedUriPermissionManager(
    private val resolver: ContentResolver,
    val ledger: UriPermissionLedger = UriPermissionLedger(),
) {
    suspend fun <T> withTemporaryReadPermission(
        uri: Uri,
        keep: suspend (String) -> Boolean = { false },
        block: suspend () -> T,
    ): T {
        val key = uri.toString()
        val firstOwner = ledger.acquire(key)
        if (firstOwner) {
            runCatching {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        return try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            if (ledger.release(key) && !keep(key)) releaseReadPermission(uri)
        }
    }

    fun persistReadPermission(uri: Uri): Boolean {
        val key = uri.toString()
        if (
            resolver.persistedUriPermissions.any { it.isReadPermission && it.uri.toString() == key }
        ) {
            return true
        }
        return runCatching {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                true
            }
            .getOrDefault(false)
    }

    suspend fun releaseIfUnused(uri: Uri, keepUris: Set<String>) {
        val key = uri.toString()
        if (key in keepUris || ledger.isActive(key)) return
        releaseReadPermission(uri)
    }

    suspend fun releaseAllUnused(keepUris: Set<String> = emptySet()) =
        withContext(Dispatchers.IO) {
            resolver.persistedUriPermissions
                .asSequence()
                .filter {
                    it.isReadPermission &&
                        !ledger.isActive(it.uri.toString()) &&
                        it.uri.toString() !in keepUris
                }
                .map { it.uri }
                .toList()
                .forEach(::releaseReadPermission)
        }

    fun releaseReadPermission(uri: Uri) {
        runCatching {
            resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
