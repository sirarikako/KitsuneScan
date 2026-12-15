package com.kitsunescan.feature.batch

import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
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

private sealed interface FollowStep {
    data object Locate : FollowStep
    data class Shift(val pixels: Int) : FollowStep
}

private fun LazyListLayoutInfo.nextStep(target: BatchFollowTarget): FollowStep? {
    val last = visibleItemsInfo.lastOrNull() ?: return null
    val start = viewportStartOffset + beforeContentPadding
    val end = viewportEndOffset - afterContentPadding
    if (end <= start || target.index !in 0 until totalItemsCount) return null
    val row = visibleItemsInfo.firstOrNull { it.key == target.pageId }
    if (row == null) {
        // A row ending at the content edge can leave its successor completely unmeasured.
        // Expose just its first pixel, then use the real height rather than a row estimate.
        // Allow an intervening row if a wrapped error displaced the previous target.
        if (target.index - last.index in 1..2) {
            val nextTop = last.offset + last.size + mainAxisItemSpacing
            return FollowStep.Shift((nextTop - viewportEndOffset + 1).coerceAtLeast(1))
        }
        return FollowStep.Locate // distant re-entry or retry, including backwards jumps
    }

    // Normal rows fit inside the padded viewport. Oversized rows may span both edges;
    // do not alternate between trying to satisfy two incompatible bounds.
    val bottomAligned = end - row.size
    val nearest = row.offset.coerceIn(minOf(start, bottomAligned), maxOf(start, bottomAligned))
    return if (nearest == row.offset) null else FollowStep.Shift(row.offset - nearest)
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
            paused = current?.let { state.layoutInfo.visibleItemsInfo.none { row -> row.key == it.pageId } } ?: true
            manual = false
        }
    } else if (!paused && target != null) {
        LaunchedEffect(state, target) {
            var exhausted: FollowStep? = null
            snapshotFlow {
                if (state.isScrollInProgress) null else state.layoutInfo.nextStep(target)
            }.collect { request ->
                if (request == null) {
                    exhausted = null
                    return@collect
                }
                if (request == exhausted) return@collect
                exhausted = null
                // Do not rely on another flow emission: the same correction can be needed
                // after a resize during animation. Bound retries even at a hard scroll limit.
                repeat(4) {
                    if (manual || state.isScrollInProgress) return@collect
                    when (val step = state.layoutInfo.nextStep(target)) {
                        null -> return@collect
                        FollowStep.Locate -> state.animateScrollToItem(target.index)
                        is FollowStep.Shift -> if (step.pixels == 1) state.scrollBy(1f)
                            else state.animateScrollBy(step.pixels.toFloat())
                    }
                    withFrameNanos { }
                }
                exhausted = state.layoutInfo.nextStep(target)
            }
        }
    }
    return nestedScroll(input)
}
