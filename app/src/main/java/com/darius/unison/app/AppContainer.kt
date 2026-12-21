package com.darius.unison.app

import android.content.Context
import com.darius.unison.library.ContentResolverGrantStore
import com.darius.unison.library.ImportManager
import com.darius.unison.library.PersistedUriPermissionManager
import com.darius.unison.library.PlaylistRepository
import com.darius.unison.library.TrackRepository
import com.darius.unison.storage.ManagedFileStore
import com.darius.unison.storage.TrackSourceMutationGate
import com.darius.unison.storage.UnisonDatabase
import com.darius.unison.storage.UnisonWorkerFactory

class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext
    val database = UnisonDatabase.create(appContext)
    val fileStore = ManagedFileStore(appContext.filesDir)
    val sourceMutations = TrackSourceMutationGate()
    val diagnostics = androidDiagnosticLog(appContext)
    val settings = UnisonSettings(appContext, diagnostics)
    val roomStore = RoomStore()
    val persistedUriPermissions =
        PersistedUriPermissionManager(ContentResolverGrantStore(appContext.contentResolver))
    val trackRepository =
        TrackRepository(
            appContext,
            database,
            fileStore,
            diagnostics,
            sourceMutations = sourceMutations,
            persistedGrants = persistedUriPermissions,
        )
    val workerFactory =
        UnisonWorkerFactory(
            database,
            fileStore,
            roomActive = { roomStore.structure.value.snapshot != null },
            log = diagnostics,
            sourceMutations = sourceMutations,
            releaseLinkGrant = { grantKey -> trackRepository.releaseGrantIfUnused(grantKey) },
        )
    val roomCommandBus = RoomCommandBus()
    val playlistRepository = PlaylistRepository(database, trackRepository)
    val importManager = ImportManager(appContext, trackRepository, playlistRepository)
}
