package com.darius.unison.ui

import android.content.Intent
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.darius.unison.library.LibrarySort
import com.darius.unison.model.TrackDescriptor
import com.darius.unison.model.TrackId
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rows on the real All Music screen must load the pages around them, not just show the first one.
 *
 * The screen gets a viewport tall enough for the whole library, so this needs no scrolling and no
 * input that a system window on top could swallow.
 */
@RunWith(AndroidJUnit4::class)
class LibraryPagingAndroidTest {
    private val library =
        List(TRACK_COUNT) { index ->
            TrackDescriptor(
                trackId = TrackId("%064x".format(index)),
                sizeBytes = 1_024L,
                mimeType = "audio/mpeg",
                durationMs = 60_000L,
                title = "Song $index",
            )
        }
    private val loadedThrough = AtomicInteger()

    @Test
    fun rowsOnScreenLoadTheWholeLibrary() {
        val pager = Pager(PagingConfig(pageSize = 60, initialLoadSize = 120)) { LibrarySource() }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        // ActivityScenario recognises its activity by the launch intent, which MainActivity clears.
        val activity =
            instrumentation.startActivitySync(
                Intent(instrumentation.targetContext, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as MainActivity
        try {
            instrumentation.runOnMainSync {
                activity.setContent {
                    Box(Modifier.requiredHeight(VIEWPORT_HEIGHT)) {
                        AllMusicScreen(
                            tracks = pager.flow.collectAsLazyPagingItems(),
                            query = "",
                            sort = LibrarySort.TITLE,
                            totalCount = TRACK_COUNT,
                            visibleCount = TRACK_COUNT,
                            temporaryTrackIds = emptySet(),
                            linkedTrackIds = emptySet(),
                            unavailableLinkedTrackIds = emptySet(),
                            playlists = emptyList(),
                            onQueryChange = {},
                            onSortChange = {},
                            onChooseFiles = {},
                            onAddTracksToPlaylists = { _, _, _ -> },
                            onKeepTracks = {},
                            onRemoveTemporaryTracks = {},
                            onRepickTrack = {},
                            onCopyLinkedTrack = {},
                            onRemoveTrack = {},
                            onSelectAll = { _, _ -> },
                            onBack = {},
                        )
                    }
                }
            }
            val deadline = SystemClock.uptimeMillis() + LOAD_TIMEOUT_MS
            while (loadedThrough.get() < TRACK_COUNT && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(POLL_MS)
            }
            assertEquals(TRACK_COUNT, loadedThrough.get())
        } finally {
            instrumentation.runOnMainSync(activity::finish)
        }
    }

    private inner class LibrarySource : PagingSource<Int, TrackDescriptor>() {
        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, TrackDescriptor> {
            val from = params.key ?: 0
            val to = minOf(from + params.loadSize, library.size)
            loadedThrough.accumulateAndGet(to, ::maxOf)
            return LoadResult.Page(
                data = library.subList(from, to),
                prevKey = null,
                nextKey = to.takeIf { it < library.size },
            )
        }

        override fun getRefreshKey(state: PagingState<Int, TrackDescriptor>): Int? = null
    }

    private companion object {
        const val TRACK_COUNT = 400
        const val LOAD_TIMEOUT_MS = 60_000L
        const val POLL_MS = 100L
        val VIEWPORT_HEIGHT = 40_000.dp
    }
}
