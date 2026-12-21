package com.darius.unison.library

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri

/** [UriGrantStore] backed by the system's persisted URI permissions. */
class ContentResolverGrantStore(private val resolver: ContentResolver) : UriGrantStore {
    override fun persistedReadGrantKeys(): Set<String> =
        resolver.persistedUriPermissions
            .asSequence()
            .filter { it.isReadPermission }
            .mapTo(hashSetOf()) { it.uri.toString() }

    override fun persistRead(uri: Uri): Boolean =
        runCatching {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            .isSuccess

    override fun releaseRead(uri: Uri) {
        runCatching {
            resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
