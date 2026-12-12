package com.kitsunescan.feature.editor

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
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.data.ScanData
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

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

    @Test
    fun realEditorKeepsItsImageAndCoordinatesWhileCropChromeMovesBothWays() {
        val app = inst.targetContext.applicationContext as Application
        val source = runBlocking { ScanData.get(app) }
        val document = runBlocking { source.documents.createDocument("Workspace visual motion") }
        val editor = EditorViewModel(app, SavedStateHandle())
        val layoutReady = mutableStateOf(true)
        val page = runBlocking {
            val bitmap = Bitmap.createBitmap(1800, 2400, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint().apply { color = Color.rgb(32, 93, 184) }
            canvas.drawRect(100f, 270f, 970f, 1600f, paint)
            paint.color = Color.rgb(233, 173, 75)
            canvas.drawRect(1080f, 520f, 1680f, 2250f, paint)
            val image = ByteArrayOutputStream().use { bytes ->
                try {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
                    bytes.toByteArray()
                } finally {
                    bitmap.recycle()
                }
            }
            source.importer.import(document.id, "IMAGE") { ByteArrayInputStream(image) }
            source.documents.pages(document.id).single().id
        }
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
            ui.onNodeWithTag("geometry-apply").assertIsNotEnabled()
            capture("w7-crop-waiting-layout")

            releaseLayout()
            advance(96)
            val entering = frame()
            capture("w7-crop-enter-middle")
            advance(360)
            val crop = frame()
            assertBetween(ordinary, entering, crop)
            ui.onNodeWithTag("editor-tab-0").assertDoesNotExist()
            ui.onNodeWithTag("geometry-apply").assertIsEnabled()
            capture("w7-crop-enter-end")

            ui.runOnIdle { layoutReady.value = false }
            ui.onNodeWithTag("geometry-cancel").performClick()
            advance(64)
            val returning = frame()
            assertEquals(WorkspaceVisualMode.EDITOR, returning.mode)
            assertSameImagePosition(crop.image, returning.image)
            assertEquals(crop.bottomHeight, returning.bottomHeight)
            ui.onNodeWithTag("geometry-apply").assertIsNotEnabled()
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
            ui.onNodeWithTag("geometry-apply").assertIsEnabled().performClick()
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
            ui.runOnIdle { layoutReady.value = false }
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            advance(64)
            assertEquals(WorkspaceVisualMode.EDITOR, frame().mode)
            assertSameImagePosition(interrupted.image, frame().image)
            releaseLayout()
            settleMotion(WorkspaceVisualMode.EDITOR)
            assertSameImagePosition(ordinary.image, frame().image)

            ui.runOnIdle { motion.scaleFactor = 0f }
            startCrop()
            releaseLayout()
            settleMotion(WorkspaceVisualMode.CROP, instant = true)
            ui.runOnIdle { layoutReady.value = false }
            ui.onNodeWithTag("geometry-cancel").assertIsEnabled().performClick()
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
            ui.onNodeWithTag("geometry-cancel").performClick()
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

    private fun absDifference(a: Float, b: Float) = kotlin.math.abs(a - b)
}
