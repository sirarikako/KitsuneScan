package com.kitsunescan.feature

import androidx.activity.BackEventCompat
import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.KitsuneScanApplication
import com.kitsunescan.MainActivity
import com.kitsunescan.R
import com.kitsunescan.feature.editor.AdjustmentField
import com.kitsunescan.feature.editor.EditorPanel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import com.kitsunescan.core.data.LocalAiPreferences
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.feature.editor.EditorPreviewStage
import com.kitsunescan.feature.editor.EditorTransactionResult
import com.kitsunescan.feature.editor.EditorViewModel
import com.kitsunescan.feature.editor.seedAlignedRestoration
import com.kitsunescan.engine.output.MmSize
import com.kitsunescan.engine.renderer.PageFilter
import com.kitsunescan.engine.renderer.Adjustment
import com.kitsunescan.engine.renderer.RenderSpec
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
import java.io.IOException
import java.util.UUID

/**
 * End-to-end API 36 tests for Phase 03-5:
 * S14 Version History (empty notice, incompatible geometry warning, complete snapshot switch,
 * safe unused revision deletion protecting active/committed/source assets) and Application
 * lifecycle signal wiring (MODEL_SWITCHED, MEMORY_PRESSURE).
 */
@RunWith(AndroidJUnit4::class)
class VersionHistoryAndLifecycleTest {
    @Test
    fun replacingPageCancelsPendingPreviewAndRejectsLateWrite() {
        val (document, first) = seedPage(count = 2)
        val second = runBlocking { data().documents.pages(document).last().id }
        lateinit var editor: EditorViewModel
        ui.activityRule.scenario.onActivity {
            editor = ViewModelProvider(it)["page-switch-test", EditorViewModel::class.java]
        }
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val cancelled = kotlinx.coroutines.CompletableDeferred<Unit>()
        editor.beforePreview = { stage ->
            if (stage == EditorPreviewStage.BITMAP && editor.state.value.pageId == first) {
                entered.complete(Unit)
                try { kotlinx.coroutines.awaitCancellation() } finally { cancelled.complete(Unit) }
            }
        }
        ui.runOnIdle { editor.open(first, "page-one") }
        ui.waitUntil(20_000) { entered.isCompleted }
        editor.beforePreview = {}
        ui.runOnIdle { editor.open(second, "page-two") }
        ui.waitUntil(20_000) { cancelled.isCompleted && !editor.state.value.busy }
        assertEquals(second, editor.state.value.snapshot?.page?.id)
        assertNotNull(editor.state.value.bitmap)
        val before = checkNotNull(editor.state.value.draft)
        val writing = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        editor.beforeWrite = {
            writing.complete(Unit)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() }
        }
        try {
            ui.runOnIdle { editor.adjustment(Adjustment(brightness = 10)) }
            ui.waitUntil(20_000) { writing.isCompleted }
            ui.runOnIdle { editor.open(first, "page-three") }
            ui.waitUntil(20_000) { !editor.state.value.busy && editor.state.value.bitmap != null }
        } finally {
            release.complete(Unit)
        }
        ui.waitForIdle()
        assertEquals(first, editor.state.value.snapshot?.page?.id)
        assertEquals(before, runBlocking { data().documents.beginDraft(second) })
        assertFalse(editor.state.value.canUndo)
        assertNull(editor.state.value.transactionResult)
    }

    @Test fun continueAfterFailedAdjustmentWriteRestoresCancelledPreview() =
        verifyCancelledPreviewRecovery(filter = false)

    @Test fun continueAfterFailedFilterWriteRestoresCancelledPreview() =
        verifyCancelledPreviewRecovery(filter = true)

    private fun verifyCancelledPreviewRecovery(filter: Boolean) {
        val (page, vm) = openDraftForPreviewFailure(Color.BLUE, withResult = true)
        ui.runOnIdle { vm.adjustment(Adjustment(contrast = 5)) }
        click("editor-undo")
        awaitEnabled("editor-redo")
        val entry = vm.state.value
        val count = runBlocking { vm.loadRevisionHistory().size }
        click(if (filter) "editor-tab-2" else "editor-tab-1")
        awaitEnabled(if (filter) "filter-GRAYSCALE" else "adjust-slider-" + R.string.editor_brightness)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val late = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val target = if (filter) Adjustment(filter = PageFilter.GRAYSCALE) else Adjustment(brightness = 45)
        var writes = 0
        vm.beforeWrite = { writes++; throw IOException("Reject draft") }
        vm.beforePreview = { stage ->
            if (stage == EditorPreviewStage.PARAMETERS) {
                started.complete(Unit)
                withContext(NonCancellable) {
                    release.await()
                    late.complete(Unit)
                    throw IOException("Stale failure")
                }
            }
        }
        try {
            ui.runOnIdle { vm.adjustment(target) }
            ui.waitUntil(20_000) { started.isCompleted }
            val tool = checkNotNull(vm.state.value.parameters)
            assertEquals(target, tool.value)
            assertEquals(listOf(Adjustment()), tool.history.past)
            click("editor-back")
            awaitEnabled("tool-continue")
            assertEquals(EditorTransactionResult.COMMIT_FAILED, vm.state.value.transactionResult)
            vm.beforePreview = { if (it == EditorPreviewStage.PARAMETERS) resume.await() }
            click("tool-continue")
            assertSame(entry.bitmap, vm.state.value.bitmap)
            assertEquals(tool.history, vm.state.value.parameters?.history)
            resume.complete(Unit)
            ui.waitUntil(20_000) { vm.state.value.parameters?.displayed?.value == target }
            val recovered = checkNotNull(vm.state.value.bitmap)
            assertFalse(recovered.sameAs(checkNotNull(entry.bitmap)))
            val expected = runBlocking { data().renderer.render(checkNotNull(vm.state.value.renderInput), RenderSpec(1440)) }
            try { assertTrue(expected.sameAs(recovered)) } finally { expected.recycle() }
            release.complete(Unit)
            ui.waitUntil(20_000) { late.isCompleted }
            ui.waitForIdle()
            assertSame(recovered, vm.state.value.bitmap)
            assertFalse(vm.state.value.parameterPreviewFailed)
            assertEquals(tool.history, vm.state.value.parameters?.history)
            assertEquals(entry.canUndo, vm.state.value.canUndo)
            assertTrue(vm.state.value.canRedo)
            assertEquals(1, writes)
            assertEquals(entry.draft, runBlocking { data().documents.beginDraft(page) })
            assertEquals(count, runBlocking { vm.loadRevisionHistory().size })
        } finally {
            resume.complete(Unit)
            release.complete(Unit)
            vm.beforeWrite = {}
            vm.beforePreview = {}
        }
    }

    @Test fun failedOverviewExitRetriesUntilReadyAndCommitsOnlyOnce() {
        val (page, vm) = openDraftForPreviewFailure(withResult = true)
        val before = checkNotNull(vm.state.value.draft)
        val count = runBlocking { vm.loadRevisionHistory().size }
        var writes = 0
        var failures = 0
        vm.beforeWrite = { writes++ }
        vm.beforePreview = {
            if (it == EditorPreviewStage.PARAMETERS) {
                failures++
                throw IOException("Failed overview")
            }
        }
        click("editor-tab-2")
        click("filter-GRAYSCALE")
        awaitEnabled("parameter-preview-retry")
        click("editor-back")
        click("tool-continue")
        awaitEnabled("parameter-preview-retry")
        assertEquals(PageFilter.GRAYSCALE, vm.state.value.parameters?.value?.filter)
        ui.runOnIdle { vm.handleDraftBack() }
        click("tool-retry")
        awaitEnabled("tool-retry")
        assertEquals(2, failures)
        assertEquals(0, writes)
        assertEquals(before, runBlocking { data().documents.beginDraft(page) })
        val release = CompletableDeferred<Unit>()
        var retries = 0
        vm.beforePreview = { if (it == EditorPreviewStage.PARAMETERS) { retries++; release.await() } }
        try {
            click("tool-retry")
            ui.runOnIdle {
                vm.retryParameterExit()
                vm.handleDraftBack()
                vm.undo()
            }
            assertTrue(vm.state.value.parameterExitPending)
            assertEquals(1, retries)
            assertEquals(0, writes)
        } finally { release.complete(Unit) }
        awaitEnabled("editor-done")
        assertEquals(1, writes)
        assertEquals(count + 1, runBlocking { vm.loadRevisionHistory().size })
        assertEquals(before.generation + 1, vm.state.value.draft?.generation)
        assertEquals(PageFilter.GRAYSCALE, Adjustment.parse(vm.state.value.snapshot?.adjustment?.parametersJson).filter)
    }

    @Test fun failedOverviewCanDiscardOrChangeTargetAndHdFailureDoesNotBlockExit() {
        val (page, vm) = openDraftForPreviewFailure(withResult = true)
        ui.runOnIdle { vm.adjustment(Adjustment(contrast = 4)) }
        click("editor-undo")
        awaitEnabled("editor-redo")
        val before = checkNotNull(vm.state.value.draft)
        vm.beforePreview = { if (it == EditorPreviewStage.PARAMETERS) error("Failed target") }
        repeat(3) { step ->
            click("editor-tab-2")
            click("filter-GRAYSCALE")
            awaitEnabled("parameter-preview-retry")
            when (step) {
                0 -> {
                    click("editor-back")
                    click("tool-discard")
                }
                1 -> {
                    click("editor-undo")
                    click("editor-back")
                }
                else -> {
                    vm.beforePreview = { if (it == EditorPreviewStage.NATIVE) error("Optional HD") }
                    click("filter-ENHANCE")
                    ui.onNodeWithTag("editor-canvas").performTouchInput { doubleClick() }
                    ui.waitUntil(20_000) {
                        ui.onAllNodesWithText(context.getString(R.string.editor_hd_unavailable)).fetchSemanticsNodes().isNotEmpty()
                    }
                    assertFalse(vm.state.value.parameterPreviewFailed)
                    click("editor-back")
                }
            }
            awaitEnabled("editor-done")
            if (step < 2) {
                assertTrue(vm.state.value.canRedo)
                assertEquals(before, runBlocking { data().documents.beginDraft(page) })
            }
        }
        assertEquals(before.generation + 1, vm.state.value.draft?.generation)
        assertFalse(vm.state.value.canRedo)
    }

    @Test fun immediateExitSealsLastSliderValueAndContinueReusesMatchingFrame() {
        val (_, vm) = openDraftForPreviewFailure(withResult = true)
        click("editor-tab-1")
        awaitEnabled("adjust-slider-" + R.string.editor_brightness)
        val target = Adjustment(brightness = -35, contrast = 12, sharpen = 55)
        vm.beforeWrite = { throw IOException("Rejected") }
        ui.runOnIdle {
            val old = vm.beginSlider(AdjustmentField.BRIGHTNESS, -35)
            vm.beginSlider(AdjustmentField.CONTRAST, 12)
            val last = vm.beginSlider(AdjustmentField.SHARPEN, 52)
            vm.finishSlider(old)
            vm.updateSlider(last, 55)
            vm.handleDraftBack()
            vm.finishSlider(last)
        }
        awaitEnabled("tool-continue")
        val tool = checkNotNull(vm.state.value.parameters)
        assertEquals(target, tool.value)
        assertNull(tool.change)
        assertEquals(listOf(Adjustment(), Adjustment(brightness = -35), target.copy(sharpen = 0)), tool.history.past)
        click("tool-continue")
        ui.waitUntil(20_000) { vm.state.value.parameters?.displayed?.let { !it.fast && it.value == target } == true }
        val frame = vm.state.value.bitmap
        var requests = 0
        vm.beforePreview = { if (it == EditorPreviewStage.PARAMETERS) requests++ }
        click("editor-back")
        click("tool-continue")
        assertSame(frame, vm.state.value.bitmap)
        assertEquals(0, requests)
        vm.beforeWrite = {}
        click("editor-back")
        awaitEnabled("editor-done")
        assertEquals(target, Adjustment.parse(vm.state.value.snapshot?.adjustment?.parametersJson))
    }

    @Test
    fun lateParameterPreviewCannotPublishAfterUndoRetryOrExit() {
        val (page, vm) = openDraftForPreviewFailure(withResult = true)
        val entry = checkNotNull(vm.state.value.draft)
        val original = checkNotNull(vm.state.value.bitmap)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val completed = CompletableDeferred<Unit>()
        click("editor-tab-2")
        awaitEnabled("filter-ENHANCE")
        vm.beforePreview = {
            if (it == EditorPreviewStage.PARAMETERS) {
                started.complete(Unit)
                withContext(NonCancellable) {
                    release.await()
                    completed.complete(Unit)
                }
            }
        }
        try {
            click("filter-ENHANCE")
            ui.waitUntil(20_000) { started.isCompleted }
            click("editor-undo")
            assertSame(original, vm.state.value.bitmap)
            vm.beforePreview = { if (it == EditorPreviewStage.PARAMETERS) throw IOException("Preview failure") }
            click("filter-BLACK_WHITE")
            awaitEnabled("parameter-preview-retry")
            assertSame(original, vm.state.value.bitmap)
            vm.beforePreview = {}
            click("parameter-preview-retry")
            ui.waitUntil(20_000) { vm.state.value.bitmap !== original }
            assertEquals(entry, runBlocking { data().documents.beginDraft(page) })
            val rendered = checkNotNull(vm.state.value.bitmap)
            click("editor-back")
            awaitEnabled("editor-done")
            release.complete(Unit)
            ui.waitUntil(20_000) { completed.isCompleted }
            ui.waitForIdle()
            assertSame(rendered, vm.state.value.bitmap)
            assertEquals(entry.generation + 1, vm.state.value.draft?.generation)
            assertEquals(PageFilter.BLACK_WHITE, Adjustment.parse(vm.state.value.snapshot?.adjustment?.parametersJson).filter)
        } finally {
            release.complete(Unit)
            vm.beforePreview = {}
        }
    }

    @Test
    fun sliderHistoryStaysInMemoryAndPreviewRetryKeepsOneCommittedAdjustment() {
        val (page, editor) = openDraftForPreviewFailure(withResult = true)
        val original = checkNotNull(editor.state.value.draft)
        val bitmap = checkNotNull(editor.state.value.bitmap)
        click("editor-tab-1")
        awaitEnabled("adjust-slider-" + R.string.editor_brightness)
        fun drag(label: Int) {
            val slider = ui.onNodeWithTag("adjust-slider-$label")
            slider.performScrollTo().performTouchInput { swipe(center, Offset(width * .8f, center.y)) }
        }
        fun assertSlider(label: Int, expected: Int) {
            val slider = ui.onNodeWithTag("adjust-slider-$label")
            val progress = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
            assertEquals(expected, progress.current.toInt())
            ui.onNodeWithText(context.getString(label) + "  " + expected).assertExists()
        }
        val count = runBlocking { editor.loadRevisionHistory().size }
        var writes = 0
        editor.beforeWrite = { writes++ }
        for (label in listOf(R.string.editor_brightness, R.string.editor_contrast, R.string.editor_sharpen)) {
            drag(label)
            awaitEnabled("editor-undo")
            click("editor-undo")
            assertSlider(label, 0)
            assertEquals(original, runBlocking { data().documents.beginDraft(page) })
            click("editor-redo")
        }
        val parameters = checkNotNull(editor.state.value.parameters)
        assertEquals(3, parameters.history.past.size)
        assertTrue(parameters.value.brightness > 0 && parameters.value.contrast > 0 && parameters.value.sharpen > 0)
        assertEquals(count, runBlocking { editor.loadRevisionHistory().size })
        assertEquals(0, writes)
        repeat(3) { click("editor-undo") }
        assertSame(bitmap, editor.state.value.bitmap)
        ui.onNodeWithTag("editor-undo").assertIsNotEnabled()
        repeat(3) { click("editor-redo") }
        editor.beforePreview = { if (it == EditorPreviewStage.BITMAP) throw IOException("Preview refresh") }
        click("editor-back")
        awaitEnabled("editor-preview-retry")
        val saved = runBlocking { data().documents.beginDraft(page) }
        assertEquals(original.generation + 1, saved.generation)
        assertEquals(EditorTransactionResult.COMMITTED_PREVIEW_FAILED, editor.state.value.transactionResult)
        editor.beforePreview = {}
        click("editor-preview-retry")
        awaitEnabled("editor-done")
        assertEquals(parameters.value, Adjustment.parse(editor.state.value.snapshot?.adjustment?.parametersJson))
        assertEquals(1, writes)
        assertEquals(count + 1, runBlocking { editor.loadRevisionHistory().size })
        assertEquals(saved, runBlocking { data().documents.beginDraft(page) })
        click("editor-undo")
        awaitEnabled("editor-redo")
        assertEquals(original.workingRevisionId, editor.state.value.draft?.workingRevisionId)
        assertFalse(editor.state.value.canUndo)
    }

    @Test
    fun adjustmentWriteFailureRetainsSessionAcrossRotationAndRetriesOnlyPreviewAfterCommit() {
        val (page, editor) = openDraftForPreviewFailure(withResult = true)
        val source = data()
        val original = checkNotNull(editor.state.value.draft)
        click("editor-tab-1")
        awaitEnabled("adjust-slider-" + R.string.editor_brightness)
        editor.beforeWrite = { throw IOException("Injected failure") }
        ui.runOnIdle {
            editor.adjustment(Adjustment(brightness = 10))
            editor.handleDraftBack()
            editor.handleDraftBack()
        }
        awaitEnabled("tool-retry")
        val checkpoint = checkNotNull(editor.state.value.tool)
        ui.activityRule.scenario.recreate()
        awaitEnabled("tool-retry")
        assertSame(checkpoint, editor.state.value.tool)
        assertEquals(EditorTransactionResult.COMMIT_FAILED, editor.state.value.transactionResult)
        assertEquals(original, runBlocking { source.documents.beginDraft(page) })
        editor.beforeWrite = {}
        editor.beforePreview = { if (it == EditorPreviewStage.BITMAP) throw IOException("Preview after commit") }
        click("tool-retry")
        awaitEnabled("editor-preview-retry")
        val adjusted = runBlocking { source.documents.beginDraft(page) }
        assertNull(editor.state.value.tool)
        assertNotEquals(original.workingRevisionId, adjusted.workingRevisionId)
        assertEquals(original.generation + 1, adjusted.generation)
        assertEquals(EditorTransactionResult.COMMITTED_PREVIEW_FAILED, editor.state.value.transactionResult)
        editor.beforePreview = {}
        click("editor-preview-retry")
        awaitEnabled("editor-done")
        assertEquals(adjusted, runBlocking { source.documents.beginDraft(page) })
        assertTrue(editor.state.value.canUndo)
        assertFalse(editor.state.value.canRedo)
        assertEquals(EditorTransactionResult.COMMITTED, editor.state.value.transactionResult)
    }

    @Test
    fun equalAndAbandonedSessionsPreservePageRedoAndRepeatedVisitsAreSeparate() {
        val (page, vm) = openDraftForPreviewFailure(withResult = true)
        fun versions() = runBlocking { vm.loadRevisionHistory().size }
        val count = versions()
        val head = runBlocking { data().documents.current(page) }
        repeat(2) { visit ->
            click("editor-tab-1")
            awaitEnabled("adjust-slider-" + R.string.editor_brightness)
            ui.onNodeWithTag("editor-undo").assertIsNotEnabled()
            ui.runOnIdle {
                val gesture = vm.beginSlider(AdjustmentField.BRIGHTNESS, 0)
                repeat(20) { vm.updateSlider(gesture, it) }
                vm.updateSlider(gesture, visit + 21)
                vm.finishSlider(gesture)
                assertEquals(1, vm.state.value.parameters?.history?.past?.size)
                vm.handleDraftBack()
                vm.handleDraftBack()
            }
            awaitEnabled("editor-done")
            assertEquals(count + visit + 1, versions())
        }
        click("editor-undo")
        awaitEnabled("editor-redo")
        val entry = checkNotNull(vm.state.value.draft)
        val initial = Adjustment(brightness = 21)
        assertEquals(initial, Adjustment.parse(vm.state.value.snapshot?.adjustment?.parametersJson))
        repeat(5) { step ->
            click("editor-tab-2")
            awaitEnabled("filter-GRAYSCALE")
            ui.onNodeWithTag("editor-undo").assertIsNotEnabled()
            if (step != 0) {
                click("filter-GRAYSCALE")
                click("filter-ENHANCE")
                click("filter-ENHANCE")
                assertEquals(2, vm.state.value.parameters?.history?.past?.size)
                assertEquals(initial.copy(filter = PageFilter.ENHANCE), vm.state.value.parameters?.value)
            }
            assertEquals(count + 2, versions())
            when (step) {
                1 -> repeat(2) { click("editor-undo") }
                2 -> click("filter-ORIGINAL")
                3 -> vm.beforeWrite = { throw IOException("Discard") }
            }
            click("editor-back")
            if (step == 3) {
                awaitEnabled("tool-discard")
                click("tool-discard")
                vm.beforeWrite = {}
            }
            awaitEnabled("editor-done")
            if (step < 4) {
                assertEquals(entry, runBlocking { data().documents.beginDraft(page) })
                assertTrue(vm.state.value.canRedo)
            }
        }
        assertFalse(vm.state.value.canRedo)
        assertEquals(count + 3, versions())
        click("editor-undo")
        awaitEnabled("editor-redo")
        assertEquals(entry.workingRevisionId, vm.state.value.draft?.workingRevisionId)
        click("editor-redo")
        awaitEnabled("editor-undo")
        assertEquals(initial.copy(filter = PageFilter.ENHANCE), Adjustment.parse(vm.state.value.snapshot?.adjustment?.parametersJson))
        assertEquals(head, runBlocking { data().documents.current(page) })
        click("editor-back")
        click("editor-discard")
        awaitEnabled("page-$page")
        assertEquals(head, runBlocking { data().documents.current(page) })
    }

    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private var documentId: String? = null

    private fun data() = runBlocking { ScanData.get(context) }

    private fun seedPage(width: Int = 96, height: Int = 128, count: Int = 1, color: Int = Color.WHITE): Pair<String, String> = runBlocking {
        val d = data()
        val doc = d.documents.createDocument("Hist-" + UUID.randomUUID())
        documentId = doc.id
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        val bytes = ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            bitmap.recycle()
            it.toByteArray()
        }
        repeat(count) { d.importer.import(doc.id, "IMAGE") { ByteArrayInputStream(bytes) } }
        val pageId = d.documents.observePages(doc.id).first().first().id
        doc.id to pageId
    }

    private fun importModel(asset: String, name: String) = runBlocking {
        data().models.importModel(name) { inst.context.assets.open(asset) }
    }

    private fun clearModels() = runBlocking {
        val d = data()
        for (model in d.models.listModels()) {
            d.models.deleteModel(model.id)
        }
    }

    private fun dumpTree(): String =
        ui.onAllNodes(isRoot(), useUnmergedTree = true).printToString()

    private fun awaitTag(tag: String, timeoutMs: Long = 30_000, useUnmergedTree: Boolean = false) {
        try {
            ui.waitUntil(timeoutMs) {
                ui.onAllNodesWithTag(tag, useUnmergedTree = useUnmergedTree).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("Timed out waiting for tag $tag\n" + dumpTree(), e)
        }
    }

    private fun awaitHistoryDeletion(removed: String, vararg retained: String) {
        // A new history generation briefly clears every row. Check a single loaded tree.
        val removedTag = "history-item-$removed"
        val retainedTags = retained.map { "history-item-$it" }
        val rows = (retainedTags + removedTag).map { hasTestTag(it) }.reduce { a, b -> a or b }
        ui.waitUntil(15_000) {
            val tags = ui.onAllNodes(rows).fetchSemanticsNodes().map { it.config[SemanticsProperties.TestTag] }
            removedTag !in tags && retainedTags.all { it in tags }
        }
        ui.onNodeWithTag(removedTag).assertDoesNotExist()
        retainedTags.forEach { ui.onNodeWithTag(it).assertExists() }
    }

    private fun awaitEnabled(tag: String, timeoutMs: Long = 30_000) {
        try {
            ui.waitUntil(timeoutMs) {
                ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("Timed out waiting for enabled $tag\n" + dumpTree(), e)
        }
    }

    private fun click(tag: String, timeoutMs: Long = 30_000) {
        awaitEnabled(tag, timeoutMs)
        ui.onNodeWithTag(tag).performClick()
    }

    @After
    fun cleanup() = runBlocking {
        val d = data()
        for (job in d.batch.observeJobs().first()) {
            d.batch.cancelJob(job.id)
            d.batch.dismissJob(job.id)
        }
        documentId?.let { id -> runCatching { d.documents.deleteDocuments(setOf(id)) } }
        clearModels()
        LocalAiPreferences(context).resetDefaults()
    }

    private fun changeBrightness(editor: EditorViewModel, brightness: Int): String {
        ui.runOnIdle { editor.adjustment(Adjustment(brightness = brightness)) }
        ui.waitUntil(20_000) { !editor.state.value.busy }
        assertEquals(EditorTransactionResult.COMMITTED, editor.state.value.transactionResult)
        return checkNotNull(editor.state.value.draft).workingRevisionId
    }

    private fun deleteInHistory(revision: String) {
        click("editor-page-count")
        click("editor-history")
        click("history-delete-$revision")
        click("history-delete-confirm")
    }

    @Test
    fun committedDeleteSurvivesRecreationAndHistoryExitBeforeUndoPublication() {
        val (page, editor) = openDraftForPreviewFailure()
        val base = checkNotNull(editor.state.value.draft).workingRevisionId
        val middle = changeBrightness(editor, 10)
        val latest = changeBrightness(editor, 20)
        val draft = editor.state.value.draft
        val committed = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var writes = 0
        editor.beforeWrite = { writes++ }
        editor.afterHistoryDelete = {
            committed.complete(Unit)
            release.await()
        }
        try {
            deleteInHistory(middle)
            ui.waitUntil(20_000) { committed.isCompleted }
            assertFalse(runBlocking { editor.loadRevisionHistory().any { it.revision.id == middle } })
            ui.runOnIdle { editor.deleteHistoricalRevision(middle, 0) }
            ui.activityRule.scenario.recreate()
            click("history-back")
            ui.runOnIdle {
                editor.undo()
                editor.switchToRevision(base)
                editor.finish(false)
                assertTrue(editor.state.value.busy)
                assertEquals(1, writes)
            }
        } finally {
            release.complete(Unit)
        }
        awaitEnabled("editor-undo")
        assertEquals(1L, editor.state.value.historyGeneration)
        assertEquals(EditorTransactionResult.COMMITTED, editor.state.value.transactionResult)
        assertEquals(draft, runBlocking { data().documents.beginDraft(page) })
        click("editor-undo")
        awaitEnabled("editor-redo")
        assertEquals(base, editor.state.value.draft?.workingRevisionId)
        assertFalse(editor.state.value.canUndo)
        click("editor-redo")
        awaitEnabled("editor-undo")
        assertEquals(latest, editor.state.value.draft?.workingRevisionId)
    }

    @Test
    fun failedHistoryDeletePreservesRedoAndListUntilRetryCommits() {
        val (page, editor) = openDraftForPreviewFailure()
        val target = changeBrightness(editor, 10)
        click("editor-undo")
        awaitEnabled("editor-redo")
        val draft = editor.state.value.draft
        editor.beforeWrite = { throw IOException("Injected deletion failure") }
        deleteInHistory(target)
        ui.waitUntil(20_000) { !editor.state.value.busy && editor.state.value.error }
        ui.onNodeWithText(context.getString(R.string.history_delete_failed)).assertIsDisplayed()
        awaitEnabled("history-delete-$target")
        assertTrue(editor.state.value.canRedo)
        assertEquals(0L, editor.state.value.historyGeneration)
        assertTrue(runBlocking { editor.loadRevisionHistory().any { it.revision.id == target } })
        editor.beforeWrite = {}
        click("history-delete-$target")
        click("history-delete-confirm")
        awaitTag("history-empty-notice")
        ui.onNodeWithTag("history-item-$target").assertDoesNotExist()
        assertFalse(editor.state.value.canRedo)
        assertFalse(editor.state.value.canUndo)
        assertEquals(draft, runBlocking { data().documents.beginDraft(page) })
        click("history-back")
        awaitEnabled("editor-done")
        ui.onNodeWithTag("editor-redo").assertIsNotEnabled()
    }

    @Test
    fun lateHistoryDeleteCannotPublishIntoReplacementSession() {
        val (document, first) = seedPage(count = 2)
        val second = runBlocking { data().documents.pages(document).last().id }
        val editor = ui.runOnIdle {
            ViewModelProvider(ui.activity)["history-switch-test", EditorViewModel::class.java]
        }
        ui.runOnIdle { editor.open(first, "first") }
        ui.waitUntil(20_000) { !editor.state.value.busy }
        val target = changeBrightness(editor, 10)
        changeBrightness(editor, 20)
        val committed = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        editor.afterHistoryDelete = {
            committed.complete(Unit)
            withContext(NonCancellable) { release.await() }
            returned.complete(Unit)
        }
        try {
            ui.runOnIdle {
                editor.setPanel(EditorPanel.HISTORY)
                editor.deleteHistoricalRevision(target, 0)
            }
            ui.waitUntil(20_000) { committed.isCompleted }
            ui.runOnIdle { editor.open(second, "second") }
            ui.waitUntil(20_000) { !editor.state.value.busy }
        } finally {
            release.complete(Unit)
        }
        ui.waitUntil(20_000) { returned.isCompleted }
        ui.runOnIdle {
            assertEquals(second, editor.state.value.draft?.pageId)
            assertEquals(0L, editor.state.value.historyGeneration)
            assertNull(editor.state.value.transactionResult)
            assertFalse(editor.state.value.canUndo)
            assertFalse(editor.state.value.canRedo)
        }
    }

    @Test
    fun emptyHistoryShowsNoticeAndProtectsCurrentRevision() {
        val (docId, pageId) = seedPage()
        val initialRevId = runBlocking { data().documents.renderSnapshot(pageId).revision.id }

        click("document-$docId")
        click("page-$pageId")
        awaitEnabled("editor-done")

        click("editor-page-count")
        click("editor-history")
        awaitTag("history-empty-notice")
        ui.onNodeWithTag("history-item-$initialRevId").assertExists()
        ui.onNodeWithTag("history-delete-$initialRevId").assertDoesNotExist()

        val dispatcher = ui.activity.onBackPressedDispatcher
        val arrow = ui.onNodeWithTag("history-back")
        val origin = arrow.fetchSemanticsNode().positionInRoot.x
        ui.runOnIdle { dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 120f, 0f, BackEventCompat.EDGE_LEFT)) }
        ui.runOnIdle { dispatcher.dispatchOnBackProgressed(BackEventCompat(160f, 120f, 0.5f, BackEventCompat.EDGE_LEFT)) }
        assertTrue(arrow.fetchSemanticsNode().positionInRoot.x > origin)
        ui.onNodeWithTag("editor-done").assertExists()
        ui.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        assertEquals(origin, arrow.fetchSemanticsNode().positionInRoot.x, 1f)
        ui.onNodeWithTag("history-item-$initialRevId").assertExists()
        ui.runOnIdle { dispatcher.onBackPressed() }
        awaitEnabled("editor-done")

        // Repository guard must reject deleting the committed/only revision.
        var rejected = false
        runBlocking {
            try {
                data().documents.deleteHistoricalRevision(pageId, initialRevId)
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
        }
        assertTrue(rejected)
    }

    @Test
    fun historySwitchesCompleteSnapshotWithinDraftThenDropsIntermediateVersions() {
        clearModels()
        importModel("generated/strnet2-256.onnx", "strnet2-256.onnx")
        val (docId, pageId) = seedPage(width = 96, height = 128)
        val rev1Id = runBlocking { data().documents.renderSnapshot(pageId).revision.id }

        // Create Revision 2 via real local AI batch on 96x128 geometry.
        val rev2Id = runBlocking {
            val d = data()
            val job = d.batch.createJob(docId)
            d.batch.runJob(job.id)
            d.batch.dismissJob(job.id)
            val snap = d.documents.renderSnapshot(pageId)
            assertEquals("CPU", snap.restoration?.actualBackend)
            assertEquals(listOf(snap.revision), d.database.documents().revisions(pageId))
            snap.revision.id
        }

        // Open Editor, rotate to 128x96 (Revision 3, different geometry), confirm AI invalidation, then switch within the session.
        click("document-$docId")
        click("page-$pageId")
        click("editor-tab-0")
        click("geometry-rotate")
        click("editor-rotate")
        click("geometry-back")
        click("geometry-confirm-invalidate")
        awaitEnabled("editor-undo")
        // Switch before closing the session. The superseded rotation must not survive exit.
        click("editor-page-count")
        click("editor-history")
        awaitTag("history-incompatible-$rev2Id", useUnmergedTree = true)
        click("history-item-$rev2Id")
        awaitTag("history-incompatible-warning")
        click("history-switch-confirm")
        awaitEnabled("editor-undo")
        click("editor-done")
        awaitEnabled("page-$pageId")

        val restoredSnap = runBlocking { data().documents.renderSnapshot(pageId) }
        assertEquals(rev2Id, restoredSnap.revision.id)
        assertEquals(96, restoredSnap.geometry.width)
        assertEquals("CPU", restoredSnap.restoration?.actualBackend)

        click("page-$pageId")
        click("editor-page-count")
        click("editor-history")
        awaitTag("history-empty-notice")
        ui.onNodeWithTag("history-item-$rev1Id").assertDoesNotExist()
        ui.onNodeWithTag("history-item-$rev2Id").assertExists()
        val rendered = runBlocking { data().renderer.render(restoredSnap, RenderSpec(maxEdge = 256)) }
        try {
            assertEquals(96, rendered.width)
            assertEquals(128, rendered.height)
        } finally {
            rendered.recycle()
        }
    }

    @Test
    fun lifecycleSignalsReleaseIdleSessionOnModelSwitchAndMemoryPressure() {
        clearModels()
        importModel("generated/strnet2-256.onnx", "strnet2-256.onnx")
        val model2 = importModel("generated/strnet2-512.onnx", "strnet2-512.onnx")
        val (docId, _) = seedPage(width = 96, height = 96)

        // Run real inference with default model 1 -> cached session becomes active.
        runBlocking {
            val d = data()
            val job = d.batch.createJob(docId)
            d.batch.runJob(job.id)
            d.batch.dismissJob(job.id)
            assertTrue(d.localEngine.hasCachedSession())

            // Switching default model while idle triggers MODEL_SWITCHED and releases old cached session.
            d.models.setDefault(model2.id)
            assertFalse(d.localEngine.hasCachedSession())

            // Re-warm cached session with model 2.
            val job2 = d.batch.createJob(docId)
            d.batch.runJob(job2.id)
            d.batch.dismissJob(job2.id)
            assertTrue(d.localEngine.hasCachedSession())
        }

        // Dispatch TRIM_MEMORY_BACKGROUND to KitsuneScanApplication -> releases idle cached session.
        val app = context.applicationContext as KitsuneScanApplication
        @Suppress("DEPRECATION")
        app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)

        ui.waitUntil(15_000) {
            runBlocking { !data().localEngine.hasCachedSession() }
        }
        assertFalse(runBlocking { data().localEngine.hasCachedSession() })
    }

    // Old builds advanced the head and removed the draft without pruning. Use this
    // fixture only for compatibility tests of unavailable legacy snapshots.
    private suspend fun commitLegacyFixture(draft: com.kitsunescan.core.data.EditDraftRow): com.kitsunescan.core.data.EditRevisionRow {
        val dao = data().database.documents()
        check(dao.advanceHead(draft.pageId, draft.baseGeneration, draft.workingRevisionId) == 1)
        check(dao.deleteDraft(draft.pageId, draft.token, draft.generation) == 1)
        return checkNotNull(dao.revision(draft.workingRevisionId))
    }

    @Test
    fun corruptedSnapshotAndPhysicalSizeOnlyChangeWorkCorrectlyInHistory() {
        clearModels()
        importModel("generated/strnet2-256.onnx", "strnet2-256.onnx")
        val (docId, pageId) = seedPage(width = 96, height = 128)
        val original = runBlocking { data().documents.renderSnapshot(pageId).revision }
        val rev1Id = original.id

        // Create Revision 2 via real local AI batch, then Revision 3 changing ONLY physical print size from rev1.
        val (rev2Id, rev3Id) = runBlocking {
            val d = data()
            val job = d.batch.createJob(docId)
            d.batch.runJob(job.id)
            d.batch.dismissJob(job.id)
            val rev2Snap = d.documents.renderSnapshot(pageId)
            val brokenAssetId = checkNotNull(rev2Snap.restoration?.outputAssetId)

            val draft = d.documents.beginDraft(pageId)
            // Reproduce a pre-upgrade history including a now superseded batch output.
            d.database.documents().insertRevision(original)
            val atRev1 = d.documents.selectDraftRevision(draft, rev1Id)
            val sized = d.documents.savePhysicalSize(atRev1, MmSize(210.0, 297.0))
            val committed = commitLegacyFixture(sized)

            // Simulate missing/corrupted restoration file for unused Revision 2 and run AssetStore recovery.
            val assetFile = File(File(context.filesDir, "scan-data/assets"), brokenAssetId)
            assertTrue(assetFile.delete())
            d.assets.recover()

            rev2Snap.revision.id to committed.id
        }

        // Open S14 on Revision 3: valid versions load, physical-size-only rev1 is compatible, broken rev2 is marked unavailable and removable.
        click("document-$docId")
        click("page-$pageId")
        click("editor-page-count")
        click("editor-history")

        awaitTag("history-item-$rev3Id")
        awaitTag("history-item-$rev1Id")
        awaitTag("history-unavailable-$rev2Id", useUnmergedTree = true)
        ui.onNodeWithTag("history-empty-notice").assertDoesNotExist()
        ui.onNodeWithTag("history-incompatible-$rev1Id", useUnmergedTree = true).assertDoesNotExist()

        // Inspect broken Revision 2 -> shows unavailable detail and blocks switching.
        click("history-item-$rev2Id")
        awaitTag("history-unavailable-detail")
        ui.onNodeWithTag("history-switch-confirm").assertDoesNotExist()
        click("history-detail-close")

        // Broken unused Revision 2 can still be safely removed.
        click("history-delete-$rev2Id")
        click("history-delete-confirm")
        awaitHistoryDeletion(rev2Id, rev3Id, rev1Id)
    }

    @Test
    fun deferredBackgroundSignalFlushesWhenBatchCompletes() {
        clearModels()
        importModel("generated/strnet2-256.onnx", "strnet2-256.onnx")
        val (docId, _) = seedPage(width = 96, height = 96)
        val app = context.applicationContext as KitsuneScanApplication

        runBlocking {
            val d = data()
            // Warm session via real local AI batch.
            val job = d.batch.createJob(docId)
            d.batch.runJob(job.id)
            d.batch.dismissJob(job.id)
            assertTrue(d.localEngine.hasCachedSession())

            // Background event arriving during an active batch is deferred (not dropped), keeping session alive until batch ends.
            d.localEngine.beginBatch()
            @Suppress("DEPRECATION")
            app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertTrue(d.localEngine.hasCachedSession())

            // When the batch ends while still in background, the deferred release executes immediately.
            d.localEngine.endBatch()
            assertFalse(d.localEngine.hasCachedSession())

            // If the user returns to the foreground before the batch finishes, deferred BACKGROUND_IDLE is cleared.
            val job2 = d.batch.createJob(docId)
            d.batch.runJob(job2.id)
            d.batch.dismissJob(job2.id)
            assertTrue(d.localEngine.hasCachedSession())

            d.localEngine.beginBatch()
            @Suppress("DEPRECATION")
            app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            d.localEngine.clearPendingBackgroundIdle()
            d.localEngine.endBatch()
            assertTrue(d.localEngine.hasCachedSession())
        }
    }

    @Test
    fun rgbCandidateCommitProtectsBothAssetsAcrossEditorCloseAndReopen() {
        clearModels()
        importModel("generated/strnet2-256.onnx", "strnet2-256.onnx")
        val source = data()
        source.aiPreferences.updatePaper { it.copy(mode = com.kitsunescan.restoration.PaperMode.COLOR_ENHANCEMENT) }
        try {
            val (docId, pageId) = seedPage()
            click("document-$docId")
            click("page-$pageId")
            click("editor-tab-3")
            awaitEnabled("ai-run")
            ui.onNodeWithTag("ai-run").performScrollTo().performClick()
            awaitEnabled("mock-apply", 45_000)
            lateinit var editor: EditorViewModel
            ui.activityRule.scenario.onActivity { activity ->
                editor = ViewModelProvider(activity)["page-editor", EditorViewModel::class.java]
            }
            val candidate = checkNotNull(editor.state.value.candidate)
            val reference = checkNotNull(candidate.row.rgbReferenceAssetId)
            editor.beforePreview = { if (it == EditorPreviewStage.BITMAP) throw IOException("Preview after commit") }
            click("mock-apply")
            awaitEnabled("page-$pageId")
            assertNull(editor.state.value.candidate)
            assertTrue(editor.state.value.closed)
            runBlocking {
                assertFalse(source.documents.hasActiveDraft(pageId))
                val saved = source.documents.renderSnapshot(pageId)
                assertEquals(saved.revision.id, source.documents.head(pageId).revisionId)
                assertEquals(candidate.row.id, saved.restoration?.id)
                source.localEngine.discardCandidateAssets(candidate.row.outputAssetId, reference)
                assertTrue(source.renderer.hasReadableBrushReference(saved))
                assertTrue(source.assets.verifiedFile(candidate.row.outputAssetId).isFile)
            }
            editor.beforePreview = {}
            click("page-$pageId")
            awaitEnabled("editor-tab-4")
            assertEquals(candidate.row.id, editor.state.value.snapshot?.restoration?.id)
            assertEquals(candidate.draft.baseGeneration + 1, runBlocking { source.documents.head(pageId).generation })
            assertFalse(editor.state.value.canUndo)
            assertEquals(reference, editor.state.value.snapshot?.restoration?.rgbReferenceAssetId)
        } finally {
            source.aiPreferences.resetDefaults()
        }
    }

    @Test
    fun editorDistinguishesRejectedWritesFromCommittedChangesWithABrokenPreview() {
        val (docId, pageId) = seedPage()
        click("document-$docId")
        click("page-$pageId")
        awaitEnabled("editor-done")
        lateinit var editor: EditorViewModel
        ui.activityRule.scenario.onActivity { activity ->
            editor = ViewModelProvider(activity)["page-editor", EditorViewModel::class.java]
        }
        val original = checkNotNull(editor.state.value.snapshot)
        val source = data()
        ui.runOnIdle {
            editor.geometry { geometry ->
                // The storage contract requires a nonblank string. An unknown encoding fails in the renderer.
                geometry.copy(id = UUID.randomUUID().toString(), transformJson = """{"type":"test-unreadable"}""")
            }
        }
        ui.waitUntil(30_000) { !editor.state.value.busy && editor.state.value.transactionResult != null }
        val state = editor.state.value
        assertEquals(EditorTransactionResult.COMMITTED_PREVIEW_FAILED, state.transactionResult)
        val saved = runBlocking { source.documents.beginDraft(pageId) }
        assertNotEquals(original.revision.id, saved.workingRevisionId)
        assertEquals(saved.workingRevisionId, state.snapshot?.revision?.id)
        assertTrue(state.canUndo)

        ui.runOnIdle { editor.undo() }
        ui.waitUntil(30_000) { !editor.state.value.busy && editor.state.value.bitmap != null }
        assertEquals(original.revision.id, editor.state.value.snapshot?.revision?.id)

        val concurrent = runBlocking {
            source.documents.savePhysicalSize(source.documents.beginDraft(pageId), MmSize(210.0, 297.0))
        }
        ui.runOnIdle { editor.adjustment(Adjustment(brightness = 20)) }
        ui.waitUntil(30_000) { !editor.state.value.busy && editor.state.value.transactionResult != null }
        assertEquals(EditorTransactionResult.COMMIT_FAILED, editor.state.value.transactionResult)
        assertEquals(original.revision.id, editor.state.value.snapshot?.revision?.id)
        assertEquals(concurrent, runBlocking { source.documents.beginDraft(pageId) })

        for (action in listOf("editor-done", "editor-back")) {
            val previousError = editor.state.value.errorNonce
            click(action)
            ui.waitUntil(30_000) { !editor.state.value.busy && editor.state.value.errorNonce > previousError }
            ui.onNodeWithTag("editor-back").assertIsDisplayed()
            assertFalse(editor.state.value.closed)
            assertNotNull(editor.state.value.draft)
            assertEquals(concurrent, runBlocking { source.documents.beginDraft(pageId) })
        }
    }

    private fun openDraftForPreviewFailure(
        color: Int = Color.WHITE,
        withResult: Boolean = false
    ): Pair<String, EditorViewModel> {
        val (document, page) = seedPage(count = 2, color = color)
        if (withResult) seedAlignedRestoration(data(), page)
        click("document-$document")
        click("page-$page")
        awaitEnabled("editor-done")
        lateinit var editor: EditorViewModel
        ui.activityRule.scenario.onActivity { editor = ViewModelProvider(it)["page-editor", EditorViewModel::class.java] }
        return page to editor
    }

    @Test
    fun snapshotReadFailureKeepsDirtyDraftForRetryAndSavingOnNextPage() {
        val (page, editor) = openDraftForPreviewFailure()
        val source = data()
        val original = checkNotNull(editor.state.value.snapshot)
        val starting = checkNotNull(editor.state.value.draft)
        val next = editor.state.value.pageIds.last()
        editor.beforePreview = { stage -> if (stage == EditorPreviewStage.SNAPSHOT) throw IOException("Injected snapshot read failure") }
        ui.runOnIdle { editor.adjustment(Adjustment(brightness = 25)) }
        awaitEnabled("editor-preview-retry")
        val saved = checkNotNull(editor.state.value.draft)
        assertTrue(editor.state.value.dirty)
        assertTrue(editor.state.value.canUndo)
        assertNull(editor.state.value.snapshot)
        assertNull(editor.state.value.bitmap)
        assertEquals(EditorTransactionResult.COMMITTED_PREVIEW_FAILED, editor.state.value.transactionResult)
        assertEquals(starting.generation + 1, saved.generation)
        assertEquals(saved, runBlocking { source.documents.observeDrafts().first().single { it.pageId == page } })
        fun revisions() = runBlocking {
            source.documents.pageRevisionHistory(page, saved.workingRevisionId, original.geometry.id).map { it.revision.id }
        }
        val written = revisions()
        assertEquals(2, written.size)

        click("editor-back")
        click("editor-continue")
        click("editor-preview-retry")
        awaitEnabled("editor-preview-retry")
        assertEquals(saved, editor.state.value.draft)
        assertEquals(written, revisions())

        editor.beforePreview = {}
        click("editor-preview-retry")
        awaitEnabled("editor-undo")
        assertEquals(saved, editor.state.value.draft)
        assertEquals(written, revisions())
        assertEquals(25, Adjustment.parse(editor.state.value.snapshot?.adjustment?.parametersJson).brightness)

        // Move to an existing revision and fail preview again. Saving while the snapshot is
        // unavailable must still finish the draft before the next page opens.
        click("editor-undo")
        awaitEnabled("editor-redo")
        editor.beforePreview = { stage -> if (stage == EditorPreviewStage.SNAPSHOT) throw IOException("Injected redo read failure") }
        click("editor-redo")
        awaitEnabled("editor-preview-retry")
        val redone = checkNotNull(editor.state.value.draft)
        assertEquals(saved.workingRevisionId, redone.workingRevisionId)
        assertEquals(saved.generation + 2, redone.generation)
        assertEquals(written, revisions())
        editor.beforePreview = {}
        click("editor-next")
        click("editor-save")
        ui.waitUntil(30_000) { !editor.state.value.busy && editor.state.value.snapshot?.page?.id == next }
        assertEquals(saved.workingRevisionId, runBlocking { source.documents.current(page).id })
        assertFalse(runBlocking { source.documents.hasActiveDraft(page) })
        assertEquals(listOf(saved.workingRevisionId), revisions())
        assertEquals(25, runBlocking {
            Adjustment.parse(source.documents.renderSnapshot(page).adjustment?.parametersJson).brightness
        })
    }

    @Test
    fun bitmapFailureKeepsTheSnapshotAndAllowsDiscardWithoutChangingTheSavedPage() {
        val (page, editor) = openDraftForPreviewFailure()
        val source = data()
        val starting = checkNotNull(editor.state.value.draft)
        editor.beforePreview = { stage -> if (stage == EditorPreviewStage.BITMAP) throw IOException("Injected bitmap render failure") }
        ui.runOnIdle { editor.adjustment(Adjustment(contrast = 20)) }
        awaitEnabled("editor-preview-retry")
        val saved = checkNotNull(editor.state.value.draft)
        assertTrue(editor.state.value.dirty)
        assertEquals(saved.workingRevisionId, editor.state.value.snapshot?.revision?.id)
        assertNull(editor.state.value.bitmap)
        assertEquals(EditorTransactionResult.COMMITTED_PREVIEW_FAILED, editor.state.value.transactionResult)
        click("editor-next")
        click("editor-continue")
        assertEquals(saved, editor.state.value.draft)
        assertEquals(saved, runBlocking { source.documents.observeDrafts().first().single { it.pageId == page } })

        click("editor-back")
        click("editor-discard")
        awaitEnabled("page-$page")
        assertFalse(runBlocking { source.documents.hasActiveDraft(page) })
        assertEquals(starting.baseRevisionId, runBlocking { source.documents.current(page).id })
    }

    @Test
    fun previewFailureShowsErrorAndDisablesSwitch() {
        clearModels()
        importModel("generated/strnet2-256.onnx", "strnet2-256.onnx")
        val (docId, pageId) = seedPage(width = 96, height = 128)
        val original = runBlocking { data().documents.renderSnapshot(pageId).revision }
        val rev1Id = original.id

        // Create Revision 2 via real local AI batch, then commit Revision 3 from rev1 (without recovery on broken asset).
        val rev2Id = runBlocking {
            val d = data()
            val job = d.batch.createJob(docId)
            d.batch.runJob(job.id)
            d.batch.dismissJob(job.id)
            val rev2Snap = d.documents.renderSnapshot(pageId)
            val assetId = checkNotNull(rev2Snap.restoration?.outputAssetId)

            val draft = d.documents.beginDraft(pageId)
            // Reproduce a pre-upgrade history including a now superseded batch output.
            d.database.documents().insertRevision(original)
            val atRev1 = d.documents.selectDraftRevision(draft, rev1Id)
            val sized = d.documents.savePhysicalSize(atRev1, MmSize(210.0, 297.0))
            commitLegacyFixture(sized)

            // Delete the file on disk WITHOUT running AssetStore.recover(), so DB still reports READY when S14 opens.
            val assetFile = File(File(context.filesDir, "scan-data/assets"), assetId)
            assertTrue(assetFile.delete())
            rev2Snap.revision.id
        }

        click("document-$docId")
        click("page-$pageId")
        click("editor-page-count")
        click("editor-history")

        awaitTag("history-item-$rev2Id")
        click("history-item-$rev2Id")
        awaitTag("history-preview-failed")
        ui.onNodeWithTag("history-switch-confirm").assertIsNotEnabled()
        click("history-detail-close")

        // Background refresh triggered on preview failure now marks the broken revision unavailable and safely removable.
        awaitTag("history-unavailable-$rev2Id", useUnmergedTree = true)
        click("history-delete-$rev2Id")
        click("history-delete-confirm")
        awaitHistoryDeletion(rev2Id, rev1Id)
    }
}
