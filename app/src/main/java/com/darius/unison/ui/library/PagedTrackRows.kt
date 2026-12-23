package com.darius.unison.ui

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems

/**
 * The loaded rows, held while Paging swaps generations: a search or database change replaces them
 * only when the new generation is ready, so the list never blanks or flashes.
 */
@Stable
internal class StableRows<T : Any>(private val paging: LazyPagingItems<T>) {
    var loaded by mutableStateOf(paging.itemSnapshotList.items)
        internal set

    fun isEmpty(): Boolean = loaded.isEmpty()

    fun isNotEmpty(): Boolean = loaded.isNotEmpty()

    /** Paging loads further pages only around rows that are read through it. */
    fun loadAround(index: Int) {
        if (index < paging.itemCount) paging[index]
    }
}

@Composable
internal fun <T : Any> LazyPagingItems<T>.rememberStableRows(): StableRows<T> {
    val rows = remember(this) { StableRows(this) }
    val snapshot = itemSnapshotList.items
    val refreshState = loadState.refresh
    LaunchedEffect(rows, snapshot, refreshState) {
        if (refreshState !is LoadState.Loading) rows.loaded = snapshot
    }
    return rows
}

/** Renders [rows] and loads the pages around whatever is on screen. */
internal fun <T : Any> LazyListScope.items(
    rows: StableRows<T>,
    key: (T) -> Any,
    itemContent: @Composable (T) -> Unit,
) =
    itemsIndexed(rows.loaded, key = { _, item -> key(item) }) { index, item ->
        rows.loadAround(index)
        itemContent(item)
    }
