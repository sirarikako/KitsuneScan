package com.kitsunescan.feature

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.core.data.RestorationRow
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.renderer.Adjustment
import com.kitsunescan.engine.renderer.GeometryEdits
import com.kitsunescan.engine.renderer.PageFilter
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import com.kitsunescan.R
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import com.kitsunescan.feature.editor.EditorEntryDraw
import com.kitsunescan.feature.editor.EditorPanel
import com.kitsunescan.feature.editor.EditorPreviewStage
import com.kitsunescan.feature.editor.WorkspaceVisualBounds
import com.kitsunescan.feature.editor.WorkspaceVisualBoundsKey
import com.kitsunescan.feature.editor.EditorViewModel
import kotlinx.coroutines.awaitCancellation
import com.kitsunescan.feature.editor.CropRatio
import com.kitsunescan.feature.editor.fittedGeometryImage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.math.roundToInt

/** Uses real UI, Room, asset storage and renderer; seeds an image instead of driving an external picker. */
@RunWith(AndroidJUnit4::class)
class PhaseOneFlowTest {
    // v2 queues composition coroutines instead of resuming them inline during measure/layout.
    // Keep the existing semantic waits and assertions; do not retry layout exceptions.
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private var documentId: String? = null
    private fun data() = runBlocking {
        ScanData.get(InstrumentationRegistry.getInstrumentation().targetContext)
    }

