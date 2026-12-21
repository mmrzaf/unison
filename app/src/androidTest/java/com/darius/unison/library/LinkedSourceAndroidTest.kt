package com.darius.unison.library

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.darius.unison.app.AndroidMonotonicClock
import com.darius.unison.model.RetentionPolicy
import com.darius.unison.storage.ManagedFileStore
import com.darius.unison.storage.TRACK_SOURCE_LINKED
import com.darius.unison.storage.TRACK_SOURCE_MANAGED
import com.darius.unison.storage.UnisonDatabase
import com.darius.unison.util.DiagnosticLog
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Linked-source lifecycle against real Room, a real content provider and real descriptors. Only the
 * platform's persisted-grant table is replaced, because a test cannot obtain a persistable grant
 * without the system picker; real provider/grant behavior stays a physical-device qualification.
 */
@RunWith(AndroidJUnit4::class)
class LinkedSourceAndroidTest {
    private class MemoryGrantStore : UriGrantStore {
        val grants = linkedSetOf<String>()

        @Synchronized override fun persistedReadGrantKeys(): Set<String> = grants.toSet()

        @Synchronized
        override fun persistRead(uri: Uri): Boolean {
            grants += uri.toString()
            return true
        }

        @Synchronized
        override fun releaseRead(uri: Uri) {
            grants -= uri.toString()
        }
    }

    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var database: UnisonDatabase
    private lateinit var fileStore: ManagedFileStore
    private lateinit var log: DiagnosticLog
    private lateinit var grants: MemoryGrantStore
    private lateinit var scenarioPrefix: String

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        root = File(context.filesDir, "linked-test-${UUID.randomUUID()}").apply { mkdirs() }
        database =
            Room.inMemoryDatabaseBuilder(context, UnisonDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        fileStore = ManagedFileStore(root)
        log = DiagnosticLog(File(root, "diagnostics.ndjson"), AndroidMonotonicClock)
        grants = MemoryGrantStore()
        scenarioPrefix = UUID.randomUUID().toString().take(8)
    }

    @After
    fun tearDown() {
        database.close()
        log.close()
        root.deleteRecursively()
    }

    @Test
    fun eligibleDocumentLinksInPlaceWithoutManagedCopy() = runBlocking {
        val repository = repository()
        val uri = document("a")

        val result = repository.importUriWithStatus(uri)

        assertEquals(ImportStorage.LINKED, result.storage)
        assertTrue(result.created)
        val source = database.trackSourceDao().getForTrack(result.descriptor.trackId.value).single()
        assertEquals(TRACK_SOURCE_LINKED, source.sourceType)
        assertEquals(uri.toString(), source.grantUri)
        assertEquals(setOf(uri.toString()), grants.grants)
        assertFalse(fileStore.finalFile(result.descriptor.trackId).exists())
        assertTrue(repository.hasVerifiedSource(result.descriptor.trackId))
    }

    @Test
    fun grantLimitCopiesAndReportsWhyOnlyBeyondTheLimit() = runBlocking {
        val repository = repository(maxLinkedGrants = 2)

        val results = listOf("a", "b", "c").map { repository.importUriWithStatus(document(it)) }

        assertEquals(
            listOf(ImportStorage.LINKED, ImportStorage.LINKED, ImportStorage.COPIED_LINK_LIMIT),
            results.map { it.storage },
        )
        assertEquals(2, grants.grants.size)
        val copied = database.trackSourceDao().getForTrack(results.last().descriptor.trackId.value)
        assertEquals(TRACK_SOURCE_MANAGED, copied.single().sourceType)
    }

    @Test
    fun documentsUnderOneTreeGrantShareASingleGrant() = runBlocking {
        val repository = repository(maxLinkedGrants = 1)
        val tree = document("tree")

        val results =
            listOf("a", "b", "c").map {
                repository.importUriWithStatus(document(it), grantHint = tree)
            }

        assertTrue(results.all { it.storage == ImportStorage.LINKED })
        assertEquals(setOf(tree.toString()), grants.grants)
    }

