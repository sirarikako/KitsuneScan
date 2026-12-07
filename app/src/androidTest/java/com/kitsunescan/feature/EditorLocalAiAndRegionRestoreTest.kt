package com.kitsunescan.feature

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.ParcelFileDescriptor
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.R
import com.kitsunescan.core.data.LocalAiPreferences
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.renderer.MaskRegions
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/**
 * End-to-end API 36 instrumentation tests for Phase 03-3:
 * S11 real Local AI entry (empty & installed), S12 progress, S13 real compare,
 * S31 rectangle region restore (from both S13 and Editor), undo/redo, and Room persistence.
 */
@RunWith(AndroidJUnit4::class)
class EditorLocalAiAndRegionRestoreTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private var documentId: String? = null

    private fun data() = runBlocking { ScanData.get(context) }

    private fun seedPage(width: Int = 96, height: Int = 128): String = runBlocking {
        val data = data()
        val doc = data.documents.createDocument("AI-CI-" + UUID.randomUUID())
        documentId = doc.id
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint().apply { color = Color.rgb(30, 80, 200) }
        canvas.drawRect(12f, 12f, width - 12f, height - 12f, paint)
        val bytes = ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            bitmap.recycle()
            it.toByteArray()
        }
        data.importer.import(doc.id, "IMAGE") { ByteArrayInputStream(bytes) }
        data.documents.observePages(doc.id).first().first().id
    }

    private fun clearAllModels() = runBlocking {
        val data = data()
        for (model in data.models.listModels()) {
            data.models.deleteModel(model.id)
        }
    }

    private fun importSyntheticModel() = runBlocking {
        val data = data()
        data.models.importModel("strnet2-256.onnx") {
            inst.context.assets.open("generated/strnet2-256.onnx")
        }
    }

    private fun awaitTag(tag: String, timeoutMs: Long = 30_000) {
        try {
            ui.waitUntil(timeoutMs) {
                ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("Timed out waiting for tag $tag\n" + ui.onRoot().printToString(), e)
        }
    }

    private fun awaitEnabled(tag: String, timeoutMs: Long = 30_000) {
        try {
            ui.waitUntil(timeoutMs) {
                ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("Timed out waiting for enabled $tag\n" + ui.onRoot().printToString(), e)
        }
    }

    private fun click(tag: String, timeoutMs: Long = 30_000) {
        awaitEnabled(tag, timeoutMs)
        ui.onNodeWithTag(tag).performClick()
    }

    private fun openEditor(pageId: String) {
        click("document-" + checkNotNull(documentId))
        click("page-$pageId")
        awaitEnabled("editor-done")
    }

    private fun systemBack() {
        val result = inst.uiAutomation.executeShellCommand("input keyevent 4")
        ParcelFileDescriptor.AutoCloseInputStream(result).use { it.readBytes() }
        ui.waitForIdle()
    }

    private fun screenshot(name: String) {
        if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") != "true") return
        ui.waitForIdle()
        val directory = File(context.cacheDir, "comparison-screenshots").apply { mkdirs() }
        val image = checkNotNull(inst.uiAutomation.takeScreenshot())
        try {
            File(directory, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            image.recycle()
        }
    }

    @After
    fun cleanup() = runBlocking {
        LocalAiPreferences(context).resetDefaults()
        documentId?.let { id -> data().documents.deleteDocuments(setOf(id)) }
        clearAllModels()
    }

    @Test
    fun emptyModelShowsImportShortcutAndReturnsToEditor() {
        clearAllModels()
        val pageId = seedPage()
        openEditor(pageId)

        click("editor-tab-3")
        awaitTag("ai-no-model-card")
        ui.onNodeWithTag("ai-run").assertIsNotEnabled()
        ui.onNodeWithTag("editor-region-restore").assertIsNotEnabled()

        // Jump straight to S19 Model management and return directly to the open editor session.
        click("ai-import-model")
        awaitTag("models-empty")
        ui.onNodeWithTag("models-import-button").assertExists()

        click("settings-back")
        awaitTag("ai-no-model-card")
        assertNull(runBlocking { data().documents.renderSnapshot(pageId).restoration })
    }

    @Test
    fun realLocalAiWithUnsavedDraftGeometryAndRegionRestoreCommitsCleanly() {
        clearAllModels()
        importSyntheticModel()
        val pageId = seedPage(width = 96, height = 128)
        openEditor(pageId)

        // Mutate geometry inside the active draft without committing first.
        click("editor-tab-0")
        click("geometry-rotate")
        click("editor-rotate")
        click("geometry-apply")
        awaitEnabled("editor-undo")
        assertEquals(96, runBlocking { data().documents.renderSnapshot(pageId).geometry.width })

        // Run real local AI via S11 -> S12 -> S13 against the rotated draft geometry.
        click("editor-tab-3")
        awaitTag("ai-local-card")
        click("ai-run")

        // Real AI comparison screen (no Mock warning banner).
        awaitEnabled("mock-apply", timeoutMs = 45_000)
        ui.onNodeWithTag("compare-mock-banner").assertDoesNotExist()
        ui.onNodeWithTag("compare-handle").assertExists()

        click("compare-back")
        click("compare-continue")
        ui.onNodeWithTag("compare-view-slide").assertIsSelected()

        // Open S31 Region Restore from S13, add 2 rects, undo 1, apply 1 rect.
        click("compare-more")
        click("compare-region-restore")
        awaitTag("region-canvas")
        ui.onNodeWithTag("region-delete").assertIsNotEnabled()
        ui.onNodeWithTag("region-undo").assertIsNotEnabled()

        click("region-add")
        awaitEnabled("region-delete")
        awaitEnabled("region-undo")
        click("region-add")
        click("region-undo")
        click("region-apply")

        // Back on S13 with region badge visible; apply result + mask atomically to draft.
        awaitTag("compare-regions-badge")
        systemBack()
        awaitTag("compare-continue")
        systemBack()
        ui.onNodeWithTag("compare-continue").assertDoesNotExist()
        ui.onNodeWithTag("compare-regions-badge").assertExists()

        // Put one S36 edit on top of the existing S31 rectangle before applying.
        click("compare-local-brush")
        awaitTag("brush-canvas")
        click("brush-view-result")
        click("brush-tool-erase")
        ui.onNodeWithTag("brush-canvas").performTouchInput { click(center + Offset(18f, 0f)) }
        click("brush-apply")
        awaitEnabled("mock-apply")
        ui.onNodeWithTag("compare-regions-badge").assertExists()
        click("mock-reject")
        click("compare-continue")
        click("mock-apply")
        awaitEnabled("editor-undo")
        // Still uncommitted until Done is clicked.
        assertNull(runBlocking { data().documents.renderSnapshot(pageId).restoration })

        // Verify Editor S31 entry is now enabled and cancel does not mutate draft.
        click("editor-tab-3")
        click("editor-region-restore")
        awaitTag("region-canvas")
        click("region-add")
        click("region-cancel")
        awaitEnabled("editor-done")

        click("editor-done")
        awaitEnabled("page-$pageId")

        val committed = runBlocking { data().documents.renderSnapshot(pageId) }
        assertEquals(128, committed.geometry.width)
        assertEquals(96, committed.geometry.height)
        val restoration = committed.restoration
        assertNotNull(restoration)
        assertEquals("CPU", restoration!!.actualBackend)
        assertTrue(restoration.aligned)
        assertEquals(committed.geometry.id, restoration.geometryId)
        assertTrue(restoration.configJson.contains("\"schemaVersion\":1"))
        assertTrue(restoration.configJson.contains("\"actualBackend\":\"CPU\""))

        val mask = committed.mask
        assertNotNull(mask)
        assertNotNull(mask?.strokesJson)
        assertEquals(committed.geometry.id, mask!!.geometryId)
        val rects = MaskRegions.parse(mask.regionsJson)
        assertEquals(1, rects.size)

        // Verify unified PageRenderer renders the committed geometry + real AI + L3 mask cleanly.
        val rendered = runBlocking { data().renderer.render(committed, RenderSpec(maxEdge = 256)) }
        try {
            assertEquals(128, rendered.width)
            assertEquals(96, rendered.height)
        } finally {
            rendered.recycle()
        }
    }

    @Test
    fun legacyResultDisablesBothBrushesAndLeavesCandidateUnchanged() {
        clearAllModels()
        val pageId = seedPage()
        openEditor(pageId)
        click("editor-tab-3")
        click("mock-run")
        click("compare-local-brush")
        awaitTag("brush-canvas")
        ui.onNodeWithTag("brush-tool-restore").assertIsNotEnabled()
        ui.onNodeWithTag("brush-tool-erase").assertIsNotEnabled()
        ui.onNodeWithTag("brush-apply").assertIsNotEnabled()
        click("brush-back")
        click("mock-apply")
        click("editor-done")
        awaitEnabled("page-$pageId")
        val saved = runBlocking { data().documents.renderSnapshot(pageId) }
        assertEquals("MOCK", saved.restoration?.actualBackend)
        assertNull(saved.mask)
    }

    @Test
    fun comparisonModesAndPanelsRemainReachable() {
        clearAllModels()
        importSyntheticModel()
        val pageId = seedPage()
        openEditor(pageId)
        click("editor-tab-3")
        click("ai-run")
        awaitTag("compare-view-slide", timeoutMs = 45_000)
        for (mode in listOf("result", "original", "slide", "side")) {
            ui.onNodeWithTag("compare-view-$mode").assertIsDisplayed().performClick().assertIsSelected()
        }
        ui.onNodeWithTag("compare-local-brush").performScrollTo().assertIsDisplayed().performClick()
        awaitTag("brush-canvas")
        val canvas = ui.onNodeWithTag("brush-canvas").assertIsDisplayed().fetchSemanticsNode()
        assertTrue(canvas.boundsInRoot.height > 0f)
        for (mode in listOf("original", "slide", "side", "result")) {
            ui.onNodeWithTag("brush-view-$mode").assertIsDisplayed().performClick().assertIsSelected()
        }
        ui.onNodeWithTag("brush-tool-restore").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("brush-tool-erase").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("brush-apply").assertIsDisplayed()
        screenshot("s36-adaptive-layout")
        click("brush-back")
        ui.onNodeWithTag("compare-view-side").assertIsSelected()
        ui.onNodeWithTag("mock-apply").performScrollTo().assertIsDisplayed()
        screenshot("s13-adaptive-layout")
    }

    @Test
    fun brushesInheritComparisonAndOnlyConfirmWithNewStrokes() {
        clearAllModels()
        importSyntheticModel()
        val pageId = seedPage()
        openEditor(pageId)
        click("editor-tab-3")
        click("ai-run")
        awaitEnabled("compare-local-brush", timeoutMs = 45_000)
        screenshot("s13-slide")
        click("compare-back")
        screenshot("s13-discard")
        click("compare-continue")
        click("compare-local-brush")
        awaitTag("brush-canvas")
        ui.onNodeWithTag("brush-view-slide").assertIsSelected()
        ui.onNodeWithTag("brush-apply").assertIsNotEnabled()
        click("brush-view-result")
        screenshot("s36-result")
        val brushCanvas = ui.onNodeWithTag("brush-canvas")
        val isMagnifying = SemanticsMatcher.expectValue(
            androidx.compose.ui.semantics.SemanticsProperties.StateDescription,
            context.getString(R.string.brush_lens)
        )
        click("brush-tool-erase")
        screenshot("s36-erase")
        brushCanvas.performTouchInput { down(center); moveTo(center + Offset(12f, 0f)) }
        brushCanvas.assert(isMagnifying)
        screenshot("s36-magnifier")
        brushCanvas.performTouchInput { down(1, center + Offset(40f, 30f)); move() }
        brushCanvas.assert(!isMagnifying)
        brushCanvas.performTouchInput { up(1); up() }
        ui.onNodeWithTag("brush-apply").assertIsNotEnabled()

        click("brush-tool-restore")
        brushCanvas.performTouchInput { down(center) }
        brushCanvas.assert(isMagnifying)
        brushCanvas.performTouchInput { up() }
        brushCanvas.assert(!isMagnifying)
        awaitEnabled("brush-apply")
        click("brush-undo")
        ui.onNodeWithTag("brush-apply").assertIsNotEnabled()
        click("brush-redo")
        click("brush-apply")
        awaitEnabled("mock-apply")
        ui.onNodeWithTag("compare-view-slide").assertIsSelected()
        click("mock-reject")
        click("compare-continue")
        click("mock-apply")
        awaitEnabled("editor-done")
        click("editor-done")
        awaitEnabled("page-$pageId")
        val committed = runBlocking { data().documents.renderSnapshot(pageId) }
        assertNotNull(committed.mask?.strokesJson)

        click("page-$pageId")
        click("editor-tab-3")
        click("editor-local-brush")
        awaitTag("brush-canvas")
        ui.onNodeWithTag("brush-view-result").assertIsSelected()
        ui.onNodeWithTag("brush-undo").assertIsNotEnabled()
        ui.onNodeWithTag("brush-apply").assertIsNotEnabled()
        click("brush-back")
        awaitTag("editor-local-brush")
        assertEquals(committed.revision.id, runBlocking { data().documents.renderSnapshot(pageId).revision.id })
    }

    @Test
    fun editorDirectRegionRestoreShowsBwNoticeAndSupportsUndoRedo() {
        clearAllModels()
        importSyntheticModel()
        val pageId = seedPage(width = 96, height = 96)
        openEditor(pageId)

        // Apply real AI first without regions.
        click("editor-tab-3")
        click("ai-run")
        awaitEnabled("mock-apply", timeoutMs = 45_000)
        click("mock-apply")
        awaitEnabled("editor-undo")

        // Switch global L4 filter to Black & White so S31 shows the B&W grayscale warning.
        click("editor-tab-2")
        click("filter-BLACK_WHITE")
        ui.waitUntil(20_000) {
            ui.onAllNodes(hasTestTag("filter-BLACK_WHITE") and isSelected() and isEnabled())
                .fetchSemanticsNodes().isNotEmpty()
        }
        // Close filter panel back to MAIN via back.
        click("editor-back")
        awaitEnabled("editor-tab-3")

        // Open S31 from S11, verify B&W notice, add a region, and apply directly to draft.
        click("editor-tab-3")
        click("editor-region-restore")
        awaitTag("region-bw-notice")
        click("region-add")
        click("region-apply")
        awaitEnabled("editor-undo")

        // Undo and Redo the mask edit, then commit.
        click("editor-undo")
        awaitEnabled("editor-redo")
        click("editor-redo")
        awaitEnabled("editor-done")
        click("editor-done")
        awaitEnabled("page-$pageId")

        val committed = runBlocking { data().documents.renderSnapshot(pageId) }
        assertNotNull(committed.restoration)
        assertEquals("CPU", committed.restoration!!.actualBackend)
        assertNotNull(committed.mask)
        assertEquals(1, MaskRegions.parse(committed.mask!!.regionsJson).size)
    }
}
