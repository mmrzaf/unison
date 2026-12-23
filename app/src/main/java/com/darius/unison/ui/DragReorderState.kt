package com.darius.unison.ui

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.darius.unison.room.QueueDragPolicy
import kotlin.math.abs

/**
 * Long-press drag reordering for a [LazyListState]: pointer tracking, drop-target calculation and
 * edge auto-scroll. The caller supplies only how a visible list item maps to its data index, so the
 * room queue and playlist screens share one implementation.
 */
@Stable
class DragReorderState
internal constructor(
    private val listState: LazyListState,
    private val edgePx: Float,
    private val maxScrollPx: Float,
    private val itemCount: () -> Int,
    private val indexOfItem: (LazyListItemInfo) -> Int?,
) {
    var draggedIndex by mutableStateOf<Int?>(null)
        private set

    var targetIndex by mutableStateOf<Int?>(null)
        private set

    var offsetPx by mutableFloatStateOf(0f)
        private set

    /** Height of the held row plus the list's spacing: how far its neighbours move aside. */
    private var slotPx = 0f
    private var pointerCenterPx by mutableStateOf<Float?>(null)
    private var autoScrollPx by mutableFloatStateOf(0f)

    fun start(index: Int) {
        val visibleItem =
            listState.layoutInfo.visibleItemsInfo.firstOrNull { indexOfItem(it) == index }
        draggedIndex = index
        targetIndex = index
        offsetPx = 0f
        slotPx =
            visibleItem?.let { (it.size + listState.layoutInfo.mainAxisItemSpacing).toFloat() }
                ?: 0f
        pointerCenterPx = visibleItem?.let { it.offset + it.size / 2f }
        autoScrollPx = 0f
        recalculate()
    }

    fun update(deltaY: Float) {
        offsetPx += deltaY
        pointerCenterPx = (pointerCenterPx ?: 0f) + deltaY
        recalculate()
    }

    fun reset() {
        draggedIndex = null
        targetIndex = null
        offsetPx = 0f
        pointerCenterPx = null
        autoScrollPx = 0f
    }

    /** How far the row at [index] is drawn from its place, so the gap follows the finger. */
    internal fun translationPx(index: Int): Float {
        val held = draggedIndex ?: return 0f
        val target = targetIndex ?: return 0f
        return when (index) {
            held -> offsetPx
            in (held + 1)..target -> -slotPx
            in target until held -> slotPx
            else -> 0f
        }
    }

    /** Ends the drag and returns the index the item was dropped on, or null if it did not move. */
    fun finish(): Int? {
        val origin = draggedIndex
        val target = targetIndex
        reset()
        return target?.takeIf { origin != null && it != origin }
    }

    internal suspend fun autoScrollWhileDragging() {
        while (draggedIndex != null) {
            withFrameNanos {}
            val requested = autoScrollPx
            if (abs(requested) < MIN_SCROLL_PX) continue
            val consumed = listState.scrollBy(requested)
            if (abs(consumed) < MIN_SCROLL_PX) {
                autoScrollPx = 0f
                continue
            }
            offsetPx += consumed
            recalculate()
        }
    }

    private fun recalculate() {
        val count = itemCount()
        if (count == 0) return
        val origin = draggedIndex ?: return
        val pointerCenter = pointerCenterPx ?: return
        val layout = listState.layoutInfo
        val visible =
            layout.visibleItemsInfo.mapNotNull { item ->
                val index = indexOfItem(item) ?: return@mapNotNull null
                QueueDragPolicy.VisibleItem(
                    queueIndex = index,
                    offsetPx = item.offset.toFloat(),
                    sizePx = item.size.toFloat(),
                )
            }
        targetIndex =
            QueueDragPolicy.targetIndex(pointerCenter, visible, origin).coerceIn(0, count - 1)
        autoScrollPx =
            QueueDragPolicy.autoScrollPerFrame(
                pointerCenterPx = pointerCenter,
                viewportStartPx = layout.viewportStartOffset.toFloat(),
                viewportEndPx = layout.viewportEndOffset.toFloat(),
                edgeSizePx = edgePx,
                maxScrollPx = maxScrollPx,
            )
    }

    private companion object {
        const val MIN_SCROLL_PX = 0.5f
    }
}

/**
 * Remembers a [DragReorderState] for [listState] and runs its auto-scroll while an item is held.
 * [indexOfItem] returns the data index of a visible item, or null for rows that are not draggable.
 */
@Composable
fun rememberDragReorderState(
    listState: LazyListState,
    itemCount: Int,
    indexOfItem: (LazyListItemInfo) -> Int?,
): DragReorderState {
    val density = LocalDensity.current
    val latestItemCount by rememberUpdatedState(itemCount)
    val latestIndexOfItem by rememberUpdatedState(indexOfItem)
    val state =
        remember(listState) {
            DragReorderState(
                listState = listState,
                edgePx = with(density) { 72.dp.toPx() },
                maxScrollPx = with(density) { 28.dp.toPx() },
                itemCount = { latestItemCount },
                indexOfItem = { latestIndexOfItem(it) },
            )
        }
    LaunchedEffect(state.draggedIndex) { state.autoScrollWhileDragging() }
    return state
}

/** Draws a row where the drag puts it. */
internal fun Modifier.dragReorderItem(
    state: DragReorderState?,
    index: Int,
    heldShape: Shape = RectangleShape,
): Modifier {
    val heldIndex = state?.draggedIndex ?: return this
    val held = heldIndex == index
    return zIndex(if (held) 1f else 0f).graphicsLayer {
        translationY = state.translationPx(index)
        shadowElevation = if (held) 8.dp.toPx() else 0f
        shape = heldShape
    }
}

/** The long-press drag handle shared by every reorderable row; [onMove] gets the dropped index. */
@Composable
internal fun DragHandleIcon(state: DragReorderState, index: Int, onMove: (Int) -> Unit) {
    val latestIndex by rememberUpdatedState(index)
    val latestMove by rememberUpdatedState(onMove)
    Icon(
        Icons.Default.DragHandle,
        "Hold and drag to reorder",
        modifier =
            Modifier.size(48.dp).padding(10.dp).pointerInput(state) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { state.start(latestIndex) },
                    onDragCancel = state::reset,
                    onDragEnd = { state.finish()?.let(latestMove) },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        state.update(dragAmount.y)
                    },
                )
            },
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
