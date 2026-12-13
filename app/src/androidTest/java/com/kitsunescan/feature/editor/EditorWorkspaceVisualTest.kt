package com.kitsunescan.feature.editor

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.kitsunescan.feature.documents.*
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.os.Debug
import android.view.KeyEvent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.data.RestorationRow
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.core.designsystem.CanvasTone
import com.kitsunescan.engine.renderer.GeometryEdits
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class EditorWorkspaceVisualTest {
    private val motion = object : MotionDurationScale {
        override var scaleFactor: Float = 1f
    }
    @get:Rule val ui = createComposeRule(effectContext = motion)

    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val memory = mutableListOf("stage,pss_kib")

    private fun frame(): WorkspaceVisualBounds {
        val read = ui.onNodeWithTag("workspace-visual-canvas").fetchSemanticsNode().config[WorkspaceVisualBoundsKey]
        return ui.runOnIdle { read() }
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") != "true") return
        val directory = File(inst.targetContext.cacheDir, "comparison-screenshots").apply { mkdirs() }
        val pss = Debug.MemoryInfo().also(Debug::getMemoryInfo).totalPss
        memory += "$name,$pss"
        File(directory, "w7-crop-pss.csv").writeText(memory.joinToString("\n", postfix = "\n"))
        val bitmap = ui.onRoot().captureToImage().asAndroidBitmap()
        try {
            File(directory, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    private fun assertSameImagePosition(before: Rect?, after: Rect?) {
        assertNotNull(before)
        assertNotNull(after)
        before!!
        after!!
        assertEquals(before.left, after.left, 2f)
        assertEquals(before.top, after.top, 2f)
        assertEquals(before.right, after.right, 2f)
        assertEquals(before.bottom, after.bottom, 2f)
    }

    private fun seedPage(source: ScanData, documentId: String, whitePortrait: Boolean = false): String = runBlocking {
        val bitmap = Bitmap.createBitmap(1800, if (whitePortrait) 4200 else 2400, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        if (!whitePortrait) {
            val paint = Paint().apply { color = Color.rgb(32, 93, 184) }
            canvas.drawRect(100f, 270f, 970f, 1600f, paint)
            paint.color = Color.rgb(233, 173, 75)
            canvas.drawRect(1080f, 520f, 1680f, 2250f, paint)
        }
        val image = ByteArrayOutputStream().use { bytes ->
            try {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
                bytes.toByteArray()
            } finally {
                bitmap.recycle()
            }
        }
        source.importer.import(documentId, "IMAGE") { ByteArrayInputStream(image) }
        source.documents.pages(documentId).single().id
    }

    @Test
    fun exitRetainsRealEditorAcrossTransactionAndNavigation() {
        val app = inst.targetContext.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("Editor exit") }
        val page = seedPage(source, document.id)
        val row = runBlocking { source.documents.pages(document.id).single() }
        val editor = EditorViewModel(app, SavedStateHandle())
        val destination = mutableStateOf<DocumentDestination>(
            DocumentDestination.Editor(page, "exit", document.id, NavigationTrigger.USER_TAP))
        val blocked = mutableStateOf(false)
        var notified = false
        ui.setContent {
            MaterialTheme {
                DocumentNavigationHost(destination.value, sharedHandoffActive = blocked.value) { dest, _ ->
                    if (dest is DocumentDestination.Editor) {
                        EditorScreen(page, dest.sessionId, close = { notified = true }, vm = editor)
                    } else {
                        PageThumbnail(source, row, Modifier.size(180.dp))
                    }
                }
            }
        }
        fun pixels() = ui.onRoot().captureToImage().toPixelMap()
        fun awaitReady() = ui.waitUntil(20_000) {
            ui.onAllNodes(hasTestTag("editor-done") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        try {
            awaitReady()
            ui.runOnIdle { blocked.value = true }
            for (tag in listOf("editor-previous", "editor-next", "editor-done", "editor-tab-0", "editor-page-count")) {
                ui.onNodeWithTag(tag).assertIsNotEnabled()
            }
            ui.runOnIdle { blocked.value = false }
            awaitReady()
            ui.runOnIdle { editor.adjustment(com.kitsunescan.engine.renderer.Adjustment(brightness = 10)) }
            ui.waitUntil(20_000) { editor.state.value.dirty && !editor.state.value.busy }
            awaitReady()
            editor.beforeWrite = { error("simulated write failure") }
            ui.onNodeWithTag("editor-done").performClick()
            ui.waitUntil(20_000) { editor.state.value.error }
            assertFalse(notified)
            editor.beforeWrite = {}
            awaitReady()
            ui.waitUntil(20_000) { editor.pendingMessage(editor.state.value) == null }
            ui.mainClock.advanceTimeBy(400)
            ui.mainClock.autoAdvance = false
            val before = pixels()
            capture("exit-before")
            ui.onNodeWithTag("editor-done").performClick()
            ui.waitUntil(20_000) { editor.state.value.closed }
            ui.mainClock.advanceTimeBy(64)
            ui.waitForIdle()
            assertTrue(notified)
            capture("exit-closed")
            fun verifyBands(actual: PixelMap) {
                for ((start, end) in listOf(0 to 20, 20 to 75, 75 to 100)) {
                    var changed = 0
                    var samples = 0
                    for (y in before.height * start / 100 until before.height * end / 100 step 3) {
                        for (x in 0 until before.width step 3) {
                            val a = before[x, y]
                            val b = actual[x, y]
                            if (absDifference(a.red, b.red) + absDifference(a.green, b.green) +
                                absDifference(a.blue, b.blue) > .18f) changed++
                            samples++
                        }
                    }
                    assertTrue("changed $changed/$samples in $start..$end", changed < samples * .015)
                }
            }
            verifyBands(pixels())
            ui.runOnIdle { destination.value = DocumentDestination.Detail(document.id) }
            ui.mainClock.advanceTimeByFrame()
            capture("exit-first")
            verifyBands(pixels())
            ui.mainClock.advanceTimeBy(112)
            capture("exit-middle")
            ui.onNodeWithTag("editor-exit-backdrop").assertExists()
            ui.mainClock.advanceTimeBy(360)
            ui.mainClock.autoAdvance = true
            val head = runBlocking { source.documents.head(page) }
            ui.waitUntil(20_000) { source.thumbnails.peek(page, head.revisionId) != null }
            ui.waitForIdle()
            ui.onNodeWithTag("editor-exit-backdrop").assertDoesNotExist()
            capture("exit-detail")
        } finally {
            ui.mainClock.autoAdvance = true
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }

    @Test
    fun realEditorKeepsItsImageAndCoordinatesWhileCropChromeMovesBothWays() {
        val app = inst.targetContext.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("Workspace visual motion") }
        val editor = EditorViewModel(app, SavedStateHandle())
        val layoutReady = mutableStateOf(true)
        val page = seedPage(source, document.id)
        ui.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalWorkspaceLayoutReady provides { layoutReady.value }) {
                    EditorScreen(pageId = page, session = "workspace-visual-test", close = {}, vm = editor)
                }
            }
        }
        fun awaitEnabled(tag: String) = ui.waitUntil(20_000) {
            ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        fun advance(milliseconds: Long) = ui.mainClock.advanceTimeBy(milliseconds)
        fun settleMotion(mode: WorkspaceVisualMode, instant: Boolean = false) {
            repeat(34) {
                ui.mainClock.advanceTimeByFrame()
                val current = frame()
                if (instant && current.mode == mode) {
                    assertTrue(current.progress == 0f || current.progress == 1f)
                }
                if (current.mode == mode && current.progress == 1f) return
            }
            val current = frame()
            assertEquals(mode, current.mode)
            assertEquals(1f, current.progress, .001f)
        }
        fun awaitCropMounted() {
            ui.waitUntil(20_000) { editor.state.value.workspace.mode == WorkspaceMode.GEOMETRY && !editor.state.value.geometryPreparing }
            advance(64)
            assertEquals(WorkspaceVisualMode.CROP, frame().mode)
        }
        fun startCrop() {
            ui.runOnIdle { layoutReady.value = false }
            ui.onNodeWithTag("editor-tab-0").assertIsEnabled().performClick()
            advance(32)
            awaitCropMounted()
        }
        fun releaseLayout() = ui.runOnIdle { layoutReady.value = true }
        fun assertBetween(a: WorkspaceVisualBounds, middle: WorkspaceVisualBounds, b: WorkspaceVisualBounds) {
            assertTrue(middle.progress in 0.01f..0.99f)
            assertTrue(middle.bottomHeight in (minOf(a.bottomHeight, b.bottomHeight) + 1) until maxOf(a.bottomHeight, b.bottomHeight))
            val viewport = checkNotNull(middle.viewport)
            assertTrue(absDifference(viewport.bottom + middle.bottomHeight, checkNotNull(a.viewport).bottom + a.bottomHeight) <= 2f)
        }

        try {
            awaitEnabled("editor-tab-0")
            ui.mainClock.autoAdvance = false
            val ordinary = frame()
            capture("w7-crop-editor-start")
            startCrop()
            val waiting = frame()
            assertEquals(0f, waiting.progress, .001f)
            assertEquals(ordinary.bottomHeight, waiting.bottomHeight)
            assertSameImagePosition(ordinary.image, waiting.image)
            ui.onNodeWithTag("editor-tab-0").assertIsNotEnabled()
            ui.onNodeWithTag("geometry-back").assertIsNotEnabled()
            capture("w7-crop-waiting-layout")

            releaseLayout()
            advance(96)
            val entering = frame()
            capture("w7-crop-enter-middle")
            advance(360)
            val crop = frame()
            assertBetween(ordinary, entering, crop)
            ui.onNodeWithTag("editor-tab-0").assertDoesNotExist()
            ui.onNodeWithTag("geometry-back").assertIsEnabled()
            capture("w7-crop-enter-end")

            ui.runOnIdle { layoutReady.value = false }
            ui.onNodeWithTag("geometry-back").performClick()
            advance(64)
            val returning = frame()
            assertEquals(WorkspaceVisualMode.EDITOR, returning.mode)
            assertSameImagePosition(crop.image, returning.image)
            assertEquals(crop.bottomHeight, returning.bottomHeight)
            ui.onNodeWithTag("geometry-back").assertIsNotEnabled()
            capture("w7-crop-return-start")
            releaseLayout()
            advance(96)
            val middle = frame()
            capture("w7-crop-return-middle")
            advance(360)
            val settled = frame()
            assertBetween(crop, middle, settled)
            assertSameImagePosition(ordinary.image, settled.image)
            capture("w7-crop-return-end")

            // Confirm equivalent geometry, then interrupt an entry before it reaches its final frame.
            startCrop()
            assertSameImagePosition(settled.image, frame().image)
            releaseLayout()
            advance(360)
            ui.runOnIdle { layoutReady.value = false }
            val equivalentSource = frame()
            ui.onNodeWithTag("geometry-back").assertIsEnabled().performClick()
            ui.waitUntil(20_000) {
                val state = editor.state.value
                state.workspace.mode == WorkspaceMode.EDIT && !state.busy
            }
            advance(64)
            val equivalentReturn = frame()
            assertEquals(WorkspaceVisualMode.EDITOR, equivalentReturn.mode)
            assertEquals(0f, equivalentReturn.progress, .001f)
            assertSameImagePosition(equivalentSource.image, equivalentReturn.image)
            releaseLayout()
            settleMotion(WorkspaceVisualMode.EDITOR)
            assertSameImagePosition(ordinary.image, frame().image)
            assertFalse(editor.state.value.dirty)
            startCrop()
            releaseLayout()
            advance(96)
            val interrupted = frame()
            assertTrue(interrupted.progress in 0.01f..0.99f)
            val interruptedPixels = canvasPixels()
            ui.runOnIdle { layoutReady.value = false }
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            advance(64)
            assertEquals(WorkspaceVisualMode.EDITOR, frame().mode)
            assertSameImagePosition(interrupted.image, frame().image)
            assertFramePixels(interruptedPixels, canvasPixels())
            releaseLayout()
            settleMotion(WorkspaceVisualMode.EDITOR)
            assertSameImagePosition(ordinary.image, frame().image)

            ui.runOnIdle { motion.scaleFactor = 0f }
            startCrop()
            releaseLayout()
            settleMotion(WorkspaceVisualMode.CROP, instant = true)
            ui.runOnIdle { layoutReady.value = false }
            ui.onNodeWithTag("geometry-back").assertIsEnabled().performClick()
            advance(64)
            assertEquals(WorkspaceVisualMode.EDITOR, frame().mode)
            assertEquals(0f, frame().progress, .001f)
            releaseLayout()
            settleMotion(WorkspaceVisualMode.EDITOR, instant = true)
            ui.onNodeWithTag("editor-tab-0").assertIsEnabled()
            assertSameImagePosition(ordinary.image, frame().image)
            assertFalse(editor.state.value.dirty)

            // The viewport used for re-entry comes from the high-resolution draw after zoom and pan.
            ui.mainClock.autoAdvance = true
            ui.runOnIdle { motion.scaleFactor = 1f }
            ui.onNodeWithTag("editor-canvas").performTouchInput { doubleClick() }
            ui.waitUntil(20_000) {
                ui.onAllNodesWithTag("editor-native-1800x2400", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    checkNotNull(frame().image).width > checkNotNull(ordinary.image).width * 1.5f
            }
            val centered = checkNotNull(frame().image)
            ui.onNodeWithTag("editor-canvas").performTouchInput {
                pinch(center - Offset(24f, 0f), center + Offset(20f, 24f),
                    center + Offset(24f, 0f), center + Offset(68f, 24f))
            }
            ui.waitUntil(20_000) { checkNotNull(frame().image).left - centered.left > 8f }
            // PixelCopy waits for the rendered pan before we pin the source at the click.
            ui.onNodeWithTag("workspace-visual-canvas").captureToImage().asAndroidBitmap().recycle()
            ui.mainClock.autoAdvance = false
            val zoomed = frame()
            assertTrue(checkNotNull(zoomed.image).width > checkNotNull(ordinary.image).width)
            startCrop()
            assertSameImagePosition(zoomed.image, frame().image)
            capture("w7-crop-zoom-first-frame")
            releaseLayout()
            settleMotion(WorkspaceVisualMode.CROP)
            ui.onNodeWithTag("geometry-rotate").performClick()
            advance(360)
            ui.onNodeWithTag("editor-rotate").performClick()
            advance(32)
            ui.onNodeWithTag("geometry-undo").performClick()
            advance(32)
            ui.onNodeWithTag("geometry-back").performClick()
            settleMotion(WorkspaceVisualMode.EDITOR)
            assertSameImagePosition(zoomed.image, frame().image)
            assertFalse(editor.state.value.dirty)
            capture("w7-crop-zoom-cancelled")
        } finally {
            ui.mainClock.autoAdvance = true
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }

    @Test
    fun cropCancelUsesTheSavedRangeWhileApplyUsesTheNewRange() {
        val app = inst.targetContext.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("Crop return mapping") }
        val page = seedPage(source, document.id)
        val editor = EditorViewModel(app, SavedStateHandle())
        val layoutReady = mutableStateOf(true)
        ui.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalWorkspaceLayoutReady provides { layoutReady.value }) {
                    EditorScreen(pageId = page, session = "crop-return", close = {}, vm = editor)
                }
            }
        }
        fun awaitAction(tag: String) = ui.waitUntil(20_000) {
            ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        fun enterCrop(): Rect? {
            ui.mainClock.autoAdvance = true
            awaitAction("editor-tab-0")
            ui.onNodeWithTag("editor-tab-0").performClick()
            awaitAction("geometry-back")
            return ui.runOnIdle {
                axisAlignedSelection(checkNotNull(editor.state.value.geometryEdit).session.points)
            }
        }
        fun resize(x: Float, y: Float, right: Float, bottom: Float) = ui.runOnIdle {
            val session = checkNotNull(editor.state.value.geometryEdit).session
            val aspect = session.preview().aspect
            session.chooseRatio(CropRatio.FREE, aspect)
            session.drag(0, x, y, aspect)
            session.drag(2, right, bottom, aspect)
            assertTrue(session.canApply)
        }
        fun cancelAndVerify(saved: WorkspaceVisualBounds, formal: Rect?) {
            val before = editor.state.value
            val cropDisplay = CanvasDisplay(checkNotNull(frame().image))
            ui.mainClock.autoAdvance = false
            ui.runOnIdle { layoutReady.value = false }
            ui.runOnIdle { editor.closeGeometry() }
            ui.mainClock.advanceTimeBy(64)
            assertEquals(WorkspaceVisualMode.EDITOR, frame().mode)
            assertEquals(0f, frame().progress, .001f)
            ui.runOnIdle { layoutReady.value = true }
            ui.mainClock.advanceTimeBy(96)
            val middle = frame()
            assertTrue(middle.progress in 0.01f..0.99f)
            if (formal != null) {
                val viewport = checkNotNull(middle.viewport)
                val geometry = checkNotNull(before.snapshot).geometry
                val formalInRoot = Rect(cropDisplay.screen(formal.topLeft), cropDisplay.screen(formal.bottomRight))
                val from = CanvasDisplay.fit(formalInRoot, geometry.width.toFloat(), geometry.height.toFloat()).image
                val margin = 8f * inst.targetContext.resources.displayMetrics.density
                val to = WorkspaceCanvasLayout(viewport.size, Size(geometry.width.toFloat(), geometry.height.toFloat()), margin)
                    .display(CanvasAnchor()).image.translate(viewport.topLeft)
                val image = checkNotNull(middle.image)
                assertSameImagePosition(rectBetween(from, to, middle.progress), image)
                val pixels = canvasPixels()
                val color = pixels[(image.left + image.width * .33f - viewport.left).toInt(),
                    (image.top + image.height * .39f - viewport.top).toInt()]
                assertTrue("Registered blue feature was displaced: $color", color.blue > .45f && color.red < .4f)
            }
            capture(when {
                formal == null -> "w8-crop-transform-cancel-middle"
                before.dirty -> "w8-crop-saved-cancel-middle"
                else -> "w8-crop-full-cancel-middle"
            })
            ui.mainClock.autoAdvance = true
            awaitAction("editor-tab-0")
            val after = editor.state.value
            assertEquals(before.draft?.workingRevisionId, after.draft?.workingRevisionId)
            assertEquals(before.canUndo, after.canUndo)
            assertSameImagePosition(saved.image, frame().image)
        }
        try {
            awaitAction("editor-tab-0")
            val full = frame()
            val fullRange = checkNotNull(enterCrop())
            resize(.27f, .31f, .76f, .81f)
            cancelAndVerify(full, fullRange)

            enterCrop()
            resize(.15f, .18f, .84f, .82f)
            ui.onNodeWithTag("geometry-back").assertIsEnabled().performClick()
            awaitAction("editor-tab-0")
            assertTrue(editor.state.value.dirty)
            assertTrue(editor.state.value.canUndo)
            val saved = frame()
            val savedWidth = checkNotNull(editor.state.value.snapshot).geometry.width
            assertTrue(savedWidth < 1800)
            val savedRange = checkNotNull(enterCrop())
            resize(.32f, .33f, .70f, .71f)
            cancelAndVerify(saved, savedRange)

            enterCrop()
            ui.runOnIdle {
                val edit = checkNotNull(editor.state.value.geometryEdit)
                edit.session.transform { GeometryEdits.flip(it, true) }
                edit.session.straighten(5f)
                edit.session.choosePerspective()
                edit.session.drag(0, .31f, .30f, edit.session.preview().aspect)
            }
            cancelAndVerify(saved, formal = null)
            assertEquals(savedWidth, checkNotNull(editor.state.value.snapshot).geometry.width)

            // A 2.5x zoom on a 10% crop would become 25x on the full source.
            enterCrop()
            resize(.45f, .45f, .55f, .55f)
            ui.onNodeWithTag("geometry-back").performClick()
            awaitAction("editor-tab-0")
            ui.onNodeWithTag("editor-canvas").performTouchInput { doubleClick() }
            ui.waitUntil(20_000) { checkNotNull(frame().image).width > checkNotNull(full.image).width * 2f }
            enterCrop()
            ui.runOnIdle { checkNotNull(editor.state.value.geometryEdit).session.restoreOriginalRange(true) }
            ui.onNodeWithTag("geometry-back").performClick()
            awaitAction("editor-tab-0")
            assertEquals(1800, checkNotNull(editor.state.value.snapshot).geometry.width)
            assertEquals(checkNotNull(full.image).width * 8f, checkNotNull(frame().image).width, 2f)
        } finally {
            ui.mainClock.autoAdvance = true
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }

    @Test
    fun readyBrushRasterKeepsOneImageWhenTheAnimationHasNotStarted() {
        val app = inst.targetContext.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("Brush raster ready before motion") }
        val page = seedPage(source, document.id)
        runBlocking {
            val snapshot = source.documents.renderSnapshot(page)
            val result = source.renderer.render(snapshot, RenderSpec(maxEdge = null))
            val bytes = ByteArrayOutputStream().use {
                try {
                    check(result.compress(Bitmap.CompressFormat.PNG, 100, it))
                    it.toByteArray()
                } finally {
                    result.recycle()
                }
            }
            val output = source.assets.ingest("RESTORATION") { ByteArrayInputStream(bytes) }
            val g = snapshot.geometry
            val draft = source.documents.beginDraft(page)
            val row = RestorationRow("workspace-early-brush-$page", g.id, snapshot.page.sourceAssetId, output.id,
                "ci-synthetic", "1", "hash", "{}", "CPU", g.width, g.height, true, null, 241)
            val changed = source.documents.applyRestorationCandidate(draft, draft.workingRevisionId, row)
            source.documents.commitDraft(page, changed.token, changed.generation)
        }
        val editor = EditorViewModel(app, SavedStateHandle())
        val layoutReady = mutableStateOf(false)
        ui.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalWorkspaceLayoutReady provides { layoutReady.value }) {
                    EditorScreen(pageId = page, session = "brush-ready-before-motion", close = {}, vm = editor)
                }
            }
        }
        try {
            ui.waitUntil(20_000) { ui.onAllNodes(hasTestTag("editor-tab-4") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            val baseline = canvasPixels()
            ui.onNodeWithTag("editor-tab-4").performClick()
            ui.waitUntil(20_000) { ui.onAllNodesWithTag("brush-canvas").fetchSemanticsNodes().isNotEmpty() }
            val waiting = frame()
            assertEquals(WorkspaceVisualMode.BRUSH, waiting.mode)
            assertEquals(0f, waiting.progress, .001f)
            assertEquals(1, waiting.layers)
            assertFramePixels(baseline, canvasPixels())
            ui.onNodeWithTag("brush-tool-erase").assertIsNotEnabled()
            capture("w8-brush-ready-before-motion")
            ui.mainClock.autoAdvance = false
            ui.runOnIdle { layoutReady.value = true }
            ui.mainClock.advanceTimeBy(96)
            val middle = frame()
            assertTrue(middle.progress in 0.01f..0.99f)
            assertEquals(1, middle.layers)
            ui.mainClock.autoAdvance = true
            ui.onNodeWithTag("brush-tool-erase").assertIsEnabled()
        } finally {
            ui.mainClock.autoAdvance = true
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }

    @Test
    fun cropHintAppearsOnlyForSlowPreparationAndStopsOnCancelOrFailure() {
        val app = inst.targetContext.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("Crop preparation hint") }
        val page = seedPage(source, document.id)
        val editor = EditorViewModel(app, SavedStateHandle())
        ui.setContent { MaterialTheme { EditorScreen(pageId = page, session = "crop-preparation", close = {}, vm = editor) } }
        val hint = ui.onNodeWithTag("editor-crop-preparing")
        val spinner = ui.onNodeWithTag("editor-preview-progress")
        fun start(fail: Boolean = false): CompletableDeferred<Unit> {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            editor.beforePreview = { stage ->
                if (stage == EditorPreviewStage.GEOMETRY) {
                    entered.complete(Unit)
                    release.await()
                    if (fail) error("Injected geometry preview failure")
                }
            }
            ui.onNodeWithTag("editor-tab-0").assertIsEnabled().performClick()
            ui.waitUntil(20_000) { entered.isCompleted }
            ui.mainClock.advanceTimeByFrame()
            return release
        }
        try {
            ui.waitUntil(20_000) { ui.onAllNodes(hasTestTag("editor-tab-0") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            val baseline = frame()
            ui.mainClock.autoAdvance = false
            start().complete(Unit)
            ui.waitUntil(20_000) { editor.state.value.geometryEdit != null }
            ui.mainClock.advanceTimeBy(64)
            hint.assertDoesNotExist()
            spinner.assertDoesNotExist()
            assertEquals(WorkspaceVisualMode.CROP, frame().mode)
            ui.mainClock.autoAdvance = true
            ui.onNodeWithTag("geometry-back").assertIsEnabled().performClick()
            ui.onNodeWithTag("editor-tab-0").assertIsEnabled()

            ui.mainClock.autoAdvance = false
            val canceled = start()
            ui.mainClock.advanceTimeBy(144)
            hint.assertDoesNotExist()
            spinner.assertDoesNotExist()
            assertSameImagePosition(baseline.image, frame().image)
            ui.mainClock.advanceTimeBy(96)
            hint.assertIsDisplayed()
            spinner.assertDoesNotExist()
            assertSameImagePosition(baseline.image, frame().image)
            capture("w8-crop-slow-hint")
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            ui.waitUntil(20_000) { !editor.state.value.geometryPreparing }
            canceled.complete(Unit)
            ui.mainClock.advanceTimeByFrame()
            hint.assertDoesNotExist()
            assertEquals(WorkspaceVisualMode.EDITOR, frame().mode)

            val failed = start(fail = true)
            ui.mainClock.advanceTimeBy(240)
            hint.assertIsDisplayed()
            failed.complete(Unit)
            ui.waitUntil(20_000) { !editor.state.value.geometryPreparing && editor.state.value.error }
            ui.mainClock.advanceTimeByFrame()
            hint.assertDoesNotExist()
            spinner.assertDoesNotExist()
            assertSameImagePosition(baseline.image, frame().image)
            ui.onNodeWithTag("editor-tab-0").assertIsEnabled()
        } finally {
            ui.mainClock.autoAdvance = true
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }

    @Test
    fun cropMaskCoversTheVisibleSourceInRootCoordinates() {
        val app = inst.targetContext.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("Crop mask pixels") }
        val page = seedPage(source, document.id, whitePortrait = true)
        val editor = EditorViewModel(app, SavedStateHandle())
        val layoutReady = mutableStateOf(true)
        ui.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalWorkspaceLayoutReady provides { layoutReady.value }) {
                    EditorScreen(pageId = page, session = "crop-mask-pixels", close = {}, vm = editor)
                }
            }
        }

        fun awaitEnabled(tag: String) = ui.waitUntil(20_000) {
            ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }

        fun enterCrop() {
            awaitEnabled("editor-tab-0")
            ui.onNodeWithTag("editor-tab-0").performClick()
            awaitEnabled("geometry-back")
        }

        fun sample(pixels: PixelMap, viewport: Rect, point: Offset, expected: Float, label: String) {
            val local = point - viewport.topLeft
            val color = pixels[local.x.roundToInt(), local.y.roundToInt()]
            assertEquals("$label at $point (viewport $viewport)", expected, color.red, .035f)
            assertEquals(label, expected, color.green, .035f)
            assertEquals(label, expected, color.blue, .035f)
        }

        fun assertRectangularMask(state: WorkspaceVisualBounds, image: Rect, selection: Rect,
            outside: Float, label: String) {
            val viewport = checkNotNull(state.viewport)
            val pixels = canvasPixels()
            val visible = image.intersect(viewport)
            val display = CanvasDisplay(image)
            val inside = Rect(display.screen(selection.topLeft), display.screen(selection.bottomRight))
            val pad = 8f
            val center = inside.center
            val bottom = Offset(center.x, visible.bottom - pad)
            assertTrue("$label must sample below the old default rectangle", bottom.y > viewport.height + 2f)
            assertTrue("$label bottom must be outside the crop", bottom.y > inside.bottom + pad)
            val points = listOf(
                "top" to Offset(center.x, (visible.top + inside.top) * .5f),
                "bottom" to bottom,
                "left" to Offset((visible.left + inside.left) * .5f, center.y),
                "right" to Offset((visible.right + inside.right) * .5f, center.y)
            )
            points.forEach { (side, point) ->
                assertTrue("$label $side must be visible and outside the crop",
                    visible.contains(point) && !inside.contains(point))
                sample(pixels, viewport, point, outside, "$label $side")
            }
            sample(pixels, viewport, center, 1f, "$label inside")
        }

        try {
            enterCrop()
            val fit = checkNotNull(frame().image)
            ui.runOnIdle {
                val session = checkNotNull(editor.state.value.geometryEdit).session
                val aspect = session.preview().aspect
                session.chooseRatio(CropRatio.FREE, aspect)
                session.drag(0, .27f, .30f, aspect)
                session.drag(2, .73f, .68f, aspect)
            }
            val selection = ui.runOnIdle {
                checkNotNull(axisAlignedSelection(checkNotNull(editor.state.value.geometryEdit).session.points))
            }
            assertRectangularMask(frame(), fit, selection, .45f, "Fit")
            capture("w8-mask-fit")

            val canvas = ui.onNodeWithTag("geometry-canvas")
            val lensViewport = checkNotNull(frame().viewport)
            val localCorner = CanvasDisplay(fit).screen(selection.topLeft) - lensViewport.topLeft
            val density = inst.targetContext.resources.displayMetrics.density
            val radius = 60f * density
            val lens = checkNotNull(geometryLensCenter(lensViewport.size, radius, 8f * density, 24f * density,
                localCorner, localCorner, preferRight = true))
            val lensSample = lensViewport.topLeft + lens + Offset(radius * .32f, radius * .28f)
            assertFalse("The lens sample must cross from the canvas background into the lens", fit.contains(lensSample))
            sample(canvasPixels(), lensViewport, lensSample, CanvasTone.DARK_GRAY.color.red, "Before lens")
            canvas.performTouchInput { down(localCorner) }
            sample(canvasPixels(), lensViewport, lensSample, 1f, "Magnified source")
            canvas.performTouchInput { up() }

            canvas.performTouchInput {
                val left = center - Offset(width * .09f, 0f)
                val right = center + Offset(width * .09f, 0f)
                pinch(left, left + Offset(-width * .015f, height * .045f),
                    right, right + Offset(width * .085f, height * .045f))
            }
            ui.waitUntil(20_000) { checkNotNull(frame().image).width > fit.width * 1.15f }
            val zoomed = frame()
            val zoomedImage = checkNotNull(zoomed.image)
            assertTrue("Two-finger navigation must also pan", zoomedImage.center.y > fit.center.y + 3f)
            assertRectangularMask(zoomed, zoomedImage, selection, .45f, "Zoom and pan")
            capture("w8-mask-zoom-pan")

            // Saving a rectangle lets the next entry fade the real L0 mask around the saved L1 image.
            ui.onNodeWithTag("geometry-back").assertIsEnabled().performClick()
            awaitEnabled("editor-tab-0")
            ui.mainClock.autoAdvance = false
            ui.runOnIdle { layoutReady.value = false }
            ui.onNodeWithTag("editor-tab-0").performClick()
            ui.waitUntil(20_000) { editor.state.value.geometryEdit != null }
            ui.mainClock.advanceTimeBy(64)
            assertEquals(WorkspaceVisualMode.CROP, frame().mode)
            assertEquals(0f, frame().progress, .001f)
            val saved = ui.runOnIdle {
                checkNotNull(axisAlignedSelection(checkNotNull(editor.state.value.geometryEdit).session.points))
            }
            ui.runOnIdle { layoutReady.value = true }
            ui.mainClock.advanceTimeBy(144)
            val entering = frame()
            assertTrue(entering.progress in 0.1f..0.9f)
            assertRectangularMask(entering, checkNotNull(entering.image), saved, 1f - .55f * entering.progress, "Enter")
            capture("w8-mask-enter")
            ui.mainClock.autoAdvance = true
            awaitEnabled("geometry-back")

            val l0 = checkNotNull(frame().image)
            ui.mainClock.autoAdvance = false
            ui.runOnIdle { layoutReady.value = false }
            ui.onNodeWithTag("geometry-back").performClick()
            ui.mainClock.advanceTimeBy(64)
            assertEquals(WorkspaceVisualMode.EDITOR, frame().mode)
            assertEquals(0f, frame().progress, .001f)
            ui.runOnIdle { layoutReady.value = true }
            ui.mainClock.advanceTimeBy(112)
            val leaving = frame()
            assertTrue(leaving.progress in 0.1f..0.9f)
            val expanded = checkNotNull(expandCropBounds(checkNotNull(leaving.image), saved))
            val outgoingImage = CanvasDisplay.fit(expanded, l0.width, l0.height).image
            val opacity = 1f - leaving.progress
            val bitmapAlpha = (255f * opacity).toInt() / 255f
            val background = CanvasTone.DARK_GRAY.color.red
            val expected = (bitmapAlpha + background * (1f - bitmapAlpha)) * (1f - .55f * opacity)
            assertRectangularMask(leaving, outgoingImage, saved, expected, "Exit")
            capture("w8-mask-exit")
            ui.mainClock.autoAdvance = true
            awaitEnabled("editor-tab-0")

            enterCrop()
            ui.runOnIdle {
                val session = checkNotNull(editor.state.value.geometryEdit).session
                session.transform(GeometryEdits::rotateRight)
                session.transform { GeometryEdits.flip(it, true) }
                session.straighten(13f)
                session.choosePerspective()
                session.drag(0, .38f, .34f, session.preview().aspect)
            }
            val transformed = frame()
            val (boundary, corners) = ui.runOnIdle {
                val session = checkNotNull(editor.state.value.geometryEdit).session
                session.preview().sourceBoundary.toList() to session.points.toList()
            }
            assertTransformedCropMask(transformed, boundary, corners, ::sample)
            capture("w8-mask-transformed")
        } finally {
            ui.mainClock.autoAdvance = true
            ui.runOnIdle { editor.viewModelScope.cancel() }
            runBlocking { source.documents.deleteDocuments(setOf(document.id)) }
        }
    }

    private fun assertTransformedCropMask(
        state: WorkspaceVisualBounds,
        boundary: List<Float>,
        corners: List<Float>,
        sample: (PixelMap, Rect, Offset, Float, String) -> Unit
    ) {
        val image = checkNotNull(state.image)
        val viewport = checkNotNull(state.viewport)
        val visible = image.intersect(viewport).deflate(8f)
        val display = CanvasDisplay(image)
        val pixels = canvasPixels()
        val observed = mutableSetOf<String>()
        fun project(points: List<Float>) =
            points.chunked(2).map { (x, y) -> display.screen(Offset(x, y)) }
        val source = project(boundary)
        val selection = project(corners)
        fun inside(point: Offset, polygon: List<Offset>): Boolean? {
            val distances = polygon.mapIndexed { index, start ->
                val edge = polygon[(index + 1) % polygon.size] - start
                val delta = point - start
                (edge.x * delta.y - edge.y * delta.x) / edge.getDistance()
            }
            if (distances.any { kotlin.math.abs(it) < 6f }) return null
            return distances.all { it > 0f } || distances.all { it < 0f }
        }
        for (x in 1..19) for (y in 1..19) {
            val point = display.screen(Offset(x / 20f, y / 20f))
            if (!visible.contains(point)) continue
            val inSource = inside(point, source) ?: continue
            val inSelection = inside(point, selection) ?: continue
            val (label, expected) = when {
                !inSource -> "outside source" to CanvasTone.DARK_GRAY.color.red
                inSelection -> "inside selection" to 1f
                else -> "darkened source" to .45f
            }
            sample(pixels, viewport, point, expected, label)
            observed += label
        }
        assertEquals(setOf("outside source", "inside selection", "darkened source"), observed)
    }

    private fun canvasPixels() = ui.onNodeWithTag("workspace-visual-canvas").captureToImage().toPixelMap()

    private fun assertFramePixels(before: PixelMap, after: PixelMap) {
        assertEquals(before.width, after.width)
        assertEquals(before.height, after.height)
        for (y in (before.height / 12) until (before.height * 11 / 12) step 11) {
            for (x in (before.width / 12) until (before.width * 11 / 12) step 11) {
                val expected = before[x, y]
                val actual = after[x, y]
                assertEquals("red at $x,$y", expected.red, actual.red, .035f)
                assertEquals("green at $x,$y", expected.green, actual.green, .035f)
                assertEquals("blue at $x,$y", expected.blue, actual.blue, .035f)
            }
        }
    }

    private fun absDifference(a: Float, b: Float) = kotlin.math.abs(a - b)
}
