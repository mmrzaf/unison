package com.darius.unison.library

import com.darius.unison.model.TrackDescriptor
import com.darius.unison.model.TrackId
import org.junit.Assert.assertEquals
import org.junit.Test

class ImportSummaryTest {
    private fun track(id: Char, created: Boolean, storage: ImportStorage) =
        ImportedTrack(
            TrackDescriptor(
                trackId = TrackId(id.toString().repeat(64)),
                sizeBytes = 1,
                mimeType = "audio/mpeg",
                durationMs = 0,
                title = null,
                artist = null,
                album = null,
                originalFileName = null,
            ),
            created,
            storage,
        )

    @Test
    fun countsOnlyTracksThisImportAdded() {
        val summary =
            ImportSummary.of(
                listOf(
                    track('a', true, ImportStorage.LINKED),
                    track('b', true, ImportStorage.COPIED),
                    track('c', true, ImportStorage.COPIED_LINK_LIMIT),
                    track('d', false, ImportStorage.COPIED),
                )
            )

        assertEquals(1, summary.count(ImportStorage.LINKED))
        assertEquals(1, summary.count(ImportStorage.COPIED))
        assertEquals(1, summary.count(ImportStorage.COPIED_LINK_LIMIT))
        assertEquals(1, summary.skippedCount)
        assertEquals(4, summary.tracks.size)
    }

    @Test
    fun repeatedContentCountsOnceAndKeepsTheCreatingOutcome() {
        val summary =
            ImportSummary.of(
                listOf(
                    track('a', false, ImportStorage.LINKED),
                    track('a', true, ImportStorage.LINKED),
                    track('a', false, ImportStorage.LINKED),
                )
            )

        assertEquals(1, summary.tracks.size)
        assertEquals(2, summary.skippedCount)
        assertEquals(1, summary.count(ImportStorage.LINKED))
    }
}
