package com.kitsunescan.feature.batch

import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import com.kitsunescan.core.data.BatchItemStatus
import com.kitsunescan.core.data.ProcessingJobItemRow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first

internal data class BatchFollowTarget(val pageId: String, val index: Int)

/** Only the current job owns these rows. A live tick can arrive before Room marks its row RUNNING. */
internal fun batchFollowTarget(
    jobId: String,
    items: List<ProcessingJobItemRow>,
    currentItemId: String?
): BatchFollowTarget? {
    val live = currentItemId?.let { id ->
        items.firstOrNull { it.jobId == jobId && it.id == id &&
            (it.status == BatchItemStatus.RUNNING || it.status == BatchItemStatus.PENDING) }
    }
    val pageId = live?.pageId ?: items.firstOrNull {
        it.jobId == jobId && it.status == BatchItemStatus.RUNNING
    }?.pageId ?: return null
    val index = items.indexOfFirst { it.jobId == jobId && it.pageId == pageId }
    return BatchFollowTarget(pageId, index)
}

// null = offscreen. Reveal only the clipped edge; an oversized row need not fit.
private fun LazyListLayoutInfo.revealDistance(pageId: String): Int? {
    val row = visibleItemsInfo.firstOrNull { it.key == pageId } ?: return null
    return when {
        row.size > viewportEndOffset - viewportStartOffset -> 0
        row.offset < viewportStartOffset -> row.offset - viewportStartOffset
        row.offset + row.size > viewportEndOffset -> row.offset + row.size - viewportEndOffset
        else -> 0
    }
}

/** Scoped to a running visit, not a tile or an individual page. */
@Composable
internal fun Modifier.batchListFollow(state: LazyListState, target: BatchFollowTarget?): Modifier {
    var manual by remember(state) { mutableStateOf(false) }
    var paused by remember(state) { mutableStateOf(false) }
    val current by rememberUpdatedState(target)
    val input = remember(state) {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && consumed.y != 0f) manual = true
                return Offset.Zero
            }
        }
    }

    if (manual) {
        LaunchedEffect(state) {
            // Don't fight the fling. Only another user scroll, not a new tick, can resume a pause.
            do {
                snapshotFlow { state.isScrollInProgress }.first { !it }
                withFrameNanos { }
            } while (state.isScrollInProgress)
            paused = current?.let { state.layoutInfo.revealDistance(it.pageId) == null } ?: true
            manual = false
        }
    } else if (!paused && target != null) {
        LaunchedEffect(state, target) {
            // Observe geometry too: wrapped errors above the page can push it out of view.
            snapshotFlow {
                val layout = state.layoutInfo
                !state.isScrollInProgress && layout.visibleItemsInfo.isNotEmpty() &&
                    target.index < layout.totalItemsCount && layout.revealDistance(target.pageId) != 0
            }.collect { needsScroll ->
                if (needsScroll && !manual) {
                    val delta = state.layoutInfo.revealDistance(target.pageId)
                    if (delta == null) state.animateScrollToItem(target.index)
                    else state.animateScrollBy(delta.toFloat())
                }
            }
        }
    }
    return nestedScroll(input)
}
