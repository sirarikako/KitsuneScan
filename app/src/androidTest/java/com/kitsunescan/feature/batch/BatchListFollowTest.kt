package com.kitsunescan.feature.batch

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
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
    @get:Rule val ui = createComposeRule(effectContext = object : MotionDurationScale {
        override val scaleFactor = 1f
    })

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

    private fun assertPaddedEnd(state: LazyListState, index: Int) {
        ui.waitForIdle()
        ui.runOnIdle {
            val layout = state.layoutInfo
            val row = layout.visibleItemsInfo.single { it.key == "p$index" }
            assertEquals(layout.afterContentPadding, layout.viewportEndOffset - row.offset - row.size)
            assertTrue(row.offset > layout.viewportStartOffset + layout.beforeContentPadding)
            assertFalse(state.isScrollInProgress)
        }
    }

    @Test fun consecutiveRowsEnterAtBottomWithTheSameGapAsTheNaturalEnd() {
        val state = LazyListState()
        val target = mutableStateOf(BatchFollowTarget("p5", 5))
        ui.setContent {
            // Six complete rows plus half the seventh. Spacing equals the bottom inset,
            // so the following row will be completely off screen, not merely clipped.
            LazyColumn(
                Modifier.height(269.dp).fillMaxWidth().batchListFollow(state, target.value),
                state = state, contentPadding = PaddingValues(top = 5.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(14, key = { "p$it" }) { i ->
                    val height = if (i <= 6) 32 else if (i % 2 == 0) 24 else 51
                    Box(Modifier.fillMaxWidth().height(height.dp))
                }
            }
        }
        ui.runOnIdle {
            assertEquals(0, state.firstVisibleItemScrollOffset)
            assertEquals(0, state.firstVisibleItemIndex)
        }
        for (i in 6..13) {
            ui.runOnIdle { target.value = BatchFollowTarget("p$i", i) }
            assertPaddedEnd(state, i)
            ui.runOnIdle {
                assertTrue(state.firstVisibleItemIndex < i - 2)
                if (i < 13) assertTrue(state.layoutInfo.visibleItemsInfo.none { it.index == i + 1 })
            }
        }
        ui.runOnIdle { assertFalse(state.canScrollForward) }
    }

    @Test fun rowGrowthAndViewportChangeDuringAnimationAreCompensatedWithoutAnotherTick() {
        val state = LazyListState()
        val target = mutableStateOf(BatchFollowTarget("p5", 5))
        val height = mutableStateOf(269)
        val rowHeight = mutableStateOf(32)
        ui.setContent {
            LazyColumn(
                Modifier.height(height.value.dp).fillMaxWidth().batchListFollow(state, target.value),
                state = state, contentPadding = PaddingValues(top = 5.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(20, key = { "p$it" }) { i ->
                    Box(Modifier.fillMaxWidth().height(if (i == 6) rowHeight.value.dp else 32.dp))
                }
            }
        }
        val clock = ui.mainClock
        ui.waitForIdle()
        clock.autoAdvance = false
        try {
            ui.runOnUiThread { target.value = BatchFollowTarget("p6", 6) }
            clock.advanceTimeBy(80)
            ui.runOnUiThread {
                assertTrue(state.isScrollInProgress)
                // A second correction of roughly the original distance is still needed.
                rowHeight.value += 10
                height.value -= 6
            }
        } finally {
            clock.autoAdvance = true
        }
        assertPaddedEnd(state, 6)
        // Later layout changes must also be observed without changing the page ID.
        ui.runOnIdle { height.value -= 32 }
        assertPaddedEnd(state, 6)
        val settled = state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset
        ui.runOnIdle { height.value += 20 }
        ui.waitForIdle()
        ui.runOnIdle { assertEquals(settled, state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset) }
    }

    @Test fun failedRetryAndInterruptedResumeLocateActualRowsOnTheSameList() {
        val state = LazyListState()
        val running = mutableStateOf(true)
        val current = mutableStateOf<Int?>(17)
        val live = mutableStateOf<String?>("item17")
        ui.setContent {
            val rows = List(20) { i ->
                ProcessingJobItemRow(
                    id = "item$i", jobId = "job", pageId = "p$i", position = i, pageNumber = i * 3 + 2,
                    expectedHeadRevisionId = "r", expectedHeadGeneration = 1L, expectedGeometryId = "g",
                    status = when {
                        i == current.value -> BatchItemStatus.RUNNING
                        i == 1 -> BatchItemStatus.FAILED
                        else -> BatchItemStatus.COMPLETED
                    }, updatedAt = 1L
                )
            }
            val follow = if (running.value)
                Modifier.batchListFollow(state, batchFollowTarget("job", rows, live.value)) else Modifier
            LazyColumn(Modifier.height(210.dp).fillMaxWidth().then(follow), state = state,
                contentPadding = PaddingValues(top = 6.dp, bottom = 10.dp)) {
                items(rows.size, key = { rows[it].pageId }) { Box(Modifier.fillMaxWidth().height(60.dp)) }
            }
        }
        fun checkVisible(index: Int) {
            ui.waitForIdle()
            ui.runOnIdle {
                val info = state.layoutInfo
                val row = info.visibleItemsInfo.single { it.key == "p$index" }
                assertTrue(row.offset >= info.viewportStartOffset + info.beforeContentPadding)
                assertTrue(row.offset + row.size <= info.viewportEndOffset - info.afterContentPadding)
            }
        }
        checkVisible(17)
        fun restart(index: Int, active: String?, prior: Int) {
            ui.runOnIdle { running.value = false; current.value = null; live.value = null }
            checkVisible(prior)
            ui.runOnIdle { current.value = index; live.value = active; running.value = true }
            checkVisible(index)
        }
        restart(1, "item1", 17) // earlier failed page
        restart(18, null, 1) // recovery before the first live tick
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
