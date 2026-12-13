package com.kitsunescan.feature

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kitsunescan.core.data.*
import com.kitsunescan.engine.renderer.RenderSpec
import com.kitsunescan.feature.batch.BatchStatusBanner
import com.kitsunescan.feature.documents.DocumentDestination
import com.kitsunescan.feature.documents.DocumentNavigationHost
import com.kitsunescan.feature.documents.PageTransitionKind
import com.kitsunescan.feature.editor.PreviewPixels
import com.kitsunescan.feature.editor.WorkspacePreviewCache
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class NavigationMotionRegressionTest {

    private val motionScale = object : MotionDurationScale {
        override var scaleFactor: Float = 1f
    }

    @get:Rule
    val ui = createComposeRule(effectContext = motionScale)

    @Test
    fun navigationHostBlocksOutgoingInteractionAndCompletesTransition() {
        motionScale.scaleFactor = 1f
        var destination by mutableStateOf<DocumentDestination>(DocumentDestination.Home)
        var homeClicks by mutableIntStateOf(0)
        var detailClicks by mutableIntStateOf(0)
        var latestProgress = 1f
        var latestKind = PageTransitionKind.NONE

        ui.mainClock.autoAdvance = false
        ui.setContent {
            MaterialTheme {
                DocumentNavigationHost(
                    destination = destination,
                    onTransitionStateChanged = { _, _, kind, progress ->
                        latestKind = kind
                        latestProgress = progress
                    }
                ) { dest, interactionEnabled ->
                    when (dest) {
                        is DocumentDestination.Home -> Box(
                            Modifier
                                .fillMaxSize()
                                .testTag("slot-home")
                                .clickable(enabled = interactionEnabled) { homeClicks++ }
                        ) { Text("Home") }
                        is DocumentDestination.Detail -> Box(
                            Modifier
                                .fillMaxSize()
                                .testTag("slot-detail")
                                .clickable(enabled = interactionEnabled) { detailClicks++ }
                        ) { Text("Detail") }
                        else -> Unit
                    }
                }
            }
        }

        ui.mainClock.advanceTimeByFrame()
        ui.onNodeWithTag("slot-home").assertIsDisplayed()

        // Navigate Home -> Detail
        ui.runOnUiThread { destination = DocumentDestination.Detail("doc-1") }
        ui.mainClock.advanceTimeBy(120)
        assertEquals(PageTransitionKind.HORIZONTAL_FORWARD, latestKind)
        assertTrue("Expected mid-flight progress, got $latestProgress", latestProgress in 0.05f..0.95f)

        // Outgoing Home layer is non-interactive during the transition and cannot receive clicks.
        ui.onNodeWithTag("slot-home").assertIsNotEnabled()
        ui.onNodeWithTag("slot-detail").performClick()
        assertEquals(0, homeClicks)
        assertEquals(1, detailClicks)

        // Complete transition
        ui.mainClock.advanceTimeBy(300)
        ui.waitForIdle()
        assertEquals(1f, latestProgress, 0.001f)
        assertEquals(PageTransitionKind.NONE, latestKind)
    }

    @Test
    fun navigationHostReversesContinuouslyFromMidFlight() {
        motionScale.scaleFactor = 1f
        var destination by mutableStateOf<DocumentDestination>(DocumentDestination.Home)
        val observedProgress = mutableListOf<Float>()
        var latestKind = PageTransitionKind.NONE

        ui.mainClock.autoAdvance = false
        ui.setContent {
            MaterialTheme {
                DocumentNavigationHost(
                    destination = destination,
                    onTransitionStateChanged = { _, _, kind, progress ->
                        latestKind = kind
                        observedProgress += progress
                    }
                ) { dest, _ ->
                    Box(Modifier.fillMaxSize().testTag("slot-${dest.identityKey}")) {
                        Text(dest.identityKey)
                    }
                }
            }
        }
        ui.mainClock.advanceTimeByFrame()

        ui.runOnUiThread { destination = DocumentDestination.Detail("doc-1") }
        ui.mainClock.advanceTimeBy(130)
        val forwardMid = observedProgress.last()
        assertTrue("Expected forward mid-flight progress, got $forwardMid", forwardMid in 0.1f..0.9f)

        // Reverse Detail -> Home mid-flight; start progress must continue from ~ (1 - forwardMid), not 0f.
        observedProgress.clear()
        ui.runOnUiThread { destination = DocumentDestination.Home }
        ui.mainClock.advanceTimeByFrame()
        assertEquals(PageTransitionKind.HORIZONTAL_BACKWARD, latestKind)
        val reverseStart = observedProgress.firstOrNull() ?: 0f
        assertTrue(
            "Expected continuous reverse start near ${1f - forwardMid}, got $reverseStart",
            reverseStart > 0.05f
        )

        ui.mainClock.advanceTimeBy(300)
        ui.waitForIdle()
        assertEquals(PageTransitionKind.NONE, latestKind)
    }

    @Test
    fun navigationHostSnapsImmediatelyWhenMotionScaleIsZero() {
        motionScale.scaleFactor = 0f
        var destination by mutableStateOf<DocumentDestination>(DocumentDestination.Home)
        var latestKind = PageTransitionKind.NONE
        var latestProgress = 1f

        ui.setContent {
            MaterialTheme {
                DocumentNavigationHost(
                    destination = destination,
                    onTransitionStateChanged = { _, _, kind, progress ->
                        latestKind = kind
                        latestProgress = progress
                    }
                ) { dest, _ ->
                    Box(Modifier.fillMaxSize().testTag("slot-${dest.identityKey}")) {
                        Text(dest.identityKey)
                    }
                }
            }
        }
        ui.waitForIdle()

        ui.runOnUiThread { destination = DocumentDestination.Detail("doc-1") }
        ui.waitForIdle()
        assertEquals(PageTransitionKind.NONE, latestKind)
        assertEquals(1f, latestProgress, 0.001f)
        ui.onNodeWithTag("slot-detail:doc-1").assertIsDisplayed()
    }

    @Test
    fun batchStatusBannerAnimatesShowAndHide() {
        motionScale.scaleFactor = 0f
        var job by mutableStateOf<ProcessingJobRow?>(null)
        ui.setContent {
            MaterialTheme {
                BatchStatusBanner(
                    runningBatchJob = job,
                    visible = true,
                    interactionEnabled = true,
                    onOpenBatchJob = {}
                )
            }
        }
        ui.waitForIdle()
        assertEquals(0, ui.onAllNodesWithTag("batch-status-banner").fetchSemanticsNodes().size)

        ui.runOnUiThread {
            job = ProcessingJobRow(
                id = "job-1",
                documentId = "doc-1",
                documentName = "Test Doc",
                modelId = "m1",
                modelName = "Model",
                modelVersion = "1",
                modelSha256 = "sha",
                backend = "CPU",
                serializedParameters = "{}",
                status = BatchJobStatus.RUNNING,
                totalItems = 4,
                completedItems = 2,
                failedItems = 0,
                createdAt = 1L,
                updatedAt = 2L
            )
        }
        ui.waitForIdle()
        ui.onNodeWithTag("batch-status-banner").assertIsDisplayed()

        ui.runOnUiThread { job = null }
        ui.waitForIdle()
        assertEquals(0, ui.onAllNodesWithTag("batch-status-banner").fetchSemanticsNodes().size)
    }

    @Test
    fun workspacePreviewCachePromotesVerifiedCandidateHdBitmapAndRejectsMismatch() = runBlocking {
        val cache = WorkspacePreviewCache()
        val base = RenderSnapshot(
            PageRow("p1", "doc1", 0, "src1"),
            EditRevisionRow("rev1", "p1", "g1", createdAt = 1L),
            GeometryRow("g1", "p1", 1000, 1400, "identity"),
            restoration = null,
            mask = null,
            adjustment = null
        )
        val restoration = RestorationRow(
            "ai1", "g1", "src1", "out1", "m", "1", "h", "{}", "CPU", 1000, 1400, true
        )
        val candidateSnapshot = base.copy(restoration = restoration)
        val candidateKey = PreviewPixels.of("s1", candidateSnapshot, RenderSpec(), false, restoration.id, 1L)
        val hdBitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }

        val renders = AtomicInteger(0)
        val borrowed = cache.borrow(candidateKey, valid = { true }) {
            renders.incrementAndGet()
            hdBitmap
        }
        assertSame(hdBitmap, borrowed)
        assertEquals(1, renders.get())

        val appliedSnapshot = base.copy(
            revision = base.revision.copy(id = "rev2", restorationId = restoration.id),
            restoration = restoration
        )
        val promotedCount = cache.promoteCandidate(restoration.id, 1L, appliedSnapshot, "s1")
        assertEquals(1, promotedCount)
        cache.forgetCandidate(restoration.id)

        val draftKey = PreviewPixels.of("s1", appliedSnapshot, RenderSpec(), false, null, null)
        val reused = cache.borrow(draftKey, valid = { true }) {
            renders.incrementAndGet()
            Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        }
        assertSame("Applied draft must reuse promoted HD bitmap without re-render", hdBitmap, reused)
        assertEquals(1, renders.get())

        // Discarded candidate (base snapshot without restoration) must NOT reuse candidate HD bitmap.
        val discardedKey = PreviewPixels.of("s1", base, RenderSpec(), false, null, null)
        val freshBitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val discardedResult = cache.borrow(discardedKey, valid = { true }) {
            renders.incrementAndGet()
            freshBitmap
        }
        assertSame(freshBitmap, discardedResult)
        assertEquals(2, renders.get())

        hdBitmap.recycle()
        freshBitmap.recycle()
    }
}
