package com.kitsunescan.feature

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.FrameMetrics
import android.view.Window
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import com.kitsunescan.engine.renderer.Adjustment
import com.kitsunescan.engine.renderer.PageFilter
import com.kitsunescan.core.data.AdjustmentRow
import com.kitsunescan.core.data.MaskRow
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.R
import com.kitsunescan.core.data.LocalAiPreferences
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.core.data.RestorationRow
import com.kitsunescan.core.designsystem.CanvasTone
import com.kitsunescan.feature.editor.EditorPreviewStage
import com.kitsunescan.feature.editor.EditorViewModel
import com.kitsunescan.feature.editor.WorkspaceVisualBounds
import com.kitsunescan.feature.editor.WorkspaceVisualBoundsKey
import com.kitsunescan.feature.editor.WorkspaceVisualMode
import com.kitsunescan.engine.renderer.BrushStrokes
import com.kitsunescan.engine.renderer.BrushTool
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.math.roundToInt

/**
 * End-to-end API 36 instrumentation tests for Phase 03-3:
 * S11 real Local AI entry (empty & installed), S12 progress, S13 real compare,
 * S36 candidate and draft touch-up, legacy masks, undo/redo, and Room persistence.
 */
@RunWith(AndroidJUnit4::class)
class EditorLocalAiAndTouchUpTest {
    @Test
    fun unchangedBrushAndCropReenterWithoutRenderingAndPhysicalSizeReusesDisplay() {
        val page = seedAlignedRestoration()
        openEditor(page)
        val editor = editorViewModel()
        val first = checkNotNull(editor.state.value.bitmap)
        val renderer = data().renderer
        val count = java.util.concurrent.atomic.AtomicInteger()
        renderer.onLayerRender = { count.incrementAndGet() }
        try {
            repeat(2) {
                click("editor-tab-4")
                awaitEnabled("brush-tool-erase")
                assertSame(first, editor.brushPresentation?.displayed?.images?.preview?.base)
                click("brush-back")
                awaitEnabled("editor-tab-0")
                assertEquals(1, count.get())
            }
            repeat(2) {
                click("editor-tab-0")
                awaitEnabled("geometry-back")
                click("geometry-back")
                awaitEnabled("editor-done")
                assertEquals(2, count.get())
            }
            ui.runOnIdle { editor.physicalSize(com.kitsunescan.engine.output.MmSize(210.0, 297.0)) }
            awaitEnabled("editor-done")
            assertSame(first, editor.state.value.bitmap)
            assertTrue(editor.state.value.dirty)
            assertEquals(2, count.get())
        } finally {
            renderer.onLayerRender = null
        }
    }

    @Test
    fun candidateWriteFailureShowsMessageAboveComparisonControlsAndCanRetryOnce() {
        importSyntheticModel()
        val page = seedPage()
        openEditor(page)
        click("editor-tab-3")
        click("ai-run")
        awaitEnabled("mock-apply", 45_000)
        val editor = editorViewModel()
        val candidate = checkNotNull(editor.state.value.candidate)
        val before = runBlocking { data().documents.head(page) }
        editor.beforeWrite = { throw java.io.IOException("Injected candidate write failure") }
        click("mock-apply")
        awaitEnabled("mock-apply")
        val message = ui.onNodeWithText(context.getString(R.string.editor_error))
        message.assertIsDisplayed()
        val bottom = ui.onNodeWithTag("workspace-bottom").fetchSemanticsNode().boundsInRoot
        assertTrue(message.fetchSemanticsNode().boundsInRoot.bottom <= bottom.top + 1f)
        assertSame(candidate, editor.state.value.candidate)
        assertEquals(candidate.draft, runBlocking { data().documents.beginDraft(page) })
        assertEquals(before, runBlocking { data().documents.head(page) })
        editor.beforeWrite = {}
        ui.runOnIdle {
            editor.applyCandidate()
            editor.applyCandidate()
        }
        awaitEnabled("editor-done")
        assertNull(editor.state.value.candidate)
        val next = checkNotNull(editor.state.value.draft)
        assertEquals(before.generation + 1, next.baseGeneration)
        assertTrue(candidate.draft.token != next.token)
        assertFalse(editor.state.value.dirty)
        assertEquals(next.workingRevisionId, runBlocking { data().documents.current(page).id })
        assertEquals(candidate.row.id, runBlocking { data().documents.renderSnapshot(page).restoration?.id })
        assertEquals(candidate.row.id, editor.state.value.snapshot?.restoration?.id)
        message.assertDoesNotExist()
    }

    private val motion = object : MotionDurationScale {
        override var scaleFactor = Settings.Global.getFloat(
            InstrumentationRegistry.getInstrumentation().targetContext.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE, 1f
        )
    }
    @get:Rule val ui = createAndroidComposeRule<MainActivity>(effectContext = motion)

    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private var documentId: String? = null

    private fun data() = runBlocking { ScanData.get(context) }

    private fun seedPage(width: Int = 96, height: Int = 128, markers: Boolean = false): String = runBlocking {
        val data = data()
        val doc = data.documents.createDocument("AI-CI-" + UUID.randomUUID())
        documentId = doc.id
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint().apply { color = Color.rgb(30, 80, 200) }
        canvas.drawRect(12f, 12f, width - 12f, height - 12f, paint)
        if (markers) drawRegistrationPage(canvas)
        val bytes = bitmap.pngBytes()
        data.importer.import(doc.id, "IMAGE") { ByteArrayInputStream(bytes) }
        data.documents.observePages(doc.id).first().first().id
    }

    private fun drawRegistrationPage(canvas: Canvas) {
        canvas.drawColor(Color.WHITE)
        canvas.save()
        canvas.scale(canvas.width.toFloat(), canvas.height.toFloat())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.DKGRAY
        paint.strokeWidth = .002f
        for (column in 1..7) {
            val x = column / 8f
            canvas.drawLine(x, .05f, x, .95f, paint)
        }
        for (row in 1..7) {
            val y = row / 8f
            canvas.drawLine(.05f, y, .95f, y, paint)
        }
        paint.color = Color.MAGENTA
        canvas.drawRect(.206f, .28f, .224f, .65f, paint)
        canvas.drawRect(.10f, .352f, .43f, .376f, paint)
        paint.color = Color.rgb(30, 80, 200)
        canvas.drawRect(.66f, .22f, .87f, .43f, paint)
        paint.color = Color.BLACK
        paint.textSize = .028f
        canvas.drawText("W8 | 123 · L1", .085f, .79f, paint)
        canvas.restore()
    }

    private fun Bitmap.pngBytes(): ByteArray = ByteArrayOutputStream().use {
        compress(Bitmap.CompressFormat.PNG, 100, it)
        recycle()
        it.toByteArray()
    }

