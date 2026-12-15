package com.kitsunescan.feature.batch

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kitsunescan.core.data.BatchItemStatus
import com.kitsunescan.core.data.ProcessingJobItemRow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BatchListFollowTest {
    @get:Rule val ui = createComposeRule()

    @Test fun resolvesActualJobPageDespiteSparseNumbersAndInterleavedSignals() {
        fun row(n: Int, status: String) = ProcessingJobItemRow(
            id = "item$n", jobId = "job", pageId = "p$n", position = n, pageNumber = 10 * n + 1,
            expectedHeadRevisionId = "r", expectedHeadGeneration = 1L, expectedGeometryId = "g",
            status = status, updatedAt = 1L
        )
        val rows = listOf(row(0, BatchItemStatus.COMPLETED), row(1, BatchItemStatus.PENDING),
            row(2, BatchItemStatus.RUNNING), row(3, BatchItemStatus.SKIPPED_CONFLICT))
        // A retry may return to item 1 ahead of Room's item update.
        assertEquals(BatchFollowTarget("p1", 1), batchFollowTarget("job", rows, "item1"))
        assertEquals(BatchFollowTarget("p2", 2), batchFollowTarget("job", rows, null))
        assertEquals(BatchFollowTarget("p2", 2), batchFollowTarget("job", rows, "item0"))
        assertNull(batchFollowTarget("another", rows, "item2"))
        assertNull(batchFollowTarget("job", rows.take(2), null))
    }

    @Test fun touchAndFlingPauseUntilManualReturnThenFollowingResumes() {
        fun page(n: Int) = BatchFollowTarget("p$n", n)
        val target = mutableStateOf<BatchFollowTarget?>(page(0))
        val running = mutableStateOf(true)
        val state = LazyListState()
        ui.setContent {
            val follow = if (running.value) Modifier.batchListFollow(state, target.value) else Modifier
            LazyColumn(Modifier.height(210.dp).fillMaxWidth().testTag("list").then(follow), state = state) {
                items(20, key = { "p$it" }) { Box(Modifier.fillMaxWidth().height(60.dp)) }
            }
        }
        fun position() = ui.runOnIdle { state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }
        fun visible(n: Int) = ui.runOnIdle { state.layoutInfo.visibleItemsInfo.any { it.key == "p$n" } }
        fun moveTo(n: Int) {
            ui.runOnIdle { target.value = page(n) }
            ui.waitForIdle()
        }
        val initial = position()
        moveTo(1)
        assertEquals(initial, position())
        moveTo(3)
        ui.runOnIdle {
            val info = state.layoutInfo
            val edge = info.visibleItemsInfo.single { it.key == "p3" }
            assertTrue(edge.offset + edge.size <= info.viewportEndOffset)
            assertEquals(0, state.firstVisibleItemIndex)
        }
        moveTo(17)
        assertTrue(visible(17))
        val list = ui.onNodeWithTag("list")
        repeat(14) {
            if (!visible(0)) list.performTouchInput { swipeDown() }
        }
        assertTrue(visible(0))
        val manual = position()
        // Even an intermediate emission with no target must not reset the pause.
        ui.runOnIdle { target.value = null }
        moveTo(19)
        assertEquals(manual, position())
        repeat(14) {
            if (!visible(19)) list.performTouchInput { swipeUp() }
        }
        assertTrue(visible(19))
        moveTo(0)
        assertTrue(visible(0))
        ui.runOnIdle { running.value = false }
        moveTo(19)
        assertTrue(visible(0))
    }
}