    private fun seedPage(
        count: Int = 1, width: Int = 80, height: Int = 120, color: Int = Color.LTGRAY,
        finePrint: Boolean = false
    ): String = runBlocking {
        val data = data()
        val doc = data.documents.createDocument("CI-" + UUID.randomUUID())
        documentId = doc.id
        val bitmap = Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        if (finePrint) {
            val canvas = android.graphics.Canvas(bitmap)
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                this.color = Color.WHITE
                textSize = width * .035f
            }
            canvas.drawText("KitsuneScan preview sample", width * .08f, height * .12f, paint)
            repeat(16) { line ->
                paint.textSize = width * (.014f + line % 3 * .004f)
                canvas.drawText("Fine print   1234567890   ABCDEFGHIJKLMNOPQRSTUVWXYZ",
                    width * .08f, height * (.59f + line * .019f), paint)
            }
        }
        val bytes = ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG,100,it)
            bitmap.recycle(); it.toByteArray()
        }
        repeat(count) { data.importer.import(doc.id,"IMAGE") { ByteArrayInputStream(bytes) } }
        data.documents.observePages(doc.id).first().first().id
    }

    private fun awaitEnabled(tag:String) {
        try {
            ui.waitUntil(20_000) {
                ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("Timed out waiting for enabled $tag\n" + ui.onAllNodes(isRoot()).fetchSemanticsNodes().joinToString("\n"), e)
        }
    }
    private fun click(tag:String) {
        awaitEnabled(tag)
        val node = ui.onNodeWithTag(tag)
        if (tag == "mock-run" || tag == "mock-fail") node.performScrollTo()
        node.performClick()
    }
    private fun enterGeometry() {
        awaitEnabled("editor-tab-0")
        ui.onNodeWithTag("editor-tab-0").assertIsDisplayed().performTouchInput { click(center) }
        awaitGeometry()
    }

    private fun awaitGeometry() {
        awaitEnabled("geometry-back")
        ui.onNodeWithTag("geometry-tools", useUnmergedTree = true).assertExists()
        ui.onNodeWithTag("editor-tab-0").assertDoesNotExist()
    }
    private fun open(page:String) {
        click("document-" + checkNotNull(documentId))
        click("page-" + page)
        awaitEnabled("editor-done")
    }
    private fun currentWidth(page:String) = runBlocking { data().documents.renderSnapshot(page).geometry.width }

    @After fun clean() {
        documentId?.let { id -> runBlocking { data().documents.deleteDocuments(setOf(id)) } }
    }

    @Test fun editUndoRedoCommitAndReopen() {
        val page=seedPage()
        open(page)
        enterGeometry()
        click("geometry-rotate")
        click("editor-rotate")
        click("geometry-back")
        awaitEnabled("editor-undo")
        assertEquals(80,currentWidth(page)) // draft is not the official version
        click("editor-undo")
        awaitEnabled("editor-redo")
        click("editor-redo")
        awaitEnabled("editor-done")
        click("editor-done")
        awaitEnabled("page-"+page)
        assertEquals(120,currentWidth(page))
        click("page-"+page)
        awaitEnabled("editor-done")
        enterGeometry()
        click("geometry-rotate")
        click("editor-rotate")
        click("geometry-back")
        awaitEnabled("editor-undo")
        click("editor-back")
        click("editor-discard")
        awaitEnabled("page-"+page)
        assertEquals(120,currentWidth(page))
    }

    private fun editor(): EditorViewModel = ui.runOnIdle {
        ViewModelProvider(ui.activity)["page-editor", EditorViewModel::class.java]
    }

    @Test fun mockFailureIsVisibleInSheetAndRetryClearsIt() {
        open(seedPage())
        click("editor-tab-3")
        click("mock-fail")
        awaitEnabled("mock-run")
        ui.onNodeWithTag("ai-feedback").assertIsDisplayed()
            .assertTextEquals(ui.activity.getString(R.string.ai_failed_reason, "Requested mock failure"))
        click("mock-run")
        awaitEnabled("mock-apply")
        ui.onNodeWithTag("ai-feedback").assertDoesNotExist()
        click("mock-apply")
        awaitEnabled("editor-tab-3")
        click("editor-tab-3")
        awaitEnabled("mock-run")
        ui.onNodeWithTag("ai-feedback").assertDoesNotExist()
    }

    @Test fun cancellationFeedbackIsShownOnceInSheetAcrossRecreationSettingsAndDismissal() {
        open(seedPage())
        val editor = editor()
        editor.beforeRestoration = { awaitCancellation() }
        click("editor-tab-3")
        click("mock-run")
        click("ai-cancel")
        awaitEnabled("mock-run")
        val notice = ui.activity.getString(R.string.mock_cancelled)
        ui.onNodeWithTag("ai-feedback").assertIsDisplayed().assertTextEquals(notice)
        ui.activityRule.scenario.recreate()
        awaitEnabled("ai-open-settings")
        ui.onNodeWithText(notice).assertDoesNotExist()
        ui.onNodeWithTag("ai-open-settings").performScrollTo().performClick()
        click("settings-back")
        awaitEnabled("ai-open-settings")
        ui.onNodeWithText(notice).assertDoesNotExist()
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        awaitEnabled("editor-tab-3")
        ui.onNodeWithText(notice).assertDoesNotExist()
    }

    @Test fun mockRejectThenApplyAndCommit() {
        val page=seedPage()
        open(page)
        click("editor-tab-3")
        click("mock-run")
        awaitEnabled("compare-more")
        ui.onNodeWithTag("compare-mock-banner").assertIsDisplayed()
        ui.onNodeWithTag("compare-slide-toggle").assertIsOff().performClick()
        ui.onNodeWithTag("compare-handle").assertExists()
        ui.onNodeWithTag("compare-handle").performTouchInput { swipe(center, center + Offset(30f, 0f)) }
        click("compare-more")
        click("compare-reprocess")
        val discardTitle = InstrumentationRegistry.getInstrumentation().targetContext
            .getString(R.string.compare_mock_discard_title)
        ui.onNodeWithText(discardTitle).assertIsDisplayed()
        click("compare-continue")
        awaitEnabled("mock-apply")
        click("compare-more")
        click("compare-reprocess")
        click("compare-confirm-discard")
        awaitEnabled("editor-tab-3")
        ui.onNodeWithTag("mock-run").assertDoesNotExist()
        assertNull(runBlocking { data().documents.renderSnapshot(page).restoration })
        click("editor-tab-3")
        click("mock-run")
        click("mock-apply")
        awaitEnabled("editor-undo")
        assertNull(runBlocking { data().documents.renderSnapshot(page).restoration })
        val saved = checkNotNull(editor().state.value.snapshot)
        assertEquals("MOCK", saved.restoration?.actualBackend)
        click("editor-undo")
        awaitEnabled("editor-redo")
        click("editor-redo")
        awaitEnabled("editor-undo")
        click("editor-back")
        click("editor-continue")
        click("editor-back")
        click("editor-save")
        awaitEnabled("page-"+page)
        assertEquals("MOCK",runBlocking { data().documents.renderSnapshot(page).restoration?.actualBackend })
    }

    @Test fun cropCancelAndNavigatePages() {
        val page = seedPage(2)
        open(page)
        ui.onNodeWithTag("editor-previous").assertIsNotEnabled()
        enterGeometry()
        click("geometry-rotate")
        click("editor-rotate")
        click("geometry-undo")
        click("geometry-back")
        awaitEnabled("editor-done")
        ui.onNodeWithTag("editor-undo").assertIsNotEnabled()
        click("editor-next")
        awaitEnabled("editor-done")
        awaitEnabled("editor-previous")
        ui.onNodeWithTag("editor-next").assertIsNotEnabled()
        click("editor-previous")
        awaitEnabled("editor-next")
        click("editor-done")
        awaitEnabled("page-" + page)
        assertEquals(80, currentWidth(page))
    }

    @Test fun dirtyPageNavigationSaveDiscardContinue() {
        val page = seedPage(2)
        open(page)
        fun rotate() {
            enterGeometry()
            click("geometry-rotate")
            click("editor-rotate")
            click("geometry-back")
            awaitEnabled("editor-undo")
        }
        rotate()
        click("editor-next")
        click("editor-continue")
        awaitEnabled("editor-undo")
        assertEquals(80, currentWidth(page))
        click("editor-next")
        click("editor-save")
        awaitEnabled("editor-previous")
        assertEquals(120, currentWidth(page))
        click("editor-previous")
        awaitEnabled("editor-next")
        rotate()
        click("editor-next")
        click("editor-discard")
        awaitEnabled("editor-previous")
        assertEquals(120, currentWidth(page))
        click("editor-done")
        awaitEnabled("page-" + page)
    }

    private fun awaitThumbnails(filters: List<PageFilter> = PageFilter.entries) {
        ui.waitUntil(20_000) {
            filters.all {
                ui.onAllNodesWithTag("filter-thumbnail-$it", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
        }
        ui.waitForIdle()
    }

    @Test fun partialThumbnailsRestartOnRevisionChangeAndReuseCompletedPixels() {
        val page = seedPage()
        open(page)
        val editor = editor()
        val renderer = data().renderer
        val paused = AtomicInteger()
        val renders = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        renderer.onLayerRender = { if (it.maxEdge == 160) renders.incrementAndGet() }
        editor.beforeFilterRender = {
            if (it == PageFilter.GRAYSCALE || it == PageFilter.BLACK_WHITE) {
                paused.incrementAndGet()
                withContext(NonCancellable) { release.await() }
            }
        }
        try {
            click("editor-tab-2")
            awaitThumbnails(listOf(PageFilter.ORIGINAL, PageFilter.ENHANCE))
            ui.waitUntil(20_000) { paused.get() == 2 }
            assertEquals(2, renders.get())
            editor.beforeFilterRender = {}
            click("filter-GRAYSCALE")
            awaitEnabled("filter-GRAYSCALE")
            ui.onNodeWithTag("filter-GRAYSCALE").assertIsSelected()
            release.complete(Unit)
            awaitThumbnails()
            for (filter in listOf(PageFilter.ENHANCE, PageFilter.ORIGINAL, PageFilter.BLACK_WHITE)) {
                ui.onNodeWithTag("filter-thumbnail-$filter", useUnmergedTree = true)
                    .performScrollTo().performTouchInput { click(center) }
                awaitEnabled("filter-$filter")
                ui.onNodeWithTag("filter-$filter").assertIsSelected()
            }
            awaitThumbnails()
            assertEquals(4, renders.get())
            val snapshot = checkNotNull(editor.state.value.renderInput)
            assertEquals(PageFilter.BLACK_WHITE, Adjustment.parse(snapshot.adjustment?.parametersJson).filter)
            val expected = runBlocking { renderer.render(snapshot, RenderSpec(1440)) }
            try {
                ui.waitUntil(20_000) { expected.sameAs(checkNotNull(editor.state.value.bitmap)) }
            } finally {
                expected.recycle()
            }
        } finally {
            release.complete(Unit)
            editor.beforeFilterRender = {}
            renderer.onLayerRender = null
        }
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        click("editor-done")
        awaitEnabled("page-$page")
        val saved = runBlocking { data().documents.renderSnapshot(page) }
        assertEquals(PageFilter.BLACK_WHITE, Adjustment.parse(saved.adjustment?.parametersJson).filter)
    }

    @Test fun adjustmentResetAndFilterUndoRedo() {
        val page = seedPage()
        open(page)
        click("editor-tab-2")
        click("filter-GRAYSCALE")
        awaitEnabled("filter-GRAYSCALE")
        click("editor-undo")
        ui.onNodeWithTag("filter-ORIGINAL").assertIsSelected()
        click("editor-redo")
        ui.onNodeWithTag("filter-GRAYSCALE").assertIsSelected()
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        click("editor-undo")
        click("editor-redo")
        awaitEnabled("editor-undo")
        click("editor-tab-1")
        fun setSlider(tag: String) {
            awaitEnabled(tag)
            ui.onNodeWithTag(tag).performTouchInput { swipe(center, Offset(width * .8f, center.y)) }
        }
        setSlider("adjust-slider-" + R.string.editor_brightness)
        setSlider("adjust-slider-" + R.string.editor_contrast)
        click("adjust-reset")
        ui.onNodeWithTag("adjust-reset").assertIsNotEnabled()
        click("editor-undo")
        awaitEnabled("adjust-reset")
        click("editor-redo")
        click("editor-back")
        awaitEnabled("editor-undo")
        click("editor-done")
        awaitEnabled("page-" + page)
        val a = runBlocking { Adjustment.parse(data().documents.renderSnapshot(page).adjustment?.parametersJson) }
        assertEquals(Adjustment(filter = PageFilter.GRAYSCALE), a)
    }

    @Test fun workspaceControlsAndCanvasRemainReachable() {
        val page = seedPage(width = 1800, height = 2400)
        val capture = InstrumentationRegistry.getArguments().getString("comparisonScreenshots") == "true"
        val directory = File(ui.activity.cacheDir, "comparison-screenshots")
        if (capture) directory.mkdirs()
        val frameDurations = mutableListOf<Long>()
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            val nanos = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            if (nanos > 0) frameDurations.add(nanos)
        }
        val samples = mutableListOf("screen,ready_ms,pss_kib")
        fun observe(screen: String, readyFrom: Long) {
            if (!capture) return
            val memory = Debug.MemoryInfo().also(Debug::getMemoryInfo)
            samples.add("$screen,${SystemClock.elapsedRealtime() - readyFrom},${memory.totalPss}")
            val image = if (screen == "s11-workspace") {
                ui.awaitScreenshotFrames(screen)
                checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
            } else {
                ui.onRoot().captureToImage().asAndroidBitmap()
            }
            try {
                File(directory, "$screen.png").outputStream().use {
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                image.recycle()
            }
        }
        fun back() = ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        if (capture) ui.runOnIdle {
            ui.activity.window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper()))
        }
        try {
            var started = SystemClock.elapsedRealtime()
            open(page)
            awaitEnabled("editor-tab-0")
            val tools = ui.onNodeWithTag("editor-main-tools", useUnmergedTree = true)
            tools.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.HorizontalScrollAxisRange))
            val toolbar = tools.fetchSemanticsNode().boundsInRoot
            val targets = List(5) { index ->
                ui.onNodeWithTag("editor-tab-$index").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            }
            val minimumTarget = with(ui.density) { 48.dp.toPx() } - 1
            for (target in targets) {
                assertTrue(target.width >= minimumTarget && target.height >= minimumTarget)
                assertTrue(target.left >= toolbar.left && target.right <= toolbar.right)
            }
            targets.zipWithNext().forEach { (left, right) -> assertTrue(left.right <= right.left) }
            val brushTitle = ui.activity.getString(R.string.brush_title)
            val brushReason = ui.activity.getString(R.string.brush_requires_result)
            val brushTab = ui.onNodeWithTag("editor-tab-4").assertIsNotEnabled()
            brushTab.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            brushTab.assert(SemanticsMatcher("brush contentDescription contains $brushTitle") { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { brushTitle in it } == true
            })
            brushTab.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, brushReason))
            brushTab.assert(SemanticsMatcher("disabled brush advertises no custom click label") { node ->
                node.config.getOrNull(SemanticsActions.OnClick)?.label == null
            })
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            val canvas = ui.onNodeWithTag("editor-canvas")
            val minimumCanvas = with(ui.density) { 96.dp.toPx() } - 1
            fun assertCanvas() {
                val bounds = canvas.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue("Expected 96dp canvas in $bounds", bounds.height >= minimumCanvas && bounds.width >= minimumCanvas)
            }
            assertCanvas()
            observe("s05-workspace", started)

            val bottomBeforeHint = ui.onNodeWithTag("workspace-bottom").fetchSemanticsNode().boundsInRoot.height
            val canvasBeforeHint = ui.onNodeWithTag("workspace-visual-canvas").fetchSemanticsNode().boundsInRoot.height
            brushTab.performTouchInput { click(center) }
            val hintNode = ui.onNodeWithText(brushReason).assertIsDisplayed()
            val hintBounds = hintNode.fetchSemanticsNode().boundsInRoot
            val bottomBounds = ui.onNodeWithTag("workspace-bottom").fetchSemanticsNode().boundsInRoot
            assertTrue("Expected Snackbar above bottom bar (${hintBounds.bottom} <= ${bottomBounds.top})", hintBounds.bottom <= bottomBounds.top + 1f)
            ui.onNodeWithTag("brush-canvas").assertDoesNotExist()
            assertEquals(bottomBeforeHint, bottomBounds.height, 1f)
            assertEquals(canvasBeforeHint, ui.onNodeWithTag("workspace-visual-canvas").fetchSemanticsNode().boundsInRoot.height, 1f)

            started = SystemClock.elapsedRealtime()
            enterGeometry()
            ui.onNodeWithTag("geometry-back").assertIsDisplayed()
            ui.onNodeWithTag("geometry-restore-source").assertIsDisplayed()
            observe("s06-workspace", started)
            click("geometry-back")

            started = SystemClock.elapsedRealtime()
            click("editor-tab-1")
            awaitEnabled("adjust-slider-" + R.string.editor_brightness)
            ui.onNodeWithTag("adjust-reset").assertIsDisplayed()
            assertCanvas()
            observe("s07-workspace", started)
            click("editor-back")

            started = SystemClock.elapsedRealtime()
            click("editor-tab-2")
            awaitEnabled("filter-GRAYSCALE")
            awaitThumbnails()
            assertCanvas()
            observe("s08-workspace", started)
            back()

            started = SystemClock.elapsedRealtime()
            click("editor-tab-3")
            awaitEnabled("ai-open-settings")
            observe("s11-workspace", started)
            back()
        } finally {
            if (capture) {
                val frames = ui.runOnIdle {
                    ui.activity.window.removeOnFrameMetricsAvailableListener(listener)
                    frameDurations.sorted()
                }
                File(directory, "workspace-baseline.csv").writeText(samples.joinToString("\n", postfix = "\n"))
                File(directory, "workspace-frame-nanos.txt").writeText(frames.joinToString("\n", postfix = "\n"))
            }
        }
        click("editor-done")
        awaitEnabled("page-" + page)
    }

    @Test fun zoomRequestsNativeResolution() {
        val page = seedPage(width = 1800, height = 2400)
        open(page)
        ui.onNodeWithTag("editor-tab-4").assertIsDisplayed().assertIsNotEnabled().assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                ui.activity.getString(R.string.brush_requires_result)
            )
        )
        ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
        ui.waitUntil(20_000) { ui.onAllNodesWithTag("editor-preview", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("editor-canvas").performTouchInput { doubleClick() }
        fun awaitNative() = ui.waitUntil(20_000) {
            ui.onAllNodesWithTag("editor-native-1800x2400", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        awaitNative()
        click("editor-tab-3")
        awaitEnabled("ai-open-settings")
        ui.onNodeWithTag("ai-open-settings").performScrollTo().performClick()
        click("settings-back")
        awaitEnabled("ai-open-settings")
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        awaitEnabled("editor-tab-2")
        awaitNative()
        click("editor-tab-2")
        awaitNative()
        click("filter-GRAYSCALE")
        awaitEnabled("filter-GRAYSCALE")
        ui.onNodeWithTag("filter-GRAYSCALE").assertIsSelected()
        awaitNative()
        fun centerRed(): Int {
            awaitNative()
            val pixels = ui.onNodeWithTag("editor-canvas").captureToImage().asAndroidBitmap()
            return Color.red(pixels.getPixel(pixels.width / 2, pixels.height / 2))
        }
        val gray = centerRed()
        assertTrue(gray in 180..220)
        click("filter-BLACK_WHITE")
        assertTrue(centerRed() > 245)
        click("editor-undo")
        assertEquals(gray, centerRed())
        click("editor-redo")
        assertTrue(centerRed() > 245)
        click("editor-undo")
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        awaitEnabled("editor-tab-1")
        click("editor-tab-1")
        awaitEnabled("adjust-slider-" + R.string.editor_brightness)
        awaitNative()
        val vm = editor()
        val entry = vm.state.value.draft
        ui.runOnIdle { vm.adjustment(Adjustment(brightness = -50)) }
        val darker = centerRed()
        assertTrue(darker < gray - 100)
        click("editor-undo")
        assertEquals(gray, centerRed())
        click("editor-redo")
        assertEquals(darker, centerRed())
        assertEquals(entry, vm.state.value.draft)
        click("editor-back")
        awaitNative()
        click("editor-done")
        awaitEnabled("page-" + page)
    }

    @Test fun invalidCropCanResumeOrDiscardWithoutTouchingTheDraft() {
        val page = seedPage(width = 800, height = 1200)
        open(page)
        val vm = editor()
        val entry = vm.state.value.draft
        enterGeometry()
        ui.runOnIdle {
            val crop = checkNotNull(vm.state.value.geometryEdit).session
            crop.drag(0, .92f, .92f, crop.preview().aspect)
            assertFalse(crop.canApply)
        }
        click("geometry-back")
        click("tool-continue")
        click("geometry-undo")
        click("geometry-redo")
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        click("tool-discard")
        awaitEnabled("editor-done")
        assertEquals(entry, runBlocking { data().documents.beginDraft(page) })
        assertFalse(vm.state.value.canUndo)
    }

    @Test fun cropAccessibilityActionOpensGeometry() {
        val page = seedPage()
        open(page)
        awaitEnabled("editor-tab-0")
        ui.onNodeWithTag("editor-tab-0").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        awaitGeometry()
        click("geometry-back")
        awaitEnabled("editor-done")
        click("editor-done")
        awaitEnabled("page-" + page)
        assertEquals(80, currentWidth(page))
    }

    @Test fun cropSessionAndUndoSurviveActivityRecreation() {
        val page = seedPage()
        open(page)
        enterGeometry()
        click("geometry-rotate")
        click("editor-rotate")
        awaitEnabled("geometry-undo")
        assertEquals(80, currentWidth(page))

        ui.activityRule.scenario.recreate()
        awaitGeometry()
        click("geometry-undo")
        click("geometry-redo")
        click("geometry-back")
        awaitEnabled("editor-undo")
        click("editor-done")
        awaitEnabled("page-" + page)
        assertEquals(120, currentWidth(page))
    }

    @Test fun freshEditorRestoresSavedEditsAndDropsUnconfirmedCrop() {
        val page = seedPage()
        open(page)
        click("editor-tab-2")
        click("filter-GRAYSCALE")
        ui.waitUntil(20_000) {
            ui.onAllNodes(hasTestTag("filter-GRAYSCALE") and isSelected()).fetchSemanticsNodes().isNotEmpty()
        }
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        enterGeometry()
        click("geometry-rotate")
        click("editor-rotate")
        awaitEnabled("geometry-undo")

        ui.activityRule.scenario.recreateWithoutRetainedViewModels()
        awaitEnabled("editor-tab-0")
        ui.onNodeWithTag("geometry-canvas").assertDoesNotExist()
        val recovered = ui.activity.getString(R.string.editor_recovered)
        val notice = ui.onNodeWithText(recovered).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val tools = ui.onNodeWithTag("editor-main-tools", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("Recovery notice must stay above the main tools", notice.bottom <= tools.top)
        enterGeometry()
        ui.onNodeWithTag("geometry-undo").assertIsNotEnabled()
        click("geometry-back")
        click("editor-done")
        awaitEnabled("page-$page")
        assertEquals(80, currentWidth(page))
        assertEquals(PageFilter.GRAYSCALE, runBlocking {
            Adjustment.parse(data().documents.renderSnapshot(page).adjustment?.parametersJson).filter
        })
    }

    @Test fun geometryPanelsKeepToolbarFixedAndComposeEdits() {
        val page = seedPage()
        open(page)
        enterGeometry()
        val tools = ui.onNodeWithTag("geometry-tools", useUnmergedTree = true)
        val initialToolbar = tools.getUnclippedBoundsInRoot()
        listOf("rotate", "flip", "straighten", "ratio").forEach {
            ui.onNodeWithTag("geometry-$it").assertIsDisplayed()
        }
        ui.onNodeWithTag("geometry-perspective").assertDoesNotExist()
        ui.onNodeWithTag("geometry-ratio-perspective").assertDoesNotExist()
        ui.onNodeWithTag("geometry-panel").assertDoesNotExist()
        click("geometry-rotate")
        click("editor-rotate")
        click("editor-rotate")
        ui.onNodeWithTag("editor-rotate").assertIsDisplayed()
        click("geometry-rotate-left")
        click("geometry-flip")
        click("geometry-flip-horizontal")
        click("geometry-flip-vertical")
        ui.onNodeWithTag("geometry-flip-horizontal").assertIsDisplayed()
        click("geometry-ratio")
        CropRatio.entries.forEach {
            ui.onNodeWithTag("geometry-ratio-${it.name.lowercase()}").assertIsDisplayed()
        }
        click("geometry-collapse")
        ui.onNodeWithTag("geometry-panel").assertDoesNotExist()
        click("geometry-ratio")
        ui.onNodeWithTag("geometry-ratio-perspective").assertIsSelected()
        click("geometry-ratio-perspective")
        ui.onNodeWithTag("geometry-ratio-perspective").assertIsSelected()
        ui.onNodeWithTag("geometry-ratio-free").assertIsNotSelected()
        click("geometry-ratio-free")
        ui.onNodeWithTag("geometry-ratio-free").assertIsSelected()
        click("geometry-ratio-perspective")
        ui.onNodeWithTag("geometry-ratio-perspective").assertIsSelected()
        ui.onNodeWithTag("geometry-ratio-square").assertIsNotSelected()
        click("geometry-ratio-square")
        ui.onNodeWithTag("geometry-ratio-square").assertIsSelected()
        ui.onNodeWithTag("geometry-ratio-perspective").assertIsNotSelected()
        assertEquals(initialToolbar, tools.getUnclippedBoundsInRoot())

        click("geometry-straighten")
        ui.onNodeWithTag("straighten-reset").assertIsNotEnabled()
        val ruler = ui.onNodeWithTag("straighten-angle")
        for (value in listOf(4.14f, -12.76f, 6.05f, 7.16f)) {
            ruler.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(value)) }
            ui.onNodeWithTag("geometry-canvas").assertIsDisplayed()
            ui.onNodeWithTag("geometry-back").assertIsEnabled()
        }
        ruler.assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo,
            androidx.compose.ui.semantics.ProgressBarRangeInfo(7.2f, -15f..15f, 299)))
        click("straighten-reset")
        ui.onNodeWithTag("straighten-reset").assertIsNotEnabled()
        ruler.assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo,
            androidx.compose.ui.semantics.ProgressBarRangeInfo(0f, -15f..15f, 299)))
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithTag("geometry-panel").assertDoesNotExist()
        assertEquals(initialToolbar, tools.getUnclippedBoundsInRoot())
        click("geometry-back")
        awaitEnabled("editor-undo")
        click("editor-done")
        awaitEnabled("page-$page")
        val output = runBlocking { data().documents.renderSnapshot(page).geometry }
        assertEquals(output.width, output.height)
        assertTrue(output.width in 1..80)
    }

    @Test fun cropCornerGrabsInCanvasMarginAndMagnifierFollowsPress() {
        val page = seedPage()
        open(page)
        enterGeometry()
        click("geometry-ratio")
        click("geometry-ratio-free")
        click("geometry-collapse")
        val canvas = ui.onNodeWithTag("geometry-canvas")
        var expectedWidth = 0
        canvas.performTouchInput {
            val image = fittedGeometryImage(Size(width.toFloat(), height.toFloat()), 80f / 120f, 24.dp.toPx())
            expectedWidth = (80f * (1f - 20.dp.toPx() / image.width)).roundToInt()
            down(image.topLeft - Offset(12.dp.toPx(), 12.dp.toPx()))
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val magnifying = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
            context.getString(R.string.geometry_corner_magnifying))
        canvas.assert(magnifying)
        canvas.performTouchInput {
            moveBy(Offset(20.dp.toPx(), 26.dp.toPx()))
            up()
        }
        canvas.assert(!magnifying)
        click("geometry-back")
        click("editor-done")
        awaitEnabled("page-$page")
        assertEquals(expectedWidth, currentWidth(page))
    }

    @Test fun cropReopensWithOuterPixelsAndCanRestoreAfterActivityRecreation() {
        val page = seedPage(width = 800, height = 1200)
        open(page)
        enterGeometry()
        click("geometry-ratio")
        click("geometry-ratio-free")
        click("geometry-collapse")
        val canvas = ui.onNodeWithTag("geometry-canvas")
        canvas.performTouchInput {
            val image = fittedGeometryImage(Size(width.toFloat(), height.toFloat()), 800f / 1200f, 24.dp.toPx())
            down(image.topLeft)
            moveTo(image.topLeft + Offset(image.width * .25f, image.height * .2f))
            up()
        }
        click("geometry-back")
        click("editor-done")
        awaitEnabled("page-$page")
        assertEquals(600, currentWidth(page))
        click("page-$page")
        awaitEnabled("editor-done")
        ui.activityRule.scenario.recreate()
        awaitEnabled("editor-done")
        enterGeometry()
        click("geometry-ratio")
        click("geometry-ratio-free")
        click("geometry-collapse")
        canvas.performTouchInput {
            val image = fittedGeometryImage(Size(width.toFloat(), height.toFloat()), 800f / 1200f, 24.dp.toPx())
            down(image.topLeft + Offset(image.width * .25f, image.height * .2f))
            moveTo(image.topLeft + Offset(image.width * .1f, image.height * .1f))
            up()
        }
        click("geometry-back")
        click("editor-done")
        awaitEnabled("page-$page")
        assertEquals(720, currentWidth(page))
        click("page-$page")
        awaitEnabled("editor-done")
        enterGeometry()
        click("geometry-ratio")
        click("geometry-ratio-free")
        click("geometry-collapse")
        canvas.performTouchInput {
            pinch(percentOffset(.34f, .5f), percentOffset(.12f, .5f),
                percentOffset(.60f, .5f), percentOffset(.94f, .5f))
        }
        canvas.performTouchInput { swipe(center, center + Offset(18.dp.toPx(), 12.dp.toPx())) }
        click("geometry-back")
        awaitEnabled("editor-done")
        ui.onNodeWithTag("editor-undo").assertIsNotEnabled()
        enterGeometry()
        ui.onNodeWithTag("geometry-undo").assertIsNotEnabled()
        ui.onNodeWithTag("geometry-redo").assertIsNotEnabled()
        click("geometry-restore-source")
        click("geometry-undo")
        click("geometry-redo")
        click("geometry-undo")
        ui.onNodeWithTag("geometry-undo").assertIsNotEnabled()
        click("geometry-back")
        awaitEnabled("editor-done")
        ui.onNodeWithTag("editor-undo").assertIsNotEnabled()
        enterGeometry()
        click("geometry-restore-source")
        click("geometry-back")
        click("editor-done")
        awaitEnabled("page-$page")
        assertEquals(800, currentWidth(page))
    }

    @Test fun cropUndoRedoAreIndependentAndGroupCornerAndRulerGestures() {
        val page = seedPage(width = 800, height = 1200)
        open(page)
        enterGeometry()
        val undo = ui.onNodeWithTag("geometry-undo")
        val redo = ui.onNodeWithTag("geometry-redo")
        undo.assertIsDisplayed().assertIsNotEnabled()
        redo.assertIsDisplayed().assertIsNotEnabled()
        ui.onNodeWithTag("geometry-restore-source").assertIsDisplayed()
        ui.onNodeWithTag("geometry-canvas").performTouchInput {
            val image = fittedGeometryImage(Size(width.toFloat(), height.toFloat()), 800f / 1200f, 24.dp.toPx())
            down(image.topLeft)
            moveTo(image.topLeft + Offset(image.width * .1f, image.height * .08f))
            moveTo(image.topLeft + Offset(image.width * .2f, image.height * .16f))
            up()
        }
        click("geometry-undo")
        undo.assertIsNotEnabled()
        click("geometry-redo")
        redo.assertIsNotEnabled()
        click("geometry-straighten")
        val ruler = ui.onNodeWithTag("straighten-angle")
        ruler.performTouchInput { swipe(center, center - Offset(50.dp.toPx(), 0f)) }
        click("geometry-undo")
        ruler.assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo,
            androidx.compose.ui.semantics.ProgressBarRangeInfo(0f, -15f..15f, 299)))
        click("geometry-undo")
        undo.assertIsNotEnabled()
        click("geometry-redo")
        click("geometry-redo")
        redo.assertIsNotEnabled()
        click("geometry-undo")
        click("geometry-flip")
        click("geometry-flip-horizontal")
        redo.assertIsNotEnabled()
        click("geometry-undo")
        click("geometry-undo")
        click("geometry-back")
        awaitEnabled("editor-done")
        ui.onNodeWithTag("editor-undo").assertIsNotEnabled()
        assertEquals(800, currentWidth(page))
    }

    @Test fun recreateActivityKeepsSavedDraftAndSelectedDocument() {
        val page=seedPage()
        open(page)
        enterGeometry()
        click("geometry-rotate")
        click("editor-rotate")
        click("geometry-back")
        awaitEnabled("editor-undo")
        ui.activityRule.scenario.recreate()
        awaitEnabled("editor-done")
        click("editor-done")
        awaitEnabled("page-"+page)
        assertEquals(120,currentWidth(page))
    }

    private val entryColor = Color.rgb(37, 113, 192)

    private fun assertEntryPixels(tag: String, expected: Int = entryColor) {
        val bitmap = ui.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        try {
            val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height * 4 / 10)
            assertEquals(Color.red(expected).toDouble(), Color.red(pixel).toDouble(), 5.0)
            assertEquals(Color.green(expected).toDouble(), Color.green(pixel).toDouble(), 5.0)
            assertEquals(Color.blue(expected).toDouble(), Color.blue(pixel).toDouble(), 5.0)
        } finally {
            bitmap.recycle()
        }
    }

    private fun awaitGridPixels(page: String) {
        click("document-${checkNotNull(documentId)}")
        val card = "page-$page"
        awaitEnabled(card)
        ui.waitUntil(20_000) {
            try {
                assertEntryPixels(card)
                true
            } catch (_: AssertionError) {
                false
            }
        }
    }

    private fun entryFrame(): WorkspaceVisualBounds {
        val read = ui.onNodeWithTag("workspace-visual-canvas").fetchSemanticsNode().config[WorkspaceVisualBoundsKey]
        return ui.runOnIdle { read() }
    }

    @Test fun s04DrawnThumbnailSurvivesAllEntryStagesAndIsReplacedInPlace() {
        val page = seedPage(width = 1123, height = 1911, color = entryColor, finePrint = true)
        awaitGridPixels(page)
        val editor = editor()
        val stages = listOf(EditorPreviewStage.DRAFT, EditorPreviewStage.SNAPSHOT, EditorPreviewStage.BITMAP)
        val entered = stages.associateWith { CompletableDeferred<Unit>() }
        val release = stages.associateWith { CompletableDeferred<Unit>() }
        val draws = mutableListOf<Pair<Long, EditorEntryDraw>>()
        val capture = InstrumentationRegistry.getArguments().getString("comparisonScreenshots") == "true"
        val directory = File(ui.activity.cacheDir, "comparison-screenshots")
        fun screenshot(name: String) {
            if (!capture) return
            directory.mkdirs()
            val image = ui.onRoot().captureToImage().asAndroidBitmap()
            try {
                File(directory, "$name.png").outputStream().use {
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                image.recycle()
            }
        }

        editor.beforePreview = { stage ->
            entered[stage]?.complete(Unit)
            release[stage]?.await()
        }
        editor.onEntryDraw = { draws.add(SystemClock.elapsedRealtime() to it) }
        try {
            screenshot("p1a-s04-before")
            val started = SystemClock.elapsedRealtime()
            ui.onNodeWithTag("page-$page").performClick()
            var first: WorkspaceVisualBounds? = null
            for (stage in stages) {
                ui.waitUntil(20_000) { entered.getValue(stage).isCompleted }
                ui.onNodeWithTag("editor-entry-preview").assertIsDisplayed()
                assertEntryPixels("workspace-visual-canvas")
                val frame = entryFrame()
                assertEquals(1, frame.layers)
                assertEquals((1123f * 512 / 1911).roundToInt().toDouble(), frame.detail.toDouble(), 1.0)
                val image = checkNotNull(frame.image)
                assertEquals(1123.0 / 1911.0, image.width.toDouble() / image.height, .001)
                val baseline = first
                if (baseline == null) {
                    first = frame
                    screenshot("p1a-s05-first-image")
                } else {
                    assertEquals(baseline.image, frame.image)
                    assertEquals(baseline.viewport, frame.viewport)
                    assertEquals(baseline.bottomHeight, frame.bottomHeight)
                }
                (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsNotEnabled() }
                ui.onNodeWithTag("editor-done").assertIsNotEnabled()
                ui.runOnIdle {
                    editor.setPanel(EditorPanel.AI)
                    editor.finish(true)
                    assertNull(editor.state.value.bitmap)
                }
                if (stage == EditorPreviewStage.BITMAP) {
                    ui.waitUntil(5_000) {
                        ui.onAllNodes(hasTestTag("editor-preview-progress")).fetchSemanticsNodes().isNotEmpty()
                    }
                    assertEntryPixels("workspace-visual-canvas")
                    screenshot("p1a-s05-slow")
                }
                release.getValue(stage).complete(Unit)
            }
            awaitEnabled("editor-done")
            ui.onNodeWithTag("editor-entry-preview").assertDoesNotExist()
            ui.onNodeWithTag("editor-preview-progress").assertDoesNotExist()
            assertEntryPixels("workspace-visual-canvas")
            val ready = entryFrame()
            val baseline = checkNotNull(first)
            assertEquals(baseline.image, ready.image)
            assertEquals(baseline.viewport, ready.viewport)
            assertEquals(baseline.bottomHeight, ready.bottomHeight)
            assertTrue(ready.detail > baseline.detail)
            val samples = ui.runOnIdle { draws.toList() }
            val firstImage = samples.indexOfFirst { it.second.temporary && it.second.image != null }
            assertTrue(firstImage >= 0)
            assertTrue(samples.drop(firstImage).all { (_, draw) -> draw.image != null })
            assertTrue(samples.drop(firstImage).any { (_, draw) -> !draw.temporary && draw.detail > baseline.detail })
            screenshot("p1a-s05-ready")
            if (capture) File(directory, "p1a-entry-draws.csv").writeText(
                "ms_after_click,temporary,width,left,top,right,bottom\n" +
                    samples.joinToString("\n", postfix = "\n") { (time, draw) ->
                        val bounds = draw.image
                        "${time - started},${draw.temporary},${draw.detail}," +
                            "${bounds?.left},${bounds?.top},${bounds?.right},${bounds?.bottom}"
                    }
            )
        } finally {
            editor.onEntryDraw = null
            editor.beforePreview = {}
            release.values.forEach { it.complete(Unit) }
        }
    }

    @Test fun s04FastEntryUsesCommittedCropRotationAndRestorationPixels() {
        val page = seedPage(width = 1133, height = 1589, color = Color.YELLOW)
        val source = data()
        runBlocking {
            val initial = source.documents.renderSnapshot(page)
            val cropped = GeometryEdits.crop(initial.geometry, .12f, .14f, .88f, .84f)
            val geometry = GeometryEdits.rotateRight(cropped)
            val draft = source.documents.saveEditorChange(source.documents.beginDraft(page), geometry, null)
            val bytes = ByteArrayOutputStream().use { out ->
                val image = Bitmap.createBitmap(geometry.width, geometry.height, Bitmap.Config.ARGB_8888)
                try {
                    image.eraseColor(entryColor)
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, out))
                } finally {
                    image.recycle()
                }
                out.toByteArray()
            }
            val asset = source.assets.ingest("RESTORATION") { ByteArrayInputStream(bytes) }
            val restored = source.documents.applyRestorationCandidate(draft, draft.workingRevisionId,
                RestorationRow("p1a-$page", geometry.id, initial.page.sourceAssetId, asset.id,
                    "ci-synthetic", "1", "hash", "{}", "CPU", geometry.width, geometry.height, true))
            source.documents.commitDraft(page, restored.token, restored.generation)
        }
        awaitGridPixels(page)
        val editor = editor()
        val draws = mutableListOf<EditorEntryDraw>()
        editor.onEntryDraw = { draws.add(it) }
        try {
            click("page-$page")
            awaitEnabled("editor-done")
            val frame = entryFrame()
            val samples = ui.runOnIdle { draws.toList() }
            // A fast render may coalesce the two states into a single official draw.
            assertTrue(samples.any { it.image != null && !it.temporary })
            val first = samples.indexOfFirst { it.image != null }
            assertTrue(samples.drop(first).all { it.image == frame.image })
            val image = checkNotNull(frame.image)
            assertTrue(image.width > image.height)
            assertEntryPixels("workspace-visual-canvas")
            ui.onNodeWithTag("editor-preview-progress").assertDoesNotExist()
            click("editor-back")
            awaitEnabled("page-$page")
            click("page-$page")
            awaitEnabled("editor-done")
            assertEntryPixels("workspace-visual-canvas")
        } finally {
            editor.onEntryDraw = null
        }
    }

    @Test fun s04RecoveredDraftRejectsThumbnailAndPreviewFailureCanRetry() {
        val page = seedPage(width = 901, height = 1401, color = entryColor)
        val source = data()
        val working = runBlocking {
            val snapshot = source.documents.renderSnapshot(page)
            source.documents.saveEditorChange(source.documents.beginDraft(page),
                GeometryEdits.rotateRight(snapshot.geometry), null)
        }
        awaitGridPixels(page)
        val editor = editor()
        val bitmapStarted = CompletableDeferred<Unit>()
        val fail = CompletableDeferred<Unit>()
        editor.beforePreview = {
            if (it == EditorPreviewStage.BITMAP) {
                bitmapStarted.complete(Unit)
                fail.await()
                error("Injected entry render failure")
            }
        }
        val draws = mutableListOf<EditorEntryDraw>()
        editor.onEntryDraw = { draws.add(it) }
        try {
            click("page-$page")
            ui.waitUntil(20_000) { bitmapStarted.isCompleted }
            ui.onNodeWithTag("editor-entry-preview").assertDoesNotExist()
            ui.onNodeWithTag("editor-preview-progress").assertIsDisplayed()
            ui.onNodeWithTag("editor-done").assertIsNotEnabled()
            assertEquals(working.workingRevisionId, editor.state.value.snapshot?.revision?.id)
            assertTrue(ui.runOnIdle { draws.none { it.image != null } })
            fail.complete(Unit)
            awaitEnabled("editor-preview-retry")
            ui.onNodeWithTag("editor-entry-preview").assertDoesNotExist()
            editor.beforePreview = {}
            click("editor-preview-retry")
            awaitEnabled("editor-done")
            val image = checkNotNull(entryFrame().image)
            assertTrue(image.width > image.height)
            assertEntryPixels("workspace-visual-canvas")
        } finally {
            editor.onEntryDraw = null
            editor.beforePreview = {}
            fail.complete(Unit)
        }
    }

    @Test fun s04ThumbnailFailureUsesNormalPreviewLoading() {
        val page = seedPage(width = 825, height = 1209, color = entryColor)
        val renderer = data().renderer
        val editor = editor()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        renderer.onLayerRender = {
            if (it.maxEdge == 512) error("Injected thumbnail failure")
        }
        editor.beforePreview = {
            if (it == EditorPreviewStage.BITMAP) {
                entered.complete(Unit)
                release.await()
            }
        }
        try {
            click("document-${checkNotNull(documentId)}")
            ui.waitUntil(20_000) {
                ui.onAllNodes(hasText(ui.activity.getString(R.string.preview_failed))).fetchSemanticsNodes().isNotEmpty()
            }
            click("page-$page")
            ui.waitUntil(20_000) { entered.isCompleted }
            ui.onNodeWithTag("editor-entry-preview").assertDoesNotExist()
            ui.onNodeWithTag("editor-preview-progress").assertIsDisplayed()
            release.complete(Unit)
            awaitEnabled("editor-done")
            assertEntryPixels("workspace-visual-canvas")
        } finally {
            renderer.onLayerRender = null
            editor.beforePreview = {}
            release.complete(Unit)
        }
    }

    @Test fun s04RejectsAlreadyDrawnThumbnailAfterCommittedRevisionChanges() {
        val page = seedPage(width = 995, height = 1481, color = entryColor)
        awaitGridPixels(page)
        val source = data()
        val editor = editor()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        editor.beforePreview = {
            if (it == EditorPreviewStage.BITMAP) {
                entered.complete(Unit)
                release.await()
            }
        }
        val draws = mutableListOf<EditorEntryDraw>()
        editor.onEntryDraw = { draws.add(it) }
        try {
            val click = ui.onNodeWithTag("page-$page").fetchSemanticsNode().config[SemanticsActions.OnClick]
            // Hold UI publication in this test so the tap sees the old, already drawn raster.
            ui.runOnIdle {
                runBlocking {
                    val old = source.documents.renderSnapshot(page)
                    val draft = source.documents.saveEditorChange(source.documents.beginDraft(page),
                        GeometryEdits.rotateRight(old.geometry), null)
                    source.documents.commitDraft(page, draft.token, draft.generation)
                }
                check(click.action?.invoke() == true)
            }
            ui.waitUntil(20_000) { entered.isCompleted }
            ui.onNodeWithTag("editor-entry-preview").assertDoesNotExist()
            ui.onNodeWithTag("editor-preview-progress").assertIsDisplayed()
            assertTrue(ui.runOnIdle { draws.none { it.temporary } })
            release.complete(Unit)
            awaitEnabled("editor-done")
            val image = checkNotNull(entryFrame().image)
            assertTrue(image.width > image.height)
        } finally {
            editor.onEntryDraw = null
            editor.beforePreview = {}
            release.complete(Unit)
        }
    }

    @Test fun s04EntryThumbnailIsDroppedOnRecreateAndLateFailureRemainsRetryable() {
        val page = seedPage(width = 897, height = 1409, color = entryColor)
        awaitGridPixels(page)
        val editor = editor()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        editor.beforePreview = {
            if (it == EditorPreviewStage.BITMAP) {
                entered.complete(Unit)
                release.await()
                error("Injected failure after configuration change")
            }
        }
        try {
            click("page-$page")
            ui.waitUntil(20_000) { entered.isCompleted }
            ui.onNodeWithTag("editor-entry-preview").assertIsDisplayed()
            assertEntryPixels("workspace-visual-canvas")
            ui.activityRule.scenario.recreate()
            ui.onNodeWithTag("editor-entry-preview").assertDoesNotExist()
            ui.onNodeWithTag("editor-preview-progress").assertIsDisplayed()
            release.complete(Unit)
            awaitEnabled("editor-preview-retry")
            editor.beforePreview = {}
            click("editor-preview-retry")
            awaitEnabled("editor-done")
            assertEntryPixels("workspace-visual-canvas")
        } finally {
            editor.beforePreview = {}
            release.complete(Unit)
        }
    }

    @Test fun s04EntryPageSwitchAndExitKeepBottomChromeStable() {
        val firstPage = seedPage(count = 2)
        val docId = checkNotNull(documentId)
        val pages = runBlocking { data().documents.pages(docId).map { it.id } }
        assertEquals(2, pages.size)
        assertEquals(firstPage, pages[0])
        val secondPage = pages[1]

        click("document-$docId")
        awaitEnabled("page-$secondPage")

        val editor = editor()
        var enteredDraft = CompletableDeferred<Unit>()
        var releaseDraft = CompletableDeferred<Unit>()
        var enteredSnapshot = CompletableDeferred<Unit>()
        var releaseSnapshot = CompletableDeferred<Unit>()
        var enteredBitmap = CompletableDeferred<Unit>()
        var releaseBitmap = CompletableDeferred<Unit>()
        editor.beforePreview = { stage ->
            when (stage) {
                EditorPreviewStage.DRAFT -> {
                    enteredDraft.complete(Unit)
                    releaseDraft.await()
                }
                EditorPreviewStage.SNAPSHOT -> {
                    enteredSnapshot.complete(Unit)
                    releaseSnapshot.await()
                }
                EditorPreviewStage.BITMAP -> {
                    enteredBitmap.complete(Unit)
                    releaseBitmap.await()
                }
                else -> Unit
            }
        }

        fun assertLoadingChrome(expectedPosition: Int, brushReason: String, baselineBottom: Float?, baselineCanvas: Float?): Pair<Float, Float> {
            ui.onNodeWithTag("editor-page-count").assertIsDisplayed().assertIsNotEnabled()
                .assertTextEquals(ui.activity.getString(R.string.editor_page_count, expectedPosition, 2))
            ui.onNodeWithTag("editor-main-tools", useUnmergedTree = true).assertIsDisplayed()
            (0..4).forEach { ui.onNodeWithTag("editor-tab-$it").assertIsDisplayed().assertIsNotEnabled() }
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            ui.onNodeWithText(brushReason).assertDoesNotExist()
            ui.onNodeWithTag("brush-canvas").assertDoesNotExist()
            val bottom = ui.onNodeWithTag("workspace-bottom").fetchSemanticsNode().boundsInRoot.height
            val canvas = ui.onNodeWithTag("workspace-visual-canvas").fetchSemanticsNode().boundsInRoot.height
            if (baselineBottom != null && baselineCanvas != null) {
                assertEquals(baselineBottom, bottom, 1f)
                assertEquals(baselineCanvas, canvas, 1f)
            }
            return bottom to canvas
        }

        try {
            val brushReason = ui.activity.getString(R.string.brush_requires_result)
            ui.onNodeWithTag("page-$secondPage").performClick()

            ui.waitUntil(20_000) { enteredDraft.isCompleted }
            val (baselineBottom, baselineCanvas) = assertLoadingChrome(2, brushReason, null, null)

            releaseDraft.complete(Unit)
            ui.waitUntil(20_000) { enteredSnapshot.isCompleted }
            assertLoadingChrome(2, brushReason, baselineBottom, baselineCanvas)

            releaseSnapshot.complete(Unit)
            ui.waitUntil(20_000) { enteredBitmap.isCompleted }
            assertLoadingChrome(2, brushReason, baselineBottom, baselineCanvas)

            releaseBitmap.complete(Unit)
            awaitEnabled("editor-done")
            awaitEnabled("editor-previous")
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            assertEquals(baselineBottom, ui.onNodeWithTag("workspace-bottom").fetchSemanticsNode().boundsInRoot.height, 1f)
            assertEquals(baselineCanvas, ui.onNodeWithTag("workspace-visual-canvas").fetchSemanticsNode().boundsInRoot.height, 1f)

            ui.onNodeWithTag("editor-tab-4").performTouchInput { click(center) }
            val snackBounds = ui.onNodeWithText(brushReason).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val bottomBounds = ui.onNodeWithTag("workspace-bottom").fetchSemanticsNode().boundsInRoot
            assertTrue("Expected Snackbar above bottom bar (${snackBounds.bottom} <= ${bottomBounds.top})", snackBounds.bottom <= bottomBounds.top + 1f)
            ui.onNodeWithTag("brush-canvas").assertDoesNotExist()
            assertEquals(baselineBottom, bottomBounds.height, 1f)
            assertEquals(baselineCanvas, ui.onNodeWithTag("workspace-visual-canvas").fetchSemanticsNode().boundsInRoot.height, 1f)

            enteredDraft = CompletableDeferred()
            releaseDraft = CompletableDeferred()
            enteredSnapshot = CompletableDeferred()
            releaseSnapshot = CompletableDeferred()
            enteredBitmap = CompletableDeferred()
            releaseBitmap = CompletableDeferred()
            ui.onNodeWithTag("editor-previous").performClick()

            ui.waitUntil(20_000) { enteredDraft.isCompleted }
            ui.onNodeWithText(brushReason).assertDoesNotExist()
            assertLoadingChrome(1, brushReason, baselineBottom, baselineCanvas)

            releaseDraft.complete(Unit)
            ui.waitUntil(20_000) { enteredSnapshot.isCompleted }
            assertLoadingChrome(1, brushReason, baselineBottom, baselineCanvas)

            releaseSnapshot.complete(Unit)
            ui.waitUntil(20_000) { enteredBitmap.isCompleted }
            assertLoadingChrome(1, brushReason, baselineBottom, baselineCanvas)

            releaseBitmap.complete(Unit)
            awaitEnabled("editor-done")
            awaitEnabled("editor-next")
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            assertEquals(baselineBottom, ui.onNodeWithTag("workspace-bottom").fetchSemanticsNode().boundsInRoot.height, 1f)
            assertEquals(baselineCanvas, ui.onNodeWithTag("workspace-visual-canvas").fetchSemanticsNode().boundsInRoot.height, 1f)

            editor.beforePreview = {}
            ui.activityRule.scenario.recreate()
            awaitEnabled("editor-done")
            awaitEnabled("editor-next")
            ui.onNodeWithTag("editor-page-count").assertTextEquals(ui.activity.getString(R.string.editor_page_count, 1, 2))
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            assertEquals(baselineBottom, ui.onNodeWithTag("workspace-bottom").fetchSemanticsNode().boundsInRoot.height, 1f)
            assertEquals(baselineCanvas, ui.onNodeWithTag("workspace-visual-canvas").fetchSemanticsNode().boundsInRoot.height, 1f)

            ui.activityRule.scenario.recreateWithoutRetainedViewModels()
            awaitEnabled("editor-done")
            awaitEnabled("editor-next")
            ui.onNodeWithTag("editor-page-count").assertTextEquals(ui.activity.getString(R.string.editor_page_count, 1, 2))
            ui.onNodeWithTag("editor-brush-reason").assertDoesNotExist()
            assertEquals(baselineBottom, ui.onNodeWithTag("workspace-bottom").fetchSemanticsNode().boundsInRoot.height, 1f)
            assertEquals(baselineCanvas, ui.onNodeWithTag("workspace-visual-canvas").fetchSemanticsNode().boundsInRoot.height, 1f)

            ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            awaitEnabled("page-$firstPage")

            click("page-$firstPage")
            awaitEnabled("editor-done")
            assertEquals(baselineBottom, ui.onNodeWithTag("workspace-bottom").fetchSemanticsNode().boundsInRoot.height, 1f)
            assertEquals(baselineCanvas, ui.onNodeWithTag("workspace-visual-canvas").fetchSemanticsNode().boundsInRoot.height, 1f)
            click("editor-back")
            awaitEnabled("page-$firstPage")

            click("page-$firstPage")
            awaitEnabled("editor-done")
            assertEquals(baselineBottom, ui.onNodeWithTag("workspace-bottom").fetchSemanticsNode().boundsInRoot.height, 1f)
            assertEquals(baselineCanvas, ui.onNodeWithTag("workspace-visual-canvas").fetchSemanticsNode().boundsInRoot.height, 1f)
            click("editor-done")
            awaitEnabled("page-$firstPage")
        } finally {
            releaseDraft.complete(Unit)
            releaseSnapshot.complete(Unit)
            releaseBitmap.complete(Unit)
            editor.beforePreview = {}
            runCatching { editor().beforePreview = {} }
        }
    }
}