    @Test
    fun changedDocumentIsUnavailableUntilTheSameFileIsPickedAgain() = runBlocking {
        val repository = repository()
        val uri = document("a")
        val trackId = repository.importUri(uri).trackId

        TestAudioContentProvider.touch(scenario("a"))

        assertEquals(setOf(trackId), repository.validateLinkedSources())
        assertFalse(repository.hasVerifiedSource(trackId))
        assertEquals(null, repository.requirePlaybackSource(trackId))
        repository.repickLinkedSource(trackId, uri)
        assertTrue(repository.validateLinkedSources().isEmpty())
        assertTrue(repository.hasVerifiedSource(trackId))
    }

    @Test
    fun repickRejectsDifferentContent() = runBlocking {
        val repository = repository()
        val trackId = repository.importUri(document("a")).trackId

        val failure = runCatching { repository.repickLinkedSource(trackId, document("different")) }

        assertTrue(failure.isFailure)
        assertEquals(setOf(document("a").toString()), grants.grants)
    }

    @Test
    fun removeReleasesTheGrantOnlyWithTheLastReference() = runBlocking {
        val repository = repository()
        val tree = document("tree")
        val first = repository.importUri(document("a"), grantHint = tree).trackId
        val second = repository.importUri(document("b"), grantHint = tree).trackId

        repository.removeTrack(first)
        assertEquals(setOf(tree.toString()), grants.grants)
        repository.removeTrack(second)

        assertTrue(grants.grants.isEmpty())
    }

    @Test
    fun copyToManagedReplacesTheLinkAndReleasesItsGrant() = runBlocking {
        val repository = repository()
        val trackId = repository.importUri(document("a")).trackId

        repository.copyLinkedToManaged(trackId)

        val source = database.trackSourceDao().getForTrack(trackId.value).single()
        assertEquals(TRACK_SOURCE_MANAGED, source.sourceType)
        assertTrue(fileStore.hasVerified(trackId, TestAudioContentProvider.PAYLOAD_SIZE.toLong()))
        assertTrue(grants.grants.isEmpty())
    }

    @Test
    fun relinkingAManagedTrackConvertsItAndDropsTheCopy() = runBlocking {
        val repository = repository()
        val uri = document("a")
        val copied = repository.importUriWithStatus(uri, allowLinked = false)
        assertEquals(ImportStorage.COPIED, copied.storage)

        val relinked = repository.importUriWithStatus(uri)

        assertEquals(ImportStorage.LINKED, relinked.storage)
        val sources = database.trackSourceDao().getForTrack(copied.descriptor.trackId.value)
        assertEquals(listOf(TRACK_SOURCE_LINKED), sources.map { it.sourceType })
    }

    @Test
    fun reconciliationKeepsReferencedGrantsAndReleasesOrphans() = runBlocking {
        val repository = repository()
        val kept = document("a")
        repository.importUri(kept)
        grants.persistRead(document("orphan"))

        repository.reconcileLinkedGrants()

        assertEquals(setOf(kept.toString()), grants.grants)
    }

    @Test
    fun temporaryLinkedSourceReleasesItsGrantWhenDeleted() = runBlocking {
        val repository = repository()
        val trackId =
            repository.importUri(document("a"), RetentionPolicy.TEMPORARY_24_HOURS).trackId

        repository.deleteTemporary(trackId)

        assertTrue(grants.grants.isEmpty())
        assertTrue(database.trackSourceDao().getForTrack(trackId.value).isEmpty())
    }

    private fun scenario(name: String) = "$scenarioPrefix-$name"

    private fun document(name: String): Uri = TestAudioContentProvider.uri(scenario(name))

    private fun repository(maxLinkedGrants: Int = TrackRepository.MAX_LINKED_GRANTS) =
        TrackRepository(
            context = context,
            database = database,
            fileStore = fileStore,
            log = log,
            availableStorageBytes = { 128L * 1024L * 1024L },
            persistedGrants = PersistedUriPermissionManager(grants),
            maxLinkedGrants = maxLinkedGrants,
        )
}
