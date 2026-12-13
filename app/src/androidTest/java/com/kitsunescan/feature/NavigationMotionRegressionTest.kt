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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kitsunescan.core.data.*
import com.kitsunescan.core.imaging.PageThumbnailCache
import com.kitsunescan.engine.renderer.RenderSpec
import com.kitsunescan.feature.batch.BatchStatusBanner
import com.kitsunescan.feature.documents.DocumentDestination
import com.kitsunescan.feature.documents.DocumentNavigationHost
import com.kitsunescan.feature.documents.NavigationTrigger
import com.kitsunescan.feature.documents.PageTransitionKind
import com.kitsunescan.feature.documents.SharedImageOverlay
import com.kitsunescan.feature.documents.SharedImagePhase
import com.kitsunescan.feature.documents.SharedImageTransitionController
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

        // Reverse Detail -> Home mid-flight; R0 captures exact visual overrides and animates over
        // the remaining duration (shorter than a full 260ms transition) to settle cleanly.
        observedProgress.clear()
        ui.runOnUiThread { destination = DocumentDestination.Home }
        ui.mainClock.advanceTimeByFrame()
        assertEquals(PageTransitionKind.HORIZONTAL_BACKWARD, latestKind)

        ui.mainClock.advanceTimeBy(100)
        assertTrue("Expected reverse progress advancing, got ${observedProgress.lastOrNull()}", (observedProgress.lastOrNull() ?: 0f) > 0.1f)

        ui.mainClock.advanceTimeBy(220)
        ui.waitForIdle()
        assertEquals(PageTransitionKind.NONE, latestKind)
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

    @Test
    fun navigationHostPreservesOutgoingCompositionStateAcrossActiveToLeaving() {
        motionScale.scaleFactor = 1f
        var destination by mutableStateOf<DocumentDestination>(DocumentDestination.Home)
        val homeMounts = AtomicInteger(0)
        val detailMounts = AtomicInteger(0)

        ui.mainClock.autoAdvance = false
        ui.setContent {
            MaterialTheme {
                DocumentNavigationHost(destination = destination) { dest, _ ->
                    when (dest) {
                        is DocumentDestination.Home -> {
                            remember { homeMounts.incrementAndGet() }
                            Box(Modifier.fillMaxSize().testTag("home-slot"))
                        }
                        is DocumentDestination.Detail -> {
                            remember { detailMounts.incrementAndGet() }
                            Box(Modifier.fillMaxSize().testTag("detail-slot"))
                        }
                        else -> Unit
                    }
                }
            }
        }
        ui.mainClock.advanceTimeByFrame()
        ui.waitForIdle()
        assertEquals(1, homeMounts.get())
        assertEquals(0, detailMounts.get())

        // Transition Home -> Detail: Home moves from active to outgoing in the same keyed loop
        // without tearing down or recreating its Composition (remember state & covers stay intact).
        ui.runOnUiThread { destination = DocumentDestination.Detail("doc-1") }
        ui.mainClock.advanceTimeBy(120L)
        ui.waitForIdle()
        assertEquals("Home must not be recreated when moving to outgoing slot", 1, homeMounts.get())
        assertEquals(1, detailMounts.get())

        // Complete transition: Detail stays mounted in the same slot without recreating.
        ui.mainClock.advanceTimeBy(320L)
        ui.waitForIdle()
        assertEquals(1, homeMounts.get())
        assertEquals("Detail must not be recreated when transition completes", 1, detailMounts.get())
    }

    @Test
    fun navigationHostRendersReadOnlyEditorExitBackdropWithoutRemountingEditor() {
        motionScale.scaleFactor = 1f
        val editorDest = DocumentDestination.Editor("p1", "s1", "doc-1", NavigationTrigger.USER_TAP)
        var destination by mutableStateOf<DocumentDestination>(editorDest)
        val editorCompositionsWhileLeaving = AtomicInteger(0)
        ui.mainClock.autoAdvance = false
        ui.setContent {
            MaterialTheme {
                DocumentNavigationHost(
                    destination = destination,
                ) { dest, interactionEnabled ->
                    if (dest is DocumentDestination.Editor && !interactionEnabled) {
                        editorCompositionsWhileLeaving.incrementAndGet()
                    }
                    Box(Modifier.fillMaxSize().testTag("page-${dest.identityKey}"))
                }
            }
        }
        ui.mainClock.advanceTimeByFrame()
        ui.waitForIdle()

        ui.runOnUiThread { destination = DocumentDestination.Detail("doc-1") }
        ui.mainClock.advanceTimeBy(100L)
        ui.waitForIdle()
        assertEquals("Closed EditorScreen must never be re-mounted in outgoing slot", 0, editorCompositionsWhileLeaving.get())
        assertEquals(1, ui.onAllNodesWithTag("editor-exit-backdrop").fetchSemanticsNodes().size)

        ui.mainClock.advanceTimeBy(320L)
        ui.waitForIdle()
        assertEquals(0, ui.onAllNodesWithTag("editor-exit-backdrop").fetchSemanticsNodes().size)
    }

    @Test
    fun sharedImageOverlayWaitsForMeasuredLayoutHoldsUntilTargetReadyAndDegradesOnFailure() {
        motionScale.scaleFactor = 1f
        val controller = SharedImageTransitionController()
        val thumb = Bitmap.createBitmap(100, 150, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.LTGRAY) }
        val preview = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val sourceRect = Rect(10f, 20f, 110f, 170f)
        val targetRect = Rect(20f, 60f, 220f, 360f)

        ui.mainClock.autoAdvance = false
        ui.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    SharedImageOverlay(controller)
                }
            }
        }

        ui.runOnUiThread {
            controller.beginOpen(
                pageId = "p1",
                bitmap = thumb,
                sourceRect = sourceRect,
                documentId = "doc-1",
                editorSessionId = "s1",
                sourceRevisionId = "rev-1"
            )
        }
        ui.mainClock.advanceTimeBy(50L)
        ui.waitForIdle()
        assertEquals(SharedImagePhase.WAITING_FOR_TARGET_LAYOUT, controller.activeFlight?.phase)
        assertEquals(sourceRect, controller.lastDrawnRect)
        assertTrue(controller.isHidingPage("p1"))

        // Target layout arrives (preview still loading).
        ui.runOnUiThread {
            controller.updateOpenTarget(
                observed = controller.activeFlight!!, documentId = "doc-1",
                pageId = "p1",
                targetRect = targetRect,
                editorSessionId = "s1",
                revisionId = "rev-1",
                upgradedBitmap = null,
                previewReady = false
            )
        }
        ui.mainClock.advanceTimeBy(350L)
        ui.waitForIdle()
        // Animation reached targetRect and holds in WAITING_FOR_TARGET_READY without flashing blank.
        assertEquals(SharedImagePhase.WAITING_FOR_TARGET_READY, controller.activeFlight?.phase)
        assertEquals(targetRect, controller.lastDrawnRect)
        assertTrue(controller.isHidingPage("p1"))

        // Formal 1440px preview arrives -> upgrades and hands off cleanly.
        ui.runOnUiThread {
            controller.updateOpenTarget(
                observed = controller.activeFlight!!, documentId = "doc-1",
                pageId = "p1",
                targetRect = targetRect,
                editorSessionId = "s1",
                revisionId = "rev-1",
                upgradedBitmap = preview,
                previewReady = true
            )
        }
        ui.mainClock.advanceTimeBy(50L)
        ui.waitForIdle()
        // Resource availability alone cannot complete the flight.
        ui.runOnUiThread {
            val placed = controller.activeFlight!!
            controller.markHandedOff(placed, thumb)
            assertSame(placed, controller.activeFlight)
            controller.markHandedOff(placed, preview)
        }
        ui.mainClock.advanceTimeByFrame()
        ui.waitForIdle()
        assertNull(controller.activeFlight)
        assertFalse(controller.isHidingPage("p1"))

        // Preview failure immediately degrades and releases hiding so error/retry UI is shown.
        ui.runOnUiThread {
            controller.beginOpen("p1", thumb, sourceRect, "doc-1", "s2", "rev-1")
            controller.updateOpenTarget("p1", targetRect, "s2", "rev-1", previewReady = false, previewFailed = true, observed = controller.activeFlight!!, documentId = "doc-1")
        }
        ui.mainClock.advanceTimeBy(50L)
        ui.waitForIdle()
        assertNull(controller.activeFlight)
        assertFalse(controller.isHidingPage("p1"))

        thumb.recycle()
        preview.recycle()
    }

    @Test
    fun onlySpecRenderCaches512pxBitmapAndBindsConfirmedVisualIdentity() = runBlocking {
        val cache = PageThumbnailCache()
        val largeFormal = Bitmap.createBitmap(1440, 1080, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }

        cache.recordConfirmedHead("p1", "rev-2", 2L)
        assertNull(cache.peekVisual("p1", "rev-2", 2L))
        val (width, height) = PageThumbnailCache.DEFAULT_SPEC.size(largeFormal.width, largeFormal.height)
        val stored = cache.load("p1", "rev-2", generation = 2L) {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }
        assertNotNull(stored)
        assertEquals(512, stored.width)
        assertEquals(384, stored.height)

        val visual = cache.peekVisual("p1", "rev-2", generation = 2L)
        assertNotNull(visual)
        assertTrue(visual!!.confirmed)
        assertEquals("rev-2", visual.revisionId)
        assertSame(stored, visual.bitmap)

        largeFormal.recycle()
        stored.recycle()
    }

    @Test
    fun retargetStartsAtLastDrawInFlightAndWhileHolding() {
        val controller = SharedImageTransitionController()
        val bitmap = Bitmap.createBitmap(80, 120, Bitmap.Config.ARGB_8888)
        val source = Rect(0f, 0f, 80f, 120f)
        val end = Rect(40f, 80f, 200f, 320f)
        ui.mainClock.autoAdvance = false
        ui.setContent { SharedImageOverlay(controller) }
        fun move(rect: Rect) = controller.updateOpenTarget("p", rect, "s", "r",
            observed = controller.activeFlight!!, documentId = "d")
        ui.runOnUiThread {
            controller.beginOpen("p", bitmap, source, "d", "s", "r")
            move(end)
        }
        ui.mainClock.advanceTimeBy(128)
        ui.waitForIdle()
        assertNotEquals(source, controller.lastDrawnRect)
        assertNotEquals(end, controller.lastDrawnRect)
        for (dx in listOf(64f, 30f, 96f)) {
            val before = controller.lastDrawnRect
            val next = end.translate(dx, 0f)
            ui.runOnUiThread {
                val stale = controller.activeFlight!!
                move(next)
                val fresh = controller.activeFlight!!
                assertEquals(before, fresh.segmentStartRect)
                assertEquals(0f, fresh.progress.value, 0f)
                move(next.translate(.1f, 0f))
                controller.markWaitingForReady(stale)
                controller.markHandedOff(stale, bitmap)
                assertSame(fresh, controller.activeFlight)
                assertEquals(SharedImagePhase.FLYING, fresh.phase)
            }
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
            assertEquals(before, controller.lastDrawnRect)
            ui.mainClock.advanceTimeBy(352)
            ui.waitForIdle()
            assertEquals(next, controller.lastDrawnRect)
            assertEquals(SharedImagePhase.WAITING_FOR_TARGET_READY, controller.activeFlight?.phase)
        }
        ui.mainClock.advanceTimeBy(2000)
        ui.waitForIdle()
        assertNull(controller.activeFlight)
    }

    @Test
    fun ownershipRequiresCurrentSessionRevisionAndLivePlacedTarget() {
        val c = SharedImageTransitionController()
        val bmp = Bitmap.createBitmap(20, 30, Bitmap.Config.ARGB_8888)
        val rect = Rect(10f, 10f, 30f, 40f)
        c.beginOpen("p", bmp, rect, "d", "old", null)
        assertNull(c.activeFlight)
        c.beginOpen("p", bmp, rect, "d", "old", "r")
        val old = c.activeFlight!!
        for (revision in listOf(null, "draft")) {
            c.beginOpen("p", bmp, rect, "d", "new", "r")
            val fresh = c.activeFlight!!
            c.updateOpenTarget("p", rect, "old", "r", bmp, previewFailed = true, documentId = "d", observed = old)
            c.updateOpenTarget("p", rect, "old", "r", bmp, documentId = "d", observed = fresh)
            assertSame(fresh, c.activeFlight)
            c.updateOpenTarget("p", rect, "new", revision, bmp, documentId = "d", observed = fresh)
            assertNull(c.activeFlight)
        }
        val cache = PageThumbnailCache()
        cache.putConfirmed("p", "r", bmp, 5L)
        val visual = cache.peekVisual("p", "r", 5L)!!
        c.beginClose("p", bmp, rect, "d", "r", 3L, "s")
        val unplaced = c.activeFlight!!
        assertFalse(unplaced.targetReady)
        c.updateCloseTarget("p", rect, 2L, "d", unplaced, "r", visual, false)
        assertSame(unplaced, c.activeFlight)
        c.updateCloseTarget("p", rect, 3L, "d", unplaced, "r", visual, false)
        assertTrue(c.activeFlight!!.targetReady)
        c.markWaitingForReady(c.activeFlight!!)
        val held = c.activeFlight!!
        c.updateCloseTarget("p", rect, 3L, "d", held, null, null, false)
        c.markHandedOff(held, bmp)
        assertFalse(c.activeFlight!!.targetReady)
        c.updateCloseTarget("p", rect, 3L, "d", c.activeFlight!!, "changed", visual, false)
        assertNull(c.activeFlight)
        c.beginClose("p", bmp, rect, "d", "r", 4L, "s")
        c.updateCloseTarget("p", Rect.Zero, 4L, "d", c.activeFlight!!, "r", visual, false)
        assertNull(c.activeFlight)
    }

    @Test
    fun zeroScaleSkipsBothSharedImageWaits() {
        motionScale.scaleFactor = 0f
        val controller = SharedImageTransitionController(motionScale)
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val rect = Rect(0f, 0f, 8f, 8f)
        ui.mainClock.autoAdvance = false
        ui.setContent { SharedImageOverlay(controller) }
        ui.runOnUiThread {
            controller.beginOpen("p", bitmap, rect, "d", "s", "r")
            assertFalse(controller.isHandoffActive)
            controller.beginClose("p", bitmap, rect, "d", "r", 1L, "s")
            assertFalse(controller.isHandoffActive)
            assertNull(controller.lastDrawnRect)
        }
        ui.mainClock.advanceTimeByFrame()
        assertTrue(ui.onAllNodesWithTag("shared-image-overlay").fetchSemanticsNodes().isEmpty())
    }
}