    private fun seedAlignedRestoration(hasReference: Boolean = true, white: Int? = 241,
        markers: Boolean = false, legacyRegions: String? = null): String {
        val pageId = seedPage(width = 1536, height = 896, markers = markers)
        runBlocking {
            val source = data()
            val snapshot = source.documents.renderSnapshot(pageId)
            val geometry = snapshot.geometry
            val result = Bitmap.createBitmap(geometry.width, geometry.height, Bitmap.Config.ARGB_8888)
                .apply {
                    if (markers) drawRegistrationPage(Canvas(this)) else eraseColor(Color.GREEN)
                }.pngBytes()
            val output = source.assets.ingest("RESTORATION") { ByteArrayInputStream(result) }
            val pixels = ByteArray((geometry.width * geometry.height + 7) / 8) { 0xff.toByte() }
            val packed = ByteBuffer.allocate(12 + pixels.size)
                .putInt(0x4b425231).putInt(geometry.width).putInt(geometry.height).put(pixels).array()
            val reference = if (hasReference) source.assets.ingest("BINARY_REFERENCE") { ByteArrayInputStream(packed) } else null
            val draft = source.documents.beginDraft(pageId)
            val row = RestorationRow(
                UUID.randomUUID().toString(), geometry.id, snapshot.page.sourceAssetId, output.id,
                "ci-synthetic", "1", "hash", "{}", "CPU", geometry.width, geometry.height, true, reference?.id, white
            )
            val mask = legacyRegions?.let { MaskRow(UUID.randomUUID().toString(), geometry.id, it) }
            val applied = source.documents.applyRestorationCandidate(draft, draft.workingRevisionId, row, mask)
            source.documents.commitDraft(pageId, applied.token, applied.generation)
        }
        return pageId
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
            throw AssertionError("Timed out waiting for tag $tag\n" + ui.onAllNodes(isRoot()).fetchSemanticsNodes().joinToString("\n"), e)
        }
    }

    private fun awaitEnabled(tag: String, timeoutMs: Long = 30_000) {
        try {
            ui.waitUntil(timeoutMs) {
                ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("Timed out waiting for enabled $tag\n" + ui.onAllNodes(isRoot()).fetchSemanticsNodes().joinToString("\n"), e)
        }
    }

    private fun SemanticsNodeInteraction.scrollToIfScrollable(): SemanticsNodeInteraction {
        val hasScrollableParent = generateSequence(fetchSemanticsNode().parent) { it.parent }
            .any { SemanticsActions.ScrollBy in it.config }
        return if (hasScrollableParent) performScrollTo() else this
    }

    private fun click(tag: String, timeoutMs: Long = 30_000) {
        awaitEnabled(tag, timeoutMs)
        val node = ui.onNodeWithTag(tag)
        if (tag in listOf("ai-run", "ai-import-model", "ai-open-settings", "mock-run", "mock-fail") || tag.startsWith("quality-")) node.performScrollTo()
        node.performClick()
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

    private fun screenshot(name: String, captureComposeFrame: Boolean = false) {
        if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") != "true") return
        ui.waitForIdle()
        val directory = File(context.cacheDir, "comparison-screenshots").apply { mkdirs() }
        val image = if (captureComposeFrame) ui.onRoot().captureToImage().asAndroidBitmap()
            else {
                ui.awaitScreenshotFrames(name)
                checkNotNull(inst.uiAutomation.takeScreenshot())
            }
        try {
            File(directory, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            image.recycle()
        }
    }

    @After
    fun cleanup() = runBlocking {
        data().aiPreferences.resetDefaults()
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
        ui.onNodeWithTag("editor-region-restore").assertDoesNotExist()

        // Jump straight to S19 Model management and return directly to the open editor session.
        click("ai-import-model")
        awaitTag("models-empty")
        ui.onNodeWithTag("models-import-button").assertExists()

        click("settings-back")
        awaitTag("ai-no-model-card")
        assertNull(runBlocking { data().documents.renderSnapshot(pageId).restoration })
    }

    @Test
    fun s11DisablesStartBeyondInferencePixelLimit() {
        clearAllModels()
        importSyntheticModel()
        data().aiPreferences.updatePreset(com.kitsunescan.engine.ai.QualityPreset.BALANCED) {
            it.copy(scaleMode = com.kitsunescan.engine.ai.QualityScaleMode.X2)
        }
        val pageId = seedPage(width = 2400, height = 2000)
        openEditor(pageId)
        click("editor-tab-3")
        awaitTag("quality-scale-estimate")
        ui.onNodeWithTag("quality-scale-estimate").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("ai-run").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun s11BalancedOnlyAndRgbResultUsesOriginalForBrushes() {
        clearAllModels()
        importSyntheticModel()
        data().aiPreferences.updatePreset(com.kitsunescan.engine.ai.QualityPreset.BALANCED) {
            it.copy(scaleMode = com.kitsunescan.engine.ai.QualityScaleMode.X1)
        }
        val pageId = seedPage()
        openEditor(pageId)
        click("editor-tab-3")
        awaitTag("paper-mode")
        ui.onNodeWithTag("quality-preset-BALANCED").assertDoesNotExist()
        ui.onNodeWithTag("quality-advanced").assertDoesNotExist()
        ui.onNodeWithTag("paper-mode").performScrollTo().performClick()
        ui.onNodeWithTag("paper-NONE").performClick()
        ui.onNodeWithTag("paper-mode").assertTextContains(context.getString(com.kitsunescan.R.string.paper_none))
        ui.onNodeWithTag("paper-edges").performScrollTo().performClick()
        ui.onNodeWithTag("paper-edges").assertIsOff()
        ui.onNodeWithTag("paper-ink").assertIsOff()
        assertEquals(false, LocalAiPreferences(context).current.binarizationEnabled)
        click("ai-run")
        awaitEnabled("mock-apply", timeoutMs = 45_000)
        for (tag in listOf("compare-reference-true", "compare-preset-BALANCED",
            "compare-handwriting-threshold", "compare-quality-advanced")) {
            ui.onNodeWithTag(tag).assertDoesNotExist()
        }
        awaitEnabled("compare-local-brush")
        ui.onNodeWithTag("compare-brush-reason").assertDoesNotExist()
        ui.onNodeWithTag("brush-canvas").assertDoesNotExist()
        click("compare-more")
        awaitEnabled("compare-reprocess")
        ui.onNodeWithTag("compare-region-restore").assertDoesNotExist()
        ui.onNodeWithTag("compare-regions-badge").assertDoesNotExist()
        click("compare-reprocess")
        click("compare-continue")
        click("mock-apply")
        awaitEnabled("editor-done")
        click("editor-done")
        awaitEnabled("page-$pageId")
        val snapshot = runBlocking { data().documents.renderSnapshot(pageId) }
        val row = checkNotNull(snapshot.restoration)
        val effective = org.json.JSONObject(row.configJson).getJSONObject("effectiveConfig")
        assertEquals("BALANCED", effective.getString("preset"))
        assertEquals(1.0, effective.getDouble("scale"), 0.0)
        assertEquals("HORIZONTAL_FLIP", effective.getString("mirror"))
        assertEquals(false, effective.getBoolean("binarizationEnabled"))
        assertNull(row.rgbReferenceAssetId)
        assertNull(row.binaryReferenceAssetId)
        assertNull(row.whiteBackground)
        assertNull(snapshot.mask)
        click("page-$pageId")
        awaitEnabled("editor-done")
        click("editor-tab-4")
        awaitEnabled("brush-tool-restore")
        awaitEnabled("brush-tool-erase")
        click("brush-back")
        awaitEnabled("editor-tab-3")
        click("editor-tab-3")
        awaitTag("ai-local-card")
        ui.onNodeWithTag("editor-region-restore").assertDoesNotExist()
        ui.onNodeWithTag("editor-local-brush").assertDoesNotExist()
    }

    @Test
    fun comparisonReturnClosesTheSheetAndReprocessOpensTheManualChoice() {
        clearAllModels()
        importSyntheticModel()
        val page = seedPage()
        openEditor(page)
        val original = runBlocking { data().documents.beginDraft(page).workingRevisionId }
        click("editor-tab-3")
        click("ai-run")
        awaitEnabled("mock-apply", 45_000)
        click("compare-back")
        click("compare-continue")
        awaitEnabled("mock-apply")
        click("compare-back")
        click("compare-confirm-discard")
        awaitEnabled("editor-tab-3")
        ui.onNodeWithTag("paper-mode").assertDoesNotExist()
        assertEquals(original, runBlocking { data().documents.beginDraft(page).workingRevisionId })

        click("editor-tab-3")
        click("ai-run")
        awaitEnabled("mock-apply", 45_000)
        data().aiPreferences.setBinarizationEnabled(false)
        click("compare-more")
        click("compare-reprocess")
        click("compare-confirm-discard")
        awaitEnabled("ai-run")
        ui.onNodeWithTag("paper-mode").performScrollTo().assertTextContains(context.getString(R.string.paper_none))
        ui.onNodeWithTag("compare-canvas").assertDoesNotExist()
        assertEquals(original, runBlocking { data().documents.beginDraft(page).workingRevisionId })
    }

    @Test
    fun candidateFromAnOlderDraftCannotReplaceTheCurrentDraft() {
        clearAllModels()
        importSyntheticModel()
        val page = seedPage()
        openEditor(page)
        click("editor-tab-3")
        click("ai-run")
        awaitEnabled("mock-apply", 45_000)
        val persisted = runBlocking {
            val source = data().documents
            source.savePhysicalSize(source.beginDraft(page), com.kitsunescan.engine.output.MmSize(210.0, 297.0))
        }
        click("mock-apply")
        awaitEnabled("editor-done")
        ui.onNodeWithTag("compare-canvas").assertDoesNotExist()
        val current = runBlocking { data().documents.beginDraft(page) }
        assertEquals(persisted, current)
        assertNull(runBlocking { data().documents.renderSnapshot(page, current.workingRevisionId).restoration })
        // Commit the concurrent draft through the editor to verify it adopted the persisted generation.
        click("editor-done")
        awaitEnabled("page-$page")
        assertEquals(persisted.workingRevisionId, runBlocking { data().documents.renderSnapshot(page).revision.id })
    }

    @Test
    fun realLocalAiOnDraftGeometryRetriesAndCommitsAllBrushSessions() {
        data().aiPreferences.setBinarizationEnabled(true)
        clearAllModels()
        importSyntheticModel()
        val pageId = seedPage(width = 96, height = 128)
        openEditor(pageId)

        // Mutate geometry inside the active draft without committing first.
        click("editor-tab-0")
        click("geometry-rotate")
        click("editor-rotate")
        click("geometry-ratio")
        ui.onNodeWithTag("geometry-ratio-perspective").assertIsSelected()
        click("geometry-ratio-square")
        ui.onNodeWithTag("geometry-ratio-square").assertIsSelected()
        click("geometry-back")
        awaitEnabled("editor-undo")
        assertEquals(96, runBlocking { data().documents.renderSnapshot(pageId).geometry.width })

        // Run real local AI via S11 -> S12 -> S13 against the rotated and cropped draft geometry.
        click("editor-tab-3")
        awaitTag("ai-local-card")
        click("ai-run")

        // Real AI comparison screen (no Mock warning banner).
        awaitEnabled("mock-apply", timeoutMs = 45_000)
        ui.onNodeWithTag("compare-mock-banner").assertDoesNotExist()
        ui.onNodeWithTag("compare-handle").assertDoesNotExist()
        click("compare-slide-toggle")
        ui.onNodeWithTag("compare-handle").assertExists()

        click("compare-back")
        click("compare-continue")
        ui.onNodeWithTag("compare-handle").assertIsEnabled()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        ui.onNodeWithTag("compare-slide-toggle").assertIsOn()

        val editor = editorViewModel()
        val candidateId = checkNotNull(editor.state.value.candidate).row.id
        val draftBeforeBrush = runBlocking { data().documents.beginDraft(pageId).workingRevisionId }
        click("compare-local-brush")
        awaitTag("brush-canvas")
        click("brush-slide-toggle")
        click("brush-tool-erase")
        ui.onNodeWithTag("brush-canvas").performTouchInput { click(center + Offset(18f, 0f)) }
        editor.beforePreview = { if (it == EditorPreviewStage.CANDIDATE) error("Fail candidate refresh") }
        click("brush-back")
        awaitEnabled("compare-preview-retry")
        ui.onNodeWithTag("mock-apply").assertIsNotEnabled()
        ui.onNodeWithTag("compare-local-brush").assertIsNotEnabled()
        ui.runOnIdle { editor.applyCandidate() }
        assertTrue(editor.state.value.candidatePreviewFailed)
        val resume = pausePreview(editor, EditorPreviewStage.CANDIDATE) { click("compare-preview-retry") }
        try {
            ui.onNodeWithTag("mock-apply").assertIsNotEnabled()
            ui.runOnIdle { editor.applyCandidate() }
            assertTrue(editor.state.value.candidatePreviewUpdating)
            assertEquals(draftBeforeBrush, runBlocking { data().documents.beginDraft(pageId).workingRevisionId })
        } finally { resume() }
        awaitEnabled("mock-apply")
        click("compare-back")
        click("compare-continue")
        click("compare-local-brush")
        awaitEnabled("brush-tool-restore")
        val previous = checkNotNull(editor.state.value.brushSession).snapshot.mask
        assertEquals("[]", previous?.regionsJson)
        assertEquals(BrushTool.ERASE, BrushStrokes.parse(previous?.strokesJson).single().tool)
        click("brush-slide-toggle")
        click("brush-tool-restore")
        ui.onNodeWithTag("brush-canvas").performTouchInput { click(center - Offset(24f, 0f)) }
        click("brush-back")
        awaitEnabled("mock-apply")
        assertEquals(draftBeforeBrush, runBlocking { data().documents.beginDraft(pageId).workingRevisionId })
        assertEquals(2, editor.state.value.candidateSession?.history?.past?.size)
        for (count in listOf(1, 0, 1, 2)) {
            click(if (count < checkNotNull(editor.state.value.candidateSession).strokes.size) "compare-undo" else "compare-redo")
            awaitEnabled("mock-apply")
            assertEquals(count, editor.state.value.candidateSession?.strokes?.size)
            assertEquals(candidateId, editor.state.value.candidate?.row?.id)
            assertEquals(draftBeforeBrush, editor.state.value.draft?.workingRevisionId)
        }
        val finalQuality = checkNotNull(editor.state.value.candidate)
        assertEquals(candidateId, finalQuality.row.id)
        val preview = checkNotNull(finalQuality.after.copy(Bitmap.Config.ARGB_8888, false))
        assertNull(finalQuality.retained)
        assertNotNull(finalQuality.row.binaryReferenceAssetId)
        for (tag in listOf("compare-reference-true", "compare-preset-BALANCED",
            "compare-handwriting-threshold", "compare-quality-advanced")) {
            ui.onNodeWithTag(tag).assertDoesNotExist()
        }
        ui.onNodeWithTag("compare-regions-badge").assertDoesNotExist()
        click("compare-more")
        click("compare-reprocess")
        ui.onNodeWithText(context.getString(R.string.compare_reprocess_title)).assertIsDisplayed()
        click("compare-continue")
        click("mock-apply")
        awaitEnabled("editor-undo")
        assertEquals(finalQuality.row.outputAssetId, editor.state.value.snapshot?.restoration?.outputAssetId)
        val applied = checkNotNull(editor.state.value.snapshot)
        assertEquals(applied.revision, runBlocking { data().documents.current(pageId) })
        assertFalse(editor.state.value.dirty)
        click("editor-undo")
        awaitEnabled("editor-redo")
        assertEquals(draftBeforeBrush, editor.state.value.draft?.workingRevisionId)
        assertTrue(editor.state.value.dirty)
        assertEquals(applied.revision, runBlocking { data().documents.current(pageId) })
        click("editor-redo")
        awaitEnabled("editor-undo")
        assertEquals(applied.revision.id, editor.state.value.snapshot?.revision?.id)
        assertEquals(finalQuality.row.id, applied.restoration?.id)
        assertFalse(editor.state.value.dirty)

        click("editor-tab-3")
        awaitTag("ai-local-card")
        ui.onNodeWithTag("editor-region-restore").assertDoesNotExist()
        systemBack()
        awaitEnabled("editor-done")

        // The real result, crop and both sets of strokes are already saved. No S05 confirmation.
        click("editor-back")
        awaitEnabled("page-$pageId")
        assertFalse(runBlocking { data().documents.hasActiveDraft(pageId) })

        val committed = runBlocking { data().documents.renderSnapshot(pageId) }
        assertEquals(applied.revision.id, committed.revision.id)
        assertEquals(96, committed.geometry.width)
        assertEquals(96, committed.geometry.height)
        val restoration = committed.restoration
        assertNotNull(restoration)
        assertEquals("CPU", restoration!!.actualBackend)
        assertTrue(restoration.aligned)
        assertEquals(committed.geometry.id, restoration.geometryId)
        assertEquals(96, restoration.width)
        assertEquals(96, restoration.height)
        assertTrue(restoration.configJson.contains("\"schemaVersion\":1"))
        assertTrue(restoration.configJson.contains("\"actualBackend\":\"CPU\""))

        val mask = committed.mask
        assertNotNull(mask)
        assertNotNull(mask?.strokesJson)
        assertEquals(committed.geometry.id, mask!!.geometryId)
        assertEquals("[]", mask.regionsJson)
        assertEquals(listOf(BrushTool.ERASE, BrushTool.RESTORE), BrushStrokes.parse(mask.strokesJson).map { it.tool })

        // Verify unified PageRenderer renders the committed geometry + real AI + L3 mask cleanly.
        val rendered = runBlocking { data().renderer.render(committed, RenderSpec(maxEdge = 256)) }
        try {
            assertEquals(96, rendered.width)
            assertEquals(96, rendered.height)
            assertTrue(preview.sameAs(rendered))
        } finally {
            preview.recycle()
            rendered.recycle()
        }
    }

    @Test
    fun cropConfirmationPreservesAiAndManualResultsUntilRealChangeIsAccepted() {
        val pageId = seedAlignedRestoration()
        val original = runBlocking {
            val source = data()
            val snapshot = source.documents.renderSnapshot(pageId)
            val draft = source.documents.beginDraft(pageId)
            val mask = MaskRow(UUID.randomUUID().toString(), snapshot.geometry.id, "[[0.1,0.1,0.4,0.4]]")
            val masked = source.documents.saveMaskChange(draft, mask)
            val adjusted = source.documents.saveEditorChange(masked, null,
                AdjustmentRow(UUID.randomUUID().toString(), pageId, Adjustment(brightness = 10, filter = PageFilter.GRAYSCALE).json()))
            source.documents.commitDraft(pageId, adjusted.token, adjusted.generation)
            source.documents.renderSnapshot(pageId)
        }
        openEditor(pageId)
        fun enter() {
            click("editor-tab-0")
            awaitEnabled("geometry-back")
        }
        fun draftSnapshot() = runBlocking {
            val source = data()
            val draft = source.documents.beginDraft(pageId)
            source.documents.renderSnapshot(pageId, draft.workingRevisionId)
        }
        fun assertPreserved() {
            val snap = draftSnapshot()
            assertEquals(original.revision.id, snap.revision.id)
            assertEquals(original.restoration?.id, snap.restoration?.id)
            assertEquals(original.mask?.id, snap.mask?.id)
            assertEquals(original.geometry, snap.geometry)
            assertEquals(original.adjustment?.id, snap.adjustment?.id)
        }
        enter()
        click("geometry-back")
        awaitEnabled("editor-done")
        assertPreserved()
        enter()
        click("geometry-rotate")
        click("editor-rotate")
        click("geometry-rotate-left")
        click("geometry-back")
        awaitEnabled("editor-done")
        assertPreserved()
        enter()
        click("geometry-rotate")
        click("editor-rotate")
        click("geometry-back")
        click("geometry-discard")
        awaitEnabled("editor-done")
        assertPreserved()
        enter()
        click("geometry-rotate")
        click("editor-rotate")
        click("geometry-back")
        awaitTag("geometry-confirm-invalidate")
        click("geometry-keep-editing")
        awaitEnabled("geometry-back")
        assertPreserved()
        click("geometry-back")
        click("geometry-confirm-invalidate")
        awaitEnabled("editor-undo")
        val updated = draftSnapshot()
        assertNull(updated.restoration)
        assertNull(updated.mask)
        assertNull(updated.adjustment)
        assertEquals(original.geometry.height, updated.geometry.width)
        click("editor-undo")
        awaitEnabled("editor-redo")
        assertPreserved()
        click("editor-done")
        awaitEnabled("page-$pageId")
    }

    @Test
    fun mockReplacementClearsLegacyRegionsAndUsesOriginal() {
        clearAllModels()
        val pageId = seedAlignedRestoration(hasReference = false, white = null, legacyRegions = "[[0,0,1,1]]")
        openEditor(pageId)
        awaitEnabled("editor-tab-4")
        click("editor-tab-3")
        click("mock-run")
        awaitEnabled("mock-apply")
        click("compare-more")
        awaitEnabled("compare-reprocess")
        ui.onNodeWithTag("compare-region-restore").assertDoesNotExist()
        click("compare-reprocess")
        click("compare-continue")
        awaitEnabled("compare-local-brush")
        ui.onNodeWithTag("compare-brush-reason").assertDoesNotExist()
        ui.onNodeWithTag("brush-canvas").assertDoesNotExist()
        click("mock-apply")
        click("editor-done")
        awaitEnabled("page-$pageId")
        val saved = runBlocking { data().documents.renderSnapshot(pageId) }
        assertEquals("MOCK", saved.restoration?.actualBackend)
        assertNull(saved.mask)
    }

    @Test
    fun comparisonActionsAndPanelsRemainReachable() {
        clearAllModels()
        importSyntheticModel()
        val pageId = seedPage()
        openEditor(pageId)
        click("editor-tab-3")
        awaitEnabled("ai-run")
        ui.onNodeWithTag("ai-run").performScrollTo().assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
        awaitEnabled("compare-slide-toggle", timeoutMs = 45_000)
        val topActions = listOf("compare-undo", "compare-redo", "compare-more").map { tag ->
            ui.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        }
        topActions.zipWithNext().forEach { (left, right) -> assertTrue(left.right <= right.left) }
        val slide = ui.onNodeWithTag("compare-slide-toggle").assertIsOff()
        ui.onNodeWithTag("compare-handle").assertDoesNotExist()
        slide.performClick().assertIsOn()
        val original = ui.onNodeWithTag("compare-hold-original")
        val handle = ui.onNodeWithTag("compare-handle").assertIsDisplayed()
        val compareCanvas = ui.onNodeWithTag("compare-canvas").fetchSemanticsNode().boundsInRoot
        assertComparisonTouchTargets("compare")
        for (action in listOf("back", "undo", "redo", "more")) {
            ui.onNodeWithTag("compare-$action").assertIsDisplayed()
        }
        val originalOn = originalPreviewState(R.string.compare_original_preview_on)
        val originalOff = originalPreviewState(R.string.compare_original_preview_off)

        for (sliding in listOf(true, false)) {
            if (sliding) handle.assertExists() else handle.assertDoesNotExist()
            original.assertIsEnabled().performTouchInput { down(center) }
            original.assert(originalOn)
            slide.assertIsNotEnabled()
            handle.assertDoesNotExist()
            if (sliding) original.performTouchInput { up() } else original.performTouchInput { cancel() }
            original.assert(originalOff)
            slide.assertIsEnabled()
            if (sliding) {
                handle.assertExists()
                slide.performClick().assertIsOff()
            }
            assertEquals(compareCanvas, ui.onNodeWithTag("compare-canvas").fetchSemanticsNode().boundsInRoot)
        }
        original.performSemanticsAction(SemanticsActions.OnClick)
        original.assert(originalOn)
        slide.assertIsOff().assertIsNotEnabled()
        original.performSemanticsAction(SemanticsActions.OnClick)
        original.assert(originalOff)
        slide.assertIsOff().assertIsEnabled()

        val brush = ui.onNodeWithTag("compare-local-brush").scrollToIfScrollable().assertIsDisplayed()
        val apply = ui.onNodeWithTag("mock-apply").assertIsDisplayed()
        val brushBounds = brush.fetchSemanticsNode().boundsInRoot
        val applyBounds = apply.fetchSemanticsNode().boundsInRoot
        assertTrue(brushBounds.right < applyBounds.left)
        assertEquals(brushBounds.top, applyBounds.top, 1f)
        brush.performClick()

        awaitTag("brush-canvas")
        val brushCanvas = ui.onNodeWithTag("brush-canvas").assertIsDisplayed().fetchSemanticsNode()
        assertTrue(brushCanvas.boundsInRoot.height > 0f)
        assertComparisonTouchTargets("brush")
        ui.onNodeWithTag("brush-slide-toggle").assertIsOff().performClick().assertIsOn()
        ui.onNodeWithTag("brush-compare-handle").assertIsDisplayed()
        val title = ui.onNodeWithTag("brush-title")
        assertTrue(title.fetchSemanticsNode().boundsInRoot.height <= with(ui.density) { 64.dp.toPx() } + 1)
        title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { readLayout ->
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            assertTrue(readLayout(layouts))
            assertTrue(layouts.none { it.hasVisualOverflow })
        }
        ui.onNodeWithTag("brush-undo").assertIsDisplayed()
        ui.onNodeWithTag("brush-redo").assertIsDisplayed()
        ui.onNodeWithTag("brush-back").assertIsDisplayed()
        ui.onNodeWithTag("brush-apply").assertDoesNotExist()
        screenshot("s36-adaptive-layout", captureComposeFrame = true)
        ui.onNodeWithTag("brush-tool-restore").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("brush-tool-erase").performScrollTo().assertIsDisplayed()

        click("brush-back")
        ui.onNodeWithTag("compare-slide-toggle").assertIsOff()
        ui.onNodeWithTag("compare-handle").assertDoesNotExist()
        click("compare-slide-toggle")
        ui.onNodeWithTag("compare-handle").assertIsDisplayed()

        ui.onNodeWithTag("compare-regions-badge").assertDoesNotExist()
        awaitEnabled("compare-slide-toggle")
        val status = ui.onNodeWithTag("compare-status").assertIsDisplayed()
        status.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { readLayout ->
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            assertTrue(readLayout(layouts))
            val layout = layouts.single()
            val text = layout.layoutInput.text.text
            assertTrue("Expected all characters to be visible in \"$text\"", layout.lineCount > 0)
            assertEquals(text, text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
            assertTrue("Unexpected ellipsis in \"$text\"", (0 until layout.lineCount).none { layout.isLineEllipsized(it) })
        }
        assertEquals(compareCanvas, ui.onNodeWithTag("compare-canvas").fetchSemanticsNode().boundsInRoot)
        original.performSemanticsAction(SemanticsActions.OnClick)
        original.assert(originalOn)
        slide.assertIsOn().assertIsNotEnabled()
        assertEquals(compareCanvas, ui.onNodeWithTag("compare-canvas").fetchSemanticsNode().boundsInRoot)
        original.performSemanticsAction(SemanticsActions.OnClick)
        original.assert(originalOff)
        slide.assertIsOn().assertIsEnabled()
        screenshot("s13-adaptive-layout", captureComposeFrame = true)
    }

    private fun originalPreviewState(description: Int) =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(description))

    private fun assertComparisonTouchTargets(prefix: String) {
        val minimum = with(ui.density) { 48.dp.toPx() }
        val slide = ui.onNodeWithTag("$prefix-slide-toggle").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val original = ui.onNodeWithTag("$prefix-hold-original").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        for (target in listOf(slide, original)) {
            assertTrue(target.width >= minimum - 1f)
            assertTrue(target.height >= minimum - 1f)
        }
        assertTrue(slide.right <= original.left)
        assertEquals(slide.center.y, original.center.y, 1f)
    }

    @Test
    fun brushesInheritComparisonAndOnlyConfirmWithNewStrokes() {
        clearAllModels()
        importSyntheticModel()
        val pageId = seedPage()
        openEditor(pageId)
        click("editor-tab-3")
        awaitEnabled("ai-run")
        ui.onNodeWithTag("editor-region-restore").assertDoesNotExist()
        ui.onNodeWithTag("ai-run").performScrollTo().assertIsDisplayed()
        screenshot("s11-handwriting")
        click("ai-run")
        awaitEnabled("compare-local-brush", timeoutMs = 45_000)
        ui.onNodeWithTag("compare-slide-toggle").assertIsOff()
        screenshot("s13-result", captureComposeFrame = true)
        click("compare-slide-toggle")
        ui.onNodeWithTag("compare-handle").assertIsDisplayed()
        screenshot("s13-slide", captureComposeFrame = true)
        click("compare-back")
        screenshot("s13-discard")
        click("compare-continue")
        click("compare-local-brush")
        awaitTag("brush-canvas")
        ui.onNodeWithTag("brush-slide-toggle").assertIsOn()
        assertBrushBlocked()
        click("brush-slide-toggle")
        screenshot("s36-result")
        ui.onNodeWithTag("brush-hold-original").assertIsDisplayed().performTouchInput { down(center); up() }
        val brushCanvas = ui.onNodeWithTag("brush-canvas")
        val isMagnifying = SemanticsMatcher.expectValue(
            androidx.compose.ui.semantics.SemanticsProperties.StateDescription,
            context.getString(R.string.brush_lens)
        )
        click("brush-tool-erase")
        screenshot("s36-erase")
        brushCanvas.performTouchInput { down(center); moveTo(center + Offset(12f, 0f)) }
        brushCanvas.assert(isMagnifying)
        ui.onNodeWithTag("brush-magnifier").assertIsDisplayed()
        // PixelCopy synchronizes with the active Compose frame. The system capture
        // can still return the previous display frame when this pointer stays down.
        screenshot("s36-magnifier", captureComposeFrame = true)
        brushCanvas.performTouchInput { moveTo(percentOffset(.5f, .05f)) }
        screenshot("s36-magnifier-bottom", captureComposeFrame = true)
        brushCanvas.performTouchInput { down(1, center + Offset(40f, 30f)); move() }
        brushCanvas.assert(!isMagnifying)
        brushCanvas.performTouchInput { up(1); up() }
        assertBrushBlocked()

        click("brush-tool-restore")
        brushCanvas.performTouchInput { down(center) }
        brushCanvas.assert(isMagnifying)
        brushCanvas.performTouchInput { up() }
        brushCanvas.assert(!isMagnifying)
        awaitBrushReady()
        click("brush-undo")
        assertBrushBlocked()
        click("brush-redo")
        click("brush-back")
        awaitEnabled("mock-apply")
        ui.onNodeWithTag("compare-slide-toggle").assertIsOn()
        click("compare-more")
        awaitEnabled("compare-reprocess")
        ui.onNodeWithTag("compare-region-restore").assertDoesNotExist()
        ui.onNodeWithTag("compare-regions-badge").assertDoesNotExist()
        screenshot("s13-more")
        click("compare-reprocess")
        ui.onNodeWithText(context.getString(R.string.compare_reprocess_title)).assertIsDisplayed()
        click("compare-continue")
        click("mock-apply")
        awaitEnabled("editor-done")
        click("editor-done")
        awaitEnabled("page-$pageId")
        val committed = runBlocking { data().documents.renderSnapshot(pageId) }
        assertNotNull(committed.mask?.strokesJson)

        click("page-$pageId")
        awaitEnabled("editor-tab-4")
        // Touch the row's physical center to verify the third slot actually opens S36.
        ui.onNodeWithTag("editor-main-tools", useUnmergedTree = true).performTouchInput { click(center) }
        awaitTag("brush-canvas")
        ui.onNodeWithTag("brush-slide-toggle").assertIsOff()
        ui.onNodeWithTag("brush-compare-handle").assertDoesNotExist()
        ui.onNodeWithTag("brush-undo").assertIsNotEnabled()
        assertBrushBlocked()
        click("brush-back")
        awaitEnabled("editor-tab-4")
        assertEquals(committed.revision.id, runBlocking { data().documents.renderSnapshot(pageId).revision.id })
    }

    @Test
    fun compareHandleKeepsBothAxesAndTheZoomedViewportAcrossBrushRoundTrips() {
        clearAllModels()
        importSyntheticModel()
        val pageId = seedPage(width = 160, height = 110)
        openEditor(pageId)
        click("editor-tab-3")
        click("ai-run")
        awaitEnabled("mock-apply", timeoutMs = 45_000)
        click("compare-slide-toggle")
        val canvas = ui.onNodeWithTag("compare-canvas")
        val handle = ui.onNodeWithTag("compare-handle")
        fun bounds() = canvas.fetchSemanticsNode().boundsInRoot
        fun center() = handle.fetchSemanticsNode().boundsInRoot.center
        fun split() = handle.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        val initial = center()
        val padding = 16f * context.resources.displayMetrics.density
        val visibleHeight = minOf(bounds().height - padding, (bounds().width - padding) * 110 / 160)
        assertEquals(.5f, split(), .001f)
        assertEquals(bounds().center.x, initial.x, 1f)
        assertEquals(bounds().center.y + visibleHeight * .25f, initial.y, 1f)

        handle.performTouchInput { swipe(center, center + Offset(62f, 0f)) }
        val afterHorizontal = center()
        assertTrue(afterHorizontal.x > initial.x + 40f)
        assertEquals(initial.y, afterHorizontal.y, 1f)
        val afterHorizontalSplit = split()
        handle.performTouchInput { swipe(center, center + Offset(0f, -64f)) }
        assertEquals(afterHorizontalSplit, split(), .001f)
        assertTrue(center().y < afterHorizontal.y - 40f)
        val afterVertical = center()
        handle.performTouchInput { swipe(center, center + Offset(-32f, 33f)) }
        assertTrue(center().x < afterVertical.x - 20f)
        assertTrue(center().y > afterVertical.y + 20f)

        val beforeTop = center()
        val toTop = bounds().top + 1f - beforeTop.y
        handle.performTouchInput { swipe(center, center + Offset(0f, toTop)) }
        val atTop = handle.fetchSemanticsNode().boundsInRoot
        assertTrue(atTop.top >= bounds().center.y - visibleHeight / 2 - 1f)
        assertEquals(beforeTop.x, atTop.center.x, 1f)
        handle.performTouchInput { swipe(center, center + Offset(0f, visibleHeight * .53f)) }
        val beforeToggle = center()
        click("compare-slide-toggle")
        handle.assertDoesNotExist()
        click("compare-slide-toggle")
        assertEquals(beforeToggle, center())

        // Zoom and pan in S13, then move the handle in S36 without changing that viewport.
        canvas.performTouchInput { doubleClick(percentOffset(.24f, .3f)) }
        val beforeComparePan = center().x
        canvas.performTouchInput { swipe(percentOffset(.24f, .3f), percentOffset(.30f, .3f)) }
        assertTrue(center().x > beforeComparePan + 10f)
        val beforeBrushSplit = split()
        val beforeBrushPosition = center() - bounds().topLeft
        val beforeBrushY = beforeBrushPosition.y / bounds().height
        click("compare-local-brush")
        awaitTag("brush-compare-handle")
        val brushCanvas = ui.onNodeWithTag("brush-canvas")
        val brushHandle = ui.onNodeWithTag("brush-compare-handle")
        fun brushBounds() = brushCanvas.fetchSemanticsNode().boundsInRoot
        fun brushCenter() = brushHandle.fetchSemanticsNode().boundsInRoot.center
        fun brushSplit() = brushHandle.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        assertEquals(beforeBrushSplit, brushSplit(), .001f)
        assertEquals(beforeBrushPosition.x, brushCenter().x - brushBounds().left, 2f)
        assertEquals(beforeBrushY, (brushCenter().y - brushBounds().top) / brushBounds().height, .01f)
        brushHandle.performTouchInput { swipe(center, center + Offset(45f, 60f)) }
        val beforeBrushPan = brushCenter().x
        brushCanvas.performTouchInput {
            pinch(percentOffset(.16f, .35f), percentOffset(.20f, .35f),
                percentOffset(.34f, .35f), percentOffset(.38f, .35f))
        }
        assertTrue(brushCenter().x > beforeBrushPan + 10f)
        val movedSplit = brushSplit()
        val movedBrushPosition = brushCenter() - brushBounds().topLeft
        val movedY = movedBrushPosition.y / brushBounds().height
        assertTrue(movedSplit > beforeBrushSplit)
        assertTrue(movedY > beforeBrushY)
        click("brush-slide-toggle")
        click("brush-back")
        awaitTag("compare-handle")
        ui.onNodeWithTag("compare-slide-toggle").assertIsOn()
        assertEquals(movedSplit, split(), .001f)
        assertEquals(movedBrushPosition.x, center().x - bounds().left, 2f)
        assertEquals(movedY, (center().y - bounds().top) / bounds().height, .01f)

        click("compare-local-brush")
        awaitTag("brush-compare-handle")
        assertEquals(movedSplit, brushSplit(), .001f)
        assertEquals(movedY, (brushCenter().y - brushBounds().top) / brushBounds().height, .01f)
        click("brush-back")
        awaitTag("compare-handle")
        // Start on the canvas, then move a second finger on the handle during the pan.
        val splitBeforeSecondFinger = split()
        canvas.performTouchInput {
            down(percentOffset(.20f, .25f))
            moveTo(percentOffset(.32f, .25f))
        }
        val handleLocal = center() - bounds().topLeft
        canvas.performTouchInput {
            down(1, handleLocal)
            moveTo(1, handleLocal + Offset(50f, 0f))
            up(1)
            up()
        }
        assertEquals(splitBeforeSecondFinger, split(), .001f)

        handle.performSemanticsAction(SemanticsActions.SetProgress) { it(.15f) }
        fun assertPanLimitShowsDocument(endFraction: Float = -2f) {
            canvas.performTouchInput {
                swipe(percentOffset(.25f, .30f), percentOffset(endFraction, endFraction))
            }
            val pixels = canvas.captureToImage().toPixelMap()
            assertTrue(pixels[pixels.width / 2, pixels.height / 2] != CanvasTone.DARK_GRAY.color)
        }
        click("compare-slide-toggle")
        assertPanLimitShowsDocument()
        val original = ui.onNodeWithTag("compare-hold-original")
        original.performSemanticsAction(SemanticsActions.OnClick)
        original.assert(originalPreviewState(R.string.compare_original_preview_on))
        // Pan toward the opposite limit so this gesture actually moves the original preview.
        assertPanLimitShowsDocument(endFraction = 2f)
        original.assert(originalPreviewState(R.string.compare_original_preview_on))
        original.performSemanticsAction(SemanticsActions.OnClick)
        original.assert(originalPreviewState(R.string.compare_original_preview_off))
        click("compare-slide-toggle")
        assertPanLimitShowsDocument()
        val edge = handle.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(bounds().left, edge.left, 1f)
        handle.performTouchInput { swipe(center, center + Offset(edge.width * 1.5f, 0f)) }
        assertTrue(center().x > edge.center.x + 40f)
        val clampedPosition = center() - bounds().topLeft
        val clampedSplit = split()
        click("compare-local-brush")
        awaitTag("brush-compare-handle")
        assertEquals(clampedPosition.x, brushCenter().x - brushBounds().left, 2f)
        assertEquals(clampedSplit, brushSplit(), .001f)
        click("brush-back")
        awaitTag("compare-handle")
        assertEquals(clampedPosition.x, center().x - bounds().left, 2f)
        assertEquals(clampedSplit, split(), .001f)
        click("mock-apply")
        awaitEnabled("editor-done")
    }

    @Test
    fun readableBinaryReferenceEnablesRestoreWithoutAWhiteBackground() {
        val page = seedAlignedRestoration(white = null)
        openEditor(page)
        awaitEnabled("editor-tab-4")
        ui.onNodeWithTag("editor-tab-1").assertIsEnabled()
        ui.onNodeWithTag("editor-tab-2").assertIsEnabled()
        click("editor-tab-4")
        awaitEnabled("brush-tool-restore")
        ui.onNodeWithTag("brush-tool-erase").assertIsNotEnabled()
        ui.onNodeWithText(context.getString(R.string.brush_missing_white)).assertExists()
    }

    @Test
    fun recordedWhiteBackgroundEnablesEraseWithoutABinaryReference() {
        val page = seedAlignedRestoration(hasReference = false)
        openEditor(page)
        awaitEnabled("editor-tab-4")
        ui.onNodeWithTag("editor-tab-1").assertIsEnabled()
        ui.onNodeWithTag("editor-tab-2").assertIsEnabled()
        click("editor-tab-4")
        awaitEnabled("brush-tool-erase")
        ui.onNodeWithTag("brush-tool-restore").assertIsNotEnabled()
        ui.onNodeWithText(context.getString(R.string.brush_missing_reference)).assertExists()
    }

    @Test
    fun ordinaryBrushReturnsToTheSameZoomedPage() {
        val pageId = seedAlignedRestoration()
        openEditor(pageId)
        ui.onNodeWithTag("editor-canvas").performTouchInput { doubleClick() }
        awaitTag("editor-native-1536x896")
        fun awaitNativeDraw() = ui.waitUntil(20_000) {
            val read = ui.onNodeWithTag("workspace-visual-canvas").fetchSemanticsNode().config[WorkspaceVisualBoundsKey]
            ui.runOnIdle { read().detail == 1536 }
        }
        awaitNativeDraw()
        val editor = editorViewModel()
        val release = pausePreview(editor, EditorPreviewStage.BRUSH_HIGH) { click("editor-tab-4") }
        awaitTag("brush-canvas")
        awaitNativeDraw()
        release()
        ui.onNodeWithTag("brush-slide-toggle").assertIsOff()
        assertBrushBlocked()
        click("brush-back")
        awaitEnabled("editor-tab-4")
        awaitTag("editor-native-1536x896")
    }

    @Test
    fun unconfirmedBrushRetainsHistoryOnRotationAndDropsItWithAFreshEditor() {
        val pageId = seedAlignedRestoration()
        val starting = runBlocking { data().documents.renderSnapshot(pageId) }
        openEditor(pageId)
        click("editor-tab-4")
        click("brush-tool-erase")
        val canvas = ui.onNodeWithTag("brush-canvas")
        canvas.performTouchInput { click(center) }
        awaitEnabled("brush-undo")

        ui.activityRule.scenario.recreate()
        awaitEnabled("brush-undo")
        click("brush-undo")
        awaitEnabled("brush-redo")
        click("brush-redo")
        awaitBrushReady()

        ui.activityRule.scenario.recreateWithoutRetainedViewModels()
        awaitEnabled("editor-tab-4")
        canvas.assertDoesNotExist()
        click("editor-tab-4")
        awaitTag("brush-canvas")
        ui.onNodeWithTag("brush-undo").assertIsNotEnabled()
        assertBrushBlocked()
        click("brush-back")
        click("editor-done")
        awaitEnabled("page-$pageId")
        val ending = runBlocking { data().documents.renderSnapshot(pageId) }
        assertEquals(starting.revision.id, ending.revision.id)
        assertEquals(starting.mask?.id, ending.mask?.id)
    }

    private fun editorViewModel(): EditorViewModel {
        lateinit var editor: EditorViewModel
        ui.activityRule.scenario.onActivity { editor = ViewModelProvider(it)["page-editor", EditorViewModel::class.java] }
        return editor
    }

    private fun pausePreview(editor: EditorViewModel, stage: EditorPreviewStage, action: () -> Unit): () -> Unit {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        editor.beforePreview = { current ->
            if (current == stage) {
                entered.complete(Unit)
                release.await()
            }
        }
        action()
        ui.waitUntil(30_000) { entered.isCompleted }
        return { editor.beforePreview = {}; release.complete(Unit) }
    }

    private fun assertBrushBlocked() {
        val vm = editorViewModel()
        ui.runOnIdle { assertFalse(vm.brushPresentation?.let(vm::canApplyBrush) == true) }
    }

    private fun awaitBrushReady() {
        val vm = editorViewModel()
        ui.waitUntil(20_000) { vm.brushPresentation?.let(vm::canApplyBrush) == true }
    }

    @Test
    fun brushModesDrawOneRegisteredImageAtIntermediateFrames() {
        importSyntheticModel()
        val page = seedAlignedRestoration(markers = true)
        openEditor(page)
        val editor = editorViewModel()
        val canvas = ui.onNodeWithTag("workspace-visual-canvas")
        fun frame(): WorkspaceVisualBounds {
            val read = canvas.fetchSemanticsNode().config[WorkspaceVisualBoundsKey]
            return ui.runOnIdle { read() }
        }
        fun advanceTo(mode: WorkspaceVisualMode, progress: Float): WorkspaceVisualBounds {
            repeat(45) {
                val state = frame()
                if (state.mode == mode && state.image != null && state.progress >= progress) return state
                ui.mainClock.advanceTimeByFrame()
            }
            error("Expected $mode at $progress, got ${frame()}")
        }
        fun assertMarker(state: WorkspaceVisualBounds) {
            assertEquals("One L1 paint in $state", 1, state.layers)
            val pixels = canvas.captureToImage().toPixelMap()
            val image = checkNotNull(state.image).translate(-checkNotNull(state.viewport).topLeft)
            // A displaced or translucent second page leaves purple pixels outside the marker.
            val x = (image.left + image.width * .32f).roundToInt().coerceIn(0, pixels.width - 1)
            fun magenta(y: Int): Boolean {
                val pixel = pixels[x, y]
                return pixel.red > .60f && pixel.blue > .60f && pixel.green < .52f
            }
            val first = (image.top + image.height * .22f).roundToInt().coerceAtLeast(0)
            val last = (image.top + image.height * .54f).roundToInt().coerceAtMost(pixels.height - 1)
            val hits = (first..last).filter(::magenta)
            assertTrue("Missing marker in $state", hits.isNotEmpty())
            assertEquals("Split or duplicated marker in $state", hits.last() - hits.first() + 1, hits.size)
            assertEquals(image.top + image.height * .352f, hits.first().toFloat(), 2.5f)
            assertEquals(image.top + image.height * .376f, hits.last().toFloat(), 2.5f)
            val ink = pixels[x, hits[hits.size / 2]]
            assertTrue("Marker became translucent in $state", ink.red > .90f && ink.blue > .90f && ink.green < .12f)
            assertEquals(1536f / 896f, image.width / image.height, .005f)
        }
        fun sampleMotion(mode: WorkspaceVisualMode, name: String, layoutBottom: Float, atMiddle: () -> Unit = {}) {
            var previous = -1f
            listOf(0f, .22f, .49f, .73f, 1f).forEachIndexed { index, expected ->
                val state = advanceTo(mode, expected)
                assertTrue(state.progress > previous)
                if (index in 1..3) assertTrue("Missing intermediate frame at $expected", state.progress < 1f)
                previous = state.progress
                assertEquals(layoutBottom, checkNotNull(state.viewport).bottom + state.bottomHeight, 2f)
                assertMarker(state)
                screenshot("$name-$index", captureComposeFrame = true)
                if (index == 2) atMiddle()
            }
        }
        fun toolTop(tag: String) = ui.onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot().top.value
        fun transition(entry: String, returnMode: WorkspaceVisualMode, label: String, releaseDuring: Boolean) {
            val initial = frame()
            val travel = if (returnMode == WorkspaceVisualMode.EDITOR) 8f else 0f
            val entryTop = toolTop(entry)
            assertMarker(initial)
            val bottom = checkNotNull(initial.viewport).bottom + initial.bottomHeight
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            editor.beforePreview = { stage ->
                if (stage == EditorPreviewStage.BRUSH_LOW) {
                    entered.complete(Unit)
                    release.await()
                }
            }
            ui.mainClock.autoAdvance = false
            ui.onNodeWithTag(entry).assertIsEnabled().performClick()
            advanceTo(WorkspaceVisualMode.BRUSH, 0f)
            ui.waitUntil(20_000) { entered.isCompleted }
            sampleMotion(WorkspaceVisualMode.BRUSH, "$label-entry", bottom) {
                assertEquals(entryTop + travel * frame().progress, toolTop(entry), 1f)
                if (releaseDuring) release.complete(Unit)
            }
            if (!releaseDuring) {
                ui.onNodeWithTag("brush-tool-erase").assertIsNotEnabled()
                assertBrushBlocked()
                release.complete(Unit)
            }
            ui.mainClock.autoAdvance = true
            awaitEnabled("brush-tool-erase")
            assertMarker(frame())
            screenshot("$label-ready", captureComposeFrame = true)
            ui.mainClock.autoAdvance = false
            val brushTop = toolTop("brush-tool-erase")
            ui.onNodeWithTag("brush-back").performClick()
            sampleMotion(returnMode, "$label-return", bottom) {
                val progress = frame().progress
                assertEquals(brushTop + travel * progress, toolTop("brush-tool-erase"), 1f)
                assertEquals(entryTop + travel * (1f - progress), toolTop(entry), 1f)
            }
            editor.beforePreview = {}
            ui.mainClock.autoAdvance = true
            ui.waitUntil(5_000) {
                val settled = frame()
                !settled.hasOutgoingChrome && !settled.hasOutgoingFrame
            }
        }

        val systemMotion = motion.scaleFactor
        try {
            ui.runOnIdle { motion.scaleFactor = 1f }
            transition("editor-tab-4", WorkspaceVisualMode.EDITOR, "w8-editor-brush", releaseDuring = false)
            // Reversal during the load starts from the visible image, even while tools are disabled.
            val canceled = CompletableDeferred<Unit>()
            editor.beforePreview = { stage -> if (stage == EditorPreviewStage.BRUSH_LOW) canceled.await() }
            ui.mainClock.autoAdvance = false
            ui.onNodeWithTag("editor-tab-4").performClick()
            val interrupted = advanceTo(WorkspaceVisualMode.BRUSH, .49f)
            val interruptedBrush = toolTop("brush-tool-erase")
            val interruptedEditor = toolTop("editor-tab-4")
            assertMarker(interrupted)
            inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            val reversed = advanceTo(WorkspaceVisualMode.EDITOR, 0f)
            assertEquals(0f, reversed.progress, .001f)
            assertEquals(interrupted.image, reversed.image)
            assertEquals(interruptedBrush, toolTop("brush-tool-erase"), .5f)
            assertEquals(interruptedEditor, toolTop("editor-tab-4"), .5f)
            assertMarker(reversed)
            canceled.complete(Unit)
            assertMarker(advanceTo(WorkspaceVisualMode.EDITOR, 1f))
            editor.beforePreview = {}
            ui.mainClock.autoAdvance = true

            click("editor-tab-3")
            click("ai-run")
            awaitEnabled("compare-local-brush", timeoutMs = 45_000)
            click("compare-slide-toggle")
            ui.onNodeWithTag("compare-slide-toggle").assertIsOn()
            transition("compare-local-brush", WorkspaceVisualMode.COMPARE, "w8-compare-brush", releaseDuring = true)
            ui.onNodeWithTag("compare-slide-toggle").assertIsOn()
        } finally {
            editor.beforePreview = {}
            ui.mainClock.autoAdvance = true
            ui.runOnIdle { motion.scaleFactor = systemMotion }
        }
    }

    @Test
    fun bothBrushEntriesHoldTheirVisibleImageThroughLoadFailureRetryAndReturn() {
        importSyntheticModel()
        val page = seedAlignedRestoration()
        openEditor(page)
        val editor = editorViewModel()
        fun frameColor(): androidx.compose.ui.graphics.Color {
            val node = ui.onNodeWithTag("workspace-visual-canvas")
            val semantics = node.fetchSemanticsNode()
            val reader = semantics.config[WorkspaceVisualBoundsKey]
            val frame = ui.runOnIdle { reader() }
            val image = checkNotNull(frame.image).intersect(checkNotNull(frame.viewport))
            assertTrue(image.width > 0 && image.height > 0)
            val field = node.captureToImage().toPixelMap()
            val x = (image.left + image.width * .72f - frame.viewport.left).toInt().coerceIn(0, field.width - 1)
            val y = (image.top + image.height * .52f - frame.viewport.top).toInt().coerceIn(0, field.height - 1)
            return field[x, y]
        }
        fun assertMatches(color: androidx.compose.ui.graphics.Color) {
            val rendered = frameColor()
            assertEquals(color.red, rendered.red, .09f)
            assertEquals(color.green, rendered.green, .09f)
            assertEquals(color.blue, rendered.blue, .09f)
        }
        fun keepSource(entry: String, capture: String) {
            val original = frameColor()
            val release = pausePreview(editor, EditorPreviewStage.BRUSH_LOW) { click(entry) }
            awaitEnabled("brush-back")
            ui.onNodeWithTag("brush-visual-hold").assertIsDisplayed()
            ui.onNodeWithTag("brush-tool-erase").assertIsNotEnabled()
            assertBrushBlocked()
            assertMatches(original)
            screenshot(capture, captureComposeFrame = true)
            release()
            awaitEnabled("brush-tool-erase")
            assertMatches(original)
            screenshot("$capture-ready", captureComposeFrame = true)
            click("brush-back")
            awaitEnabled(entry)
            assertMatches(original)
        }
        keepSource("editor-tab-4", "w7-brush-waiting-from-editor")

        val original = frameColor()
        editor.beforePreview = { stage ->
            if (stage == EditorPreviewStage.BRUSH_LOW) error("Injected initial preview failure")
        }
        click("editor-tab-4")
        awaitEnabled("brush-preview-retry")
        assertBrushBlocked()
        assertMatches(original)
        editor.beforePreview = {}
        click("brush-preview-retry")
        awaitEnabled("brush-tool-erase")
        click("brush-back")

        if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") == "true") {
            val nanos = mutableListOf<Long>()
            val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
                val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
                if (duration > 0) nanos += duration
            }
            val directory = File(context.cacheDir, "comparison-screenshots").apply { mkdirs() }
            val samples = mutableListOf("cycle,in_ms,out_ms,entry_pss_kib,return_pss_kib")
            fun pss() = Debug.MemoryInfo().also(Debug::getMemoryInfo).totalPss
            ui.runOnIdle { ui.activity.window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper())) }
            try {
                repeat(6) { index ->
                    val start = SystemClock.elapsedRealtime()
                    click("editor-tab-4")
                    awaitEnabled("brush-tool-erase")
                    val elapsedIn = SystemClock.elapsedRealtime() - start
                    val inside = pss()
                    val leaving = SystemClock.elapsedRealtime()
                    click("brush-back")
                    awaitEnabled("editor-tab-4")
                    samples += "${index + 1},$elapsedIn,${SystemClock.elapsedRealtime() - leaving},$inside,${pss()}"
                }
            } finally {
                val durations = ui.runOnIdle {
                    ui.activity.window.removeOnFrameMetricsAvailableListener(listener)
                    nanos.toList()
                }
                File(directory, "w7-brush-roundtrips.csv").writeText(samples.joinToString("\n", postfix = "\n"))
                File(directory, "w7-brush-frame-nanos.txt").writeText(durations.joinToString("\n", postfix = "\n"))
            }
        }

        click("editor-tab-3")
        click("ai-run")
        awaitEnabled("compare-local-brush", timeoutMs = 45_000)
        keepSource("compare-local-brush", "w7-brush-waiting-from-compare")
    }

    @Test
    fun editorPreviewRoundTrips() {
        if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") != "true") return
        importSyntheticModel()
        val page = seedAlignedRestoration()
        val renderer = data().renderer
        val layers = java.util.concurrent.atomic.AtomicInteger()
        val hd = java.util.concurrent.atomic.AtomicInteger()
        val samples = mutableListOf("step,elapsed_ms,pss_kib,layer_renders,native_renders")
        val nanos = mutableListOf<Long>()
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            if (duration > 0) nanos += duration
        }
        fun measure(step: String, action: () -> Unit) {
            val start = SystemClock.elapsedRealtime()
            action()
            val elapsed = SystemClock.elapsedRealtime() - start
            val pss = Debug.MemoryInfo().also(Debug::getMemoryInfo).totalPss
            samples += "$step,$elapsed,$pss,${layers.getAndSet(0)},${hd.getAndSet(0)}"
        }
        fun visit(label: String, entry: String, ready: String, back: String) {
            repeat(3) { cycle ->
                measure("$label-in-$cycle") { click(entry); awaitEnabled(ready) }
                measure("$label-out-$cycle") { click(back); awaitEnabled(entry) }
            }
        }
        click("document-" + checkNotNull(documentId))
        ui.runOnIdle { ui.activity.window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper())) }
        renderer.onLayerRender = { spec ->
            layers.incrementAndGet()
            if (spec.maxEdge == null) hd.incrementAndGet()
        }
        try {
            measure("open") { click("page-$page"); awaitEnabled("editor-done") }
            visit("crop", "editor-tab-0", "geometry-back", "geometry-back")
            visit("draft", "editor-tab-4", "brush-tool-erase", "brush-back")
            repeat(2) { cycle ->
                measure("zoom-$cycle") {
                    ui.onNodeWithTag("editor-canvas").performTouchInput { doubleClick() }
                    awaitTag("editor-native-1536x896")
                }
                measure("fit-$cycle") {
                    ui.onNodeWithTag("editor-canvas").performTouchInput { doubleClick() }
                    ui.waitUntil { ui.onAllNodesWithTag("editor-native-1536x896").fetchSemanticsNodes().isEmpty() }
                }
            }
            measure("process") {
                click("editor-tab-3")
                click("ai-run")
                awaitEnabled("compare-local-brush", timeoutMs = 45_000)
            }
            visit("candidate", "compare-local-brush", "brush-tool-erase", "brush-back")
        } finally {
            renderer.onLayerRender = null
            val durations = ui.runOnIdle {
                ui.activity.window.removeOnFrameMetricsAvailableListener(listener)
                nanos.toList()
            }
            val directory = File(context.cacheDir, "comparison-screenshots").apply { mkdirs() }
            File(directory, "editor-reuse.csv").writeText(samples.joinToString("\n", postfix = "\n"))
            File(directory, "editor-reuse-nanos.txt").writeText(durations.joinToString("\n", postfix = "\n"))
        }
    }

    @Test
    fun repeatedBackDuringLastPatchWaitsAndCommitsExactlyOnce() {
        val page = seedAlignedRestoration()
        openEditor(page)
        val vm = editorViewModel()
        val entry = checkNotNull(vm.state.value.draft)
        click("editor-tab-4")
        awaitEnabled("brush-tool-erase")
        val release = pausePreview(vm, EditorPreviewStage.BRUSH_PATCH) {
            ui.onNodeWithTag("brush-canvas").performTouchInput { click(center) }
        }
        try {
            click("brush-back")
            systemBack()
            assertTrue(vm.state.value.brushExitPending)
            assertEquals(entry, runBlocking { data().documents.beginDraft(page) })
        } finally { release() }
        awaitEnabled("editor-undo")
        assertEquals(entry.generation + 1, vm.state.value.draft?.generation)
        assertEquals(1, BrushStrokes.parse(vm.state.value.snapshot?.mask?.strokesJson).size)
        click("editor-undo")
        awaitEnabled("editor-redo")
        assertEquals(entry.workingRevisionId, vm.state.value.draft?.workingRevisionId)
    }

    @Test
    fun draftBrushWaitsForTheVisibleStrokesAcrossRotationAndAllowsApplyDuringHdLoad() {
        val page = seedAlignedRestoration()
        openEditor(page)
        val editor = editorViewModel()
        val starting = checkNotNull(editor.state.value.draft)
        click("editor-tab-4")
        click("brush-tool-erase")
        val canvas = ui.onNodeWithTag("brush-canvas")
        canvas.performTouchInput { click(center) }
        awaitBrushReady()
        val previousScreen = checkNotNull(editor.brushPresentation)

        val releaseLow = pausePreview(editor, EditorPreviewStage.BRUSH_LOW) { ui.activityRule.scenario.recreate() }
        assertEquals(1, editor.state.value.brushSession?.added?.size)
        assertBrushBlocked()
        ui.runOnIdle { assertFalse(editor.applyBrush(previousScreen)) }
        assertEquals(starting, editor.state.value.draft)
        click("brush-back")
        assertTrue(editor.state.value.brushExitPending)
        ui.runOnIdle { editor.continueEditing() }
        releaseLow()
        awaitBrushReady()

        click("brush-tool-erase")
        val currentScreen = checkNotNull(editor.brushPresentation)
        val releaseStroke = pausePreview(editor, EditorPreviewStage.BRUSH_PATCH) {
            canvas.performTouchInput { click(percentOffset(.53f, .5f)) }
        }
        assertEquals(2, editor.state.value.brushSession?.added?.size)
        assertBrushBlocked()
        ui.runOnIdle { assertFalse(editor.applyBrush(currentScreen)) }
        assertEquals(starting, editor.state.value.draft)
        releaseStroke()
        awaitBrushReady()

        for (action in listOf("brush-undo", "brush-redo")) {
            val releaseHistory = pausePreview(editor, EditorPreviewStage.BRUSH_PATCH) { click(action) }
            assertBrushBlocked()
            releaseHistory()
            awaitBrushReady()
        }

        // Double tap in the canvas margin to zoom without adding another stroke.
        val releaseHd = pausePreview(editor, EditorPreviewStage.BRUSH_HIGH) {
            canvas.performTouchInput { doubleClick(percentOffset(.5f, .02f)) }
        }
        ui.onNodeWithTag("brush-hd-pending").assertIsDisplayed()
        awaitBrushReady()
        click("brush-back")
        ui.runOnIdle { assertFalse(editor.applyBrush(currentScreen)) }
        awaitEnabled("editor-undo")
        releaseHd()

        val edited = checkNotNull(editor.state.value.draft)
        assertEquals(starting.generation + 1, edited.generation)
        assertEquals(2, BrushStrokes.parse(editor.state.value.snapshot?.mask?.strokesJson).size)
        click("editor-undo")
        awaitEnabled("editor-redo")
        assertEquals(starting.workingRevisionId, editor.state.value.draft?.workingRevisionId)
    }

    @Test
    fun candidateOomPreservesLeasesAndHistoryAcrossRetryUndoAndRedo() {
        importSyntheticModel()
        val page = seedPage()
        openEditor(page)
        val vm = editorViewModel()
        val entry = vm.state.value
        var inferences = 0
        vm.beforeRestoration = { inferences++ }
        click("editor-tab-3")
        click("ai-run")
        awaitEnabled("compare-local-brush", timeoutMs = 45_000)
        val original = checkNotNull(vm.state.value.candidate)
        click("compare-local-brush")
        click("brush-tool-erase")
        ui.onNodeWithTag("brush-canvas").performTouchInput { click(center) }
        fun injectOom() {
            vm.beforePreview = { if (it == EditorPreviewStage.CANDIDATE) throw OutOfMemoryError("Injected") }
        }
        fun failed(strokes: Int) {
            awaitEnabled("compare-preview-retry")
            ui.onNodeWithTag("mock-apply").assertIsNotEnabled()
            ui.runOnIdle { vm.applyCandidate() }
            assertTrue(vm.state.value.candidatePreviewFailed)
            val current = checkNotNull(vm.state.value.candidateSession)
            assertEquals(strokes, current.strokes.size)
            assertEquals(strokes, current.history.past.size)
            assertEquals(1 - strokes, current.history.future.size)
            assertFalse(current.result.after.isRecycled)
            assertEquals(original.row.id, current.id)
            assertEquals(entry.draft, vm.state.value.draft)
            assertEquals(entry.canUndo, vm.state.value.canUndo)
            assertEquals(entry.canRedo, vm.state.value.canRedo)
        }
        injectOom()
        click("brush-back")
        failed(1)
        val first = checkNotNull(vm.state.value.candidateSession)
        assertSame(original, first.result)
        vm.beforePreview = {}
        click("compare-preview-retry")
        awaitEnabled("mock-apply")
        val ready = checkNotNull(vm.state.value.candidateSession)
        assertEquals(first.history, ready.history)
        assertEquals(first.revision, ready.revision)
        assertEquals(first.request + 1, ready.request)
        injectOom()
        click("compare-undo")
        failed(0)
        click("compare-redo")
        failed(1)
        assertSame(ready.result, vm.state.value.candidate)
        vm.beforePreview = {}
        click("compare-undo")
        awaitEnabled("mock-apply")
        assertTrue(checkNotNull(vm.state.value.candidateSession).strokes.isEmpty())

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        vm.beforePreview = {
            if (it == EditorPreviewStage.CANDIDATE) {
                entered.complete(Unit)
                withContext(NonCancellable) {
                    release.await()
                    returned.complete(Unit)
                    throw OutOfMemoryError("Obsolete candidate")
                }
            }
        }
        try {
            click("compare-redo")
            ui.waitUntil(20_000) { entered.isCompleted }
            vm.beforePreview = {}
            click("compare-undo")
            awaitEnabled("mock-apply")
            val latest = checkNotNull(vm.state.value.candidateSession)
            release.complete(Unit)
            ui.waitUntil(20_000) { returned.isCompleted }
            ui.waitForIdle()
            assertSame(latest, vm.state.value.candidateSession)
            assertFalse(vm.state.value.candidatePreviewFailed)
            click("compare-redo")
            awaitEnabled("mock-apply")
            assertEquals(first.history, vm.state.value.candidateSession?.history)
            assertEquals(1, inferences)
            assertEquals(entry.draft, runBlocking { data().documents.beginDraft(page) })
        } finally {
            release.complete(Unit)
            vm.beforePreview = {}
            vm.beforeRestoration = {}
        }
    }

    @Test
    fun candidateBrushExitUsesTheSameGateAfterAPreviewErrorAndOnlyEditsTheCandidate() {
        importSyntheticModel()
        val page = seedPage()
        openEditor(page)
        click("editor-tab-3")
        click("ai-run")
        awaitEnabled("compare-local-brush", timeoutMs = 45_000)
        val editor = editorViewModel()
        val starting = checkNotNull(editor.state.value.draft)
        val candidateId = checkNotNull(editor.state.value.candidate).row.id
        click("compare-local-brush")
        awaitEnabled("brush-tool-erase")
        ui.onNodeWithTag("brush-slide-toggle").assertIsOff()
        ui.onNodeWithTag("brush-tool-erase").assertIsSelected()
        val canvas = ui.onNodeWithTag("brush-canvas")
        canvas.performTouchInput { click(center) }
        awaitBrushReady()
        val currentScreen = checkNotNull(editor.brushPresentation)

        editor.beforePreview = { stage ->
            if (stage == EditorPreviewStage.BRUSH_PATCH && editor.state.value.brushSession?.added?.size == 2) {
                error("Injected completed brush frame failure")
            }
        }
        canvas.performTouchInput { click(percentOffset(.53f, .5f)) }
        awaitEnabled("brush-preview-retry")
        assertBrushBlocked()
        click("brush-back")
        awaitEnabled("tool-retry")
        assertBrushBlocked()
        ui.runOnIdle { assertFalse(editor.applyBrush(currentScreen)) }
        assertEquals(2, editor.state.value.brushSession?.added?.size)
        assertEquals(starting, editor.state.value.draft)
        click("tool-continue")
        editor.beforePreview = {}
        click("brush-preview-retry")
        awaitBrushReady()

        click("brush-back")
        ui.runOnIdle { assertFalse(editor.applyBrush(currentScreen)) }
        awaitEnabled("mock-apply")
        assertEquals(candidateId, editor.state.value.candidate?.row?.id)
        val edited = checkNotNull(editor.state.value.candidateSession)
        assertEquals(2, edited.strokes.size)
        assertEquals(1L, edited.revision)
        assertFalse(editor.state.value.canUndo)
        assertEquals(starting, runBlocking { data().documents.beginDraft(page) })
        click("mock-apply")
        awaitEnabled("editor-undo")
        assertEquals(starting.baseGeneration + 1, editor.state.value.draft?.baseGeneration)
        assertFalse(editor.state.value.dirty)
        assertEquals(candidateId, runBlocking { data().documents.renderSnapshot(page).restoration?.id })
        assertEquals(2, BrushStrokes.parse(editor.state.value.snapshot?.mask?.strokesJson).size)
    }

    @Test
    fun brushHandleOwnsTouchAndStaysReachableAfterPanAndHdSwitch() {
        val pageId = seedAlignedRestoration()
        openEditor(pageId)
        click("editor-tab-4")
        click("brush-slide-toggle")
        awaitTag("brush-canvas")
        val canvas = ui.onNodeWithTag("brush-canvas")
        val handle = ui.onNodeWithTag("brush-compare-handle")
        fun split() = handle.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        fun dragTo(fraction: Float, vertical: Float = 0f) {
            val bounds = canvas.fetchSemanticsNode().boundsInRoot
            val from = handle.fetchSemanticsNode().boundsInRoot.center
            handle.performTouchInput {
                swipe(center, center + Offset(bounds.left + bounds.width * fraction - from.x, vertical))
            }
        }
        fun assertNoStroke() {
            ui.onNodeWithTag("brush-undo").assertIsNotEnabled()
            assertBrushBlocked()
            ui.onNodeWithTag("brush-magnifier").assertDoesNotExist()
        }

        val canvasBounds = canvas.fetchSemanticsNode().boundsInRoot
        val padding = 16f * context.resources.displayMetrics.density
        val expectedImageHeight = minOf(canvasBounds.height - padding, (canvasBounds.width - padding) * 896 / 1536)
        val initial = handle.fetchSemanticsNode().boundsInRoot.center
        assertEquals(.5f, split(), .001f)
        assertEquals(canvasBounds.center.x, initial.x, 1f)
        assertEquals(canvasBounds.center.y + expectedImageHeight * .25f, initial.y, 1f)
        dragTo(.7f)
        assertTrue(split() > .6f)
        assertEquals(initial.y, handle.fetchSemanticsNode().boundsInRoot.center.y, 1f)
        assertNoStroke()

        click("brush-tool-restore")
        val rightSplit = split()
        handle.performTouchInput { down(center); moveTo(center - Offset(0f, 50f)) }
        assertNoStroke()
        handle.performTouchInput { up() }
        assertEquals(rightSplit, split(), .001f)
        val above = handle.fetchSemanticsNode().boundsInRoot.center.y
        assertTrue(above < initial.y - 35f)
        dragTo(.2f, vertical = 35f)
        assertTrue(split() < .4f)
        assertTrue(handle.fetchSemanticsNode().boundsInRoot.center.y > above + 25f)
        ui.onNodeWithTag("brush-tool-restore").assertIsSelected()
        assertNoStroke()

        click("brush-tool-erase")
        val size = ui.onNodeWithTag("brush-size")
        size.performSemanticsAction(SemanticsActions.SetProgress) { it(.06f) }
        val selectedSize = size.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        val beforeDiagonal = handle.fetchSemanticsNode().boundsInRoot.center
        val beforeDiagonalSplit = split()
        handle.performTouchInput { down(center); moveTo(center + Offset(49f, -39f)) }
        assertNoStroke()
        handle.performTouchInput { up() }
        assertTrue(split() > beforeDiagonalSplit)
        assertTrue(handle.fetchSemanticsNode().boundsInRoot.center.y < beforeDiagonal.y - 30f)
        dragTo(.01f)
        assertTrue(split() < .06f)
        assertTrue(handle.fetchSemanticsNode().boundsInRoot.left >= canvas.fetchSemanticsNode().boundsInRoot.left)
        dragTo(.99f)
        assertTrue(split() > .9f)
        assertTrue(handle.fetchSemanticsNode().boundsInRoot.right <= canvasBounds.right)
        val beforeBottom = handle.fetchSemanticsNode().boundsInRoot.center
        val toBottom = canvasBounds.bottom - 1f - beforeBottom.y
        val edgeSplit = split()
        handle.performTouchInput { swipe(center, center + Offset(0f, toBottom)) }
        val atBottom = handle.fetchSemanticsNode().boundsInRoot
        assertTrue(atBottom.bottom <= canvasBounds.center.y + expectedImageHeight / 2 + 1f)
        assertEquals(edgeSplit, split(), .001f)
        handle.performTouchInput { swipe(center, center - Offset(0f, 65f)) }
        val afterEdge = handle.fetchSemanticsNode().boundsInRoot.center
        assertTrue(afterEdge.y < atBottom.center.y - 50f)
        click("brush-slide-toggle")
        click("brush-slide-toggle")
        assertEquals(afterEdge, handle.fetchSemanticsNode().boundsInRoot.center)
        ui.onNodeWithTag("brush-tool-erase").assertIsSelected()
        assertEquals(selectedSize, size.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current)
        assertNoStroke()

        val editor = editorViewModel()
        val overview = checkNotNull(editor.brushPresentation?.displayed?.images)
        assertNotNull(overview.inputBitmap)
        assertNull(overview.binaryLens)
        // Pinch away from the handle and pan the zoomed image toward the right.
        canvas.performTouchInput {
            pinch(percentOffset(.34f, .5f), percentOffset(.12f, .5f),
                percentOffset(.60f, .5f), percentOffset(.94f, .5f))
        }
        ui.waitUntil(30_000) { ui.onAllNodesWithTag("brush-hd-pending").fetchSemanticsNodes().isEmpty() }
        ui.waitUntil(30_000) { editor.brushPresentation?.displayed?.images?.binaryLens != null }
        assertNull(editor.brushPresentation?.displayed?.images?.inputBitmap)
        val zoomedBounds = canvas.fetchSemanticsNode().boundsInRoot
        assertTrue(handle.fetchSemanticsNode().boundsInRoot.right >= zoomedBounds.right - 2f)
        dragTo(.30f)
        assertTrue(split() < .85f)
        assertNoStroke()
        click("brush-tool-restore")
        canvas.performTouchInput { click(percentOffset(.70f, .5f)) }
        awaitEnabled("brush-undo")
        click("brush-tool-erase")
        canvas.performTouchInput { click(percentOffset(.85f, .5f)) }
        awaitEnabled("brush-undo")
        click("brush-back")
        awaitEnabled("editor-done")
        click("editor-done")
        awaitEnabled("page-$pageId")
        val saved = runBlocking { data().documents.renderSnapshot(pageId) }
        assertEquals(listOf(BrushTool.RESTORE, BrushTool.ERASE),
            BrushStrokes.parse(saved.mask?.strokesJson).map { it.tool })
    }

    @Test
    fun brushOriginalPreviewPreservesToolsAndMagnifierShowsTheActivePatch() {
        val pageId = seedAlignedRestoration()
        openEditor(pageId)
        click("editor-tab-4")
        awaitEnabled("brush-tool-erase")
        ui.onNodeWithTag("brush-tool-erase").assertIsSelected()
        val canvas = ui.onNodeWithTag("brush-canvas")
        val lens = ui.onNodeWithTag("brush-magnifier")
        val inputLens = ui.onNodeWithTag("brush-input-lens")
        val resultLens = ui.onNodeWithTag("brush-result-lens")
        val size = ui.onNodeWithTag("brush-size")
        assertEquals(.05f, size.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current, .0001f)
        size.performSemanticsAction(SemanticsActions.SetProgress) { it(.08f) }
        val previousSize = size.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        val canvasBounds = canvas.fetchSemanticsNode().boundsInRoot
        canvas.performTouchInput { down(percentOffset(.38f, .5f)) }
        val firstLens = lens.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val root = ui.onRoot().fetchSemanticsNode().boundsInRoot
        val safeInsets = ui.runOnUiThread {
            checkNotNull(ViewCompat.getRootWindowInsets(ui.activity.window.decorView))
                .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        }
        assertEquals(root.top + safeInsets.top, firstLens.top, 1f)
        assertEquals((root.left + safeInsets.left + root.right - safeInsets.right) / 2, firstLens.center.x, 1f)
        val density = context.resources.displayMetrics.density
        val left = inputLens.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val right = resultLens.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(left.right < right.left)
        assertEquals(left.size, right.size)
        assertEquals(minOf(160 * density, firstLens.width * 160 / 324), left.width, 1f)
        assertEquals(left.width * .75f, left.height, 1f)
        val input = inputLens.captureToImage().toPixelMap()
        val sample = input[input.width / 2, input.height / 2]
        assertTrue(sample.red < .02f && sample.green < .02f && sample.blue < .02f)
        val title = ui.onNodeWithTag("brush-title").fetchSemanticsNode().boundsInRoot
        assertTrue(firstLens.overlaps(title))
        assertTrue(firstLens.top < canvasBounds.top)
        ui.onNodeWithTag("brush-hold-original").assertIsNotEnabled()
        ui.onNodeWithTag("brush-slide-toggle").assertIsNotEnabled()
        val fittedShortEdge = minOf(canvasBounds.width * 896 / 1536, canvasBounds.height)
        val magnifiedRadius = previousSize * fittedShortEdge * 1.5f / 2
        ui.waitUntil(10_000) {
            val pixels = resultLens.captureToImage().toPixelMap()
            val x = pixels.width / 2
            val y = pixels.height / 2
            val inside = pixels[x + (magnifiedRadius * .8f).toInt(), y]
            val outside = pixels[x + (magnifiedRadius * 1.2f).toInt(), y]
            inside.red in .93f..0.96f && inside.green in .93f..0.96f && inside.blue in .93f..0.96f &&
                outside.green > .98f && outside.red < .02f && outside.blue < .02f
        }
        canvas.performTouchInput { moveTo(Offset(center.x, center.y - fittedShortEdge * .4f)) }
        assertEquals(root.bottom - safeInsets.bottom, lens.fetchSemanticsNode().boundsInRoot.bottom, 1f)
        canvas.performTouchInput { moveTo(percentOffset(.70f, .5f)) }
        assertEquals(firstLens, lens.fetchSemanticsNode().boundsInRoot)
        canvas.performTouchInput { cancel() }
        lens.assertDoesNotExist()
        canvas.performTouchInput { down(percentOffset(.65f, .5f)) }
        assertEquals(firstLens, lens.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        canvas.performTouchInput { cancel() }
        lens.assertDoesNotExist()
        assertBrushBlocked()

        canvas.performTouchInput { click(center); click(percentOffset(.6f, .5f)) }
        click("brush-undo")
        ui.onNodeWithTag("brush-undo").assertIsEnabled()
        ui.onNodeWithTag("brush-redo").assertIsEnabled()
        val original = ui.onNodeWithTag("brush-hold-original")
        val showingOriginal = originalPreviewState(R.string.compare_original_preview_on)
        val previewOff = originalPreviewState(R.string.compare_original_preview_off)
        fun sampleResultSide(): androidx.compose.ui.graphics.Color {
            val pixels = canvas.captureToImage().toPixelMap()
            return pixels[pixels.width * 3 / 5, pixels.height / 2]
        }
        val resultPixel = sampleResultSide()
        fun assertReadOnly() {
            ui.onNodeWithTag("brush-slide-toggle").assertIsNotEnabled()
            for (tag in listOf("brush-tool-restore", "brush-tool-erase", "brush-size", "brush-undo", "brush-redo")) {
                ui.onNodeWithTag(tag).assertIsNotEnabled()
            }
            ui.onNodeWithTag("brush-back").assertIsEnabled()
            awaitBrushReady()
            lens.assertDoesNotExist()
        }
        original.performTouchInput { down(center) }
        original.assert(showingOriginal)
        val originalPixel = sampleResultSide()
        assertTrue(originalPixel != resultPixel)
        assertReadOnly()
        canvas.performTouchInput { down(1, center); up(1) }
        original.performTouchInput { up() }
        original.assert(previewOff)
        ui.onNodeWithTag("brush-redo").assertIsEnabled()
        original.performTouchInput { down(center); cancel() }
        original.assert(previewOff)
        ui.onNodeWithTag("brush-redo").assertIsEnabled()
        val inactivePixels = original.captureToImage().toPixelMap()
        original.performSemanticsAction(SemanticsActions.OnClick)
        original.assert(showingOriginal)
        assertReadOnly()
        val activePixels = original.captureToImage().toPixelMap()
        assertTrue(inactivePixels[inactivePixels.width / 3, inactivePixels.height / 2] !=
            activePixels[activePixels.width / 3, activePixels.height / 2])
        original.performSemanticsAction(SemanticsActions.OnClick)
        original.assert(previewOff)
        click("brush-slide-toggle")
        val handle = ui.onNodeWithTag("brush-compare-handle").assertExists()
        original.assertIsEnabled().performTouchInput { down(center) }
        original.assert(showingOriginal)
        handle.assertDoesNotExist()
        assertEquals(originalPixel, sampleResultSide())
        assertReadOnly()
        canvas.performTouchInput { down(1, center); up(1) }
        original.performTouchInput { up() }
        original.assert(previewOff)
        ui.onNodeWithTag("brush-slide-toggle").assertIsOn().assertIsEnabled()
        handle.assertExists()
        assertEquals(canvasBounds, canvas.fetchSemanticsNode().boundsInRoot)
        click("brush-slide-toggle")
        handle.assertDoesNotExist()
        assertEquals(canvasBounds, canvas.fetchSemanticsNode().boundsInRoot)
        original.assertIsEnabled()
        ui.onNodeWithTag("brush-tool-erase").assertIsSelected()
        assertEquals(previousSize, size.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current)
        ui.onNodeWithTag("brush-undo").assertIsEnabled()
        ui.onNodeWithTag("brush-redo").assertIsEnabled()
        click("brush-back")
        awaitEnabled("editor-done")
        click("editor-done")
        awaitEnabled("page-$pageId")
        val saved = runBlocking { data().documents.renderSnapshot(pageId) }
        assertEquals(listOf(BrushTool.ERASE), BrushStrokes.parse(saved.mask?.strokesJson).map { it.tool })
    }

    @Test
    fun legacyMaskSurvivesFilterDraftBrushUndoRedoAndReopen() {
        val regions = "[[0.25000001, 0.25, 0.75, 0.75]]"
        val pageId = seedAlignedRestoration(legacyRegions = regions)
        openEditor(pageId)
        val editor = editorViewModel()
        val original = checkNotNull(editor.state.value.snapshot)
        click("editor-tab-2")
        click("filter-BLACK_WHITE")
        ui.waitUntil(20_000) {
            ui.onAllNodes(hasTestTag("filter-BLACK_WHITE") and isSelected() and isEnabled())
                .fetchSemanticsNodes().isNotEmpty()
        }
        // Close filter panel back to MAIN via back.
        click("editor-back")
        awaitEnabled("editor-tab-3")

        assertEquals(regions, editor.state.value.snapshot?.mask?.regionsJson)
        click("editor-tab-4")
        click("brush-tool-erase")
        ui.onNodeWithTag("brush-canvas").performTouchInput { click(center) }
        awaitBrushReady()
        ui.onNodeWithText(context.getString(R.string.brush_overlap)).assertExists()
        click("brush-back")
        awaitEnabled("editor-undo")
        val edited = checkNotNull(editor.state.value.snapshot)
        assertEquals(regions, edited.mask?.regionsJson)
        assertEquals(BrushTool.ERASE, BrushStrokes.parse(edited.mask?.strokesJson).single().tool)

        // Undo and Redo the mask edit, then commit.
        click("editor-undo")
        awaitEnabled("editor-redo")
        assertEquals(original.mask, editor.state.value.snapshot?.mask)
        click("editor-redo")
        awaitEnabled("editor-done")
        assertEquals(edited.mask, editor.state.value.snapshot?.mask)
        click("editor-done")
        awaitEnabled("page-$pageId")

        val committed = runBlocking { data().documents.renderSnapshot(pageId) }
        assertNotNull(committed.restoration)
        assertEquals("CPU", committed.restoration!!.actualBackend)
        assertEquals(edited.adjustment, committed.adjustment)
        assertEquals(edited.mask, committed.mask)
        val rendered = runBlocking { data().renderer.render(committed, RenderSpec()) }
        try {
            assertEquals(Color.BLACK, rendered.getPixel(600, 448)) // L1 blue under B&W
            assertEquals(Color.WHITE, rendered.getPixel(768, 448)) // overlapping erase
            assertEquals(Color.WHITE, rendered.getPixel(200, 448)) // green AI background
        } finally { rendered.recycle() }
        click("page-$pageId")
        click("editor-tab-4")
        awaitEnabled("brush-tool-erase")
        assertEquals(committed.mask, editorViewModel().state.value.brushSession?.snapshot?.mask)
        ui.onNodeWithTag("brush-undo").assertIsNotEnabled()
    }
}
