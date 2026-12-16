package com.kitsunescan.feature

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.feature.documents.DocumentsViewModel
import com.kitsunescan.feature.editor.EditorPreviewStage
import com.kitsunescan.feature.editor.EditorViewModel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Exercise the real import/Room/UI pipeline at the activity-result callback boundary. */
@RunWith(AndroidJUnit4::class)
class PostScanHandoffTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private lateinit var vm: DocumentsViewModel
    private val docs = mutableSetOf<String>()
    private val files = mutableListOf<File>()

    private fun image(): Uri {
        val file = File.createTempFile("post-scan", ".png", context.cacheDir).also { files.add(it) }
        val bitmap = Bitmap.createBitmap(80, 120, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        try { file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
        return Uri.fromFile(file)
    }

    private fun pdf(pageCount: Int = 1): Uri {
        val file = File.createTempFile("post-scan", ".pdf", context.cacheDir).also { files.add(it) }
        val document = PdfDocument()
        try {
            for (index in 1..pageCount) {
                val page = document.startPage(PdfDocument.PageInfo.Builder(72, 96, index).create())
                page.canvas.drawColor(Color.WHITE)
                document.finishPage(page)
            }
            file.outputStream().use { document.writeTo(it) }
        } finally {
            document.close()
        }
        return Uri.fromFile(file)
    }

    private fun data() = runBlocking { ScanData.get(context) }

    private fun noModels() = runBlocking {
        val source = data()
        source.models.listModels().forEach { source.models.deleteModel(it.id) }
    }

    private fun import(
        target: String?, uris: List<Uri>, kind: String = "IMAGE", automatic: Boolean = true
    ): String {
        ui.activityRule.scenario.onActivity { activity ->
            vm = ViewModelProvider(activity)[DocumentsViewModel::class.java]
            vm.import(target, uris, kind, openHandwritingAfterImport = automatic)
        }
        ui.waitUntil(30_000) { !vm.busy.value && vm.selected.value != null }
        return checkNotNull(vm.selected.value).also { docs.add(it) }
    }

    private fun pages(id: String): List<String> = runBlocking { data().documents.pages(id).map { it.id } }

    private fun assertMode(label: Int) {
        awaitTag("paper-mode")
        ui.onNodeWithTag("paper-mode").performScrollTo().assertTextContains(context.getString(label))
    }

    private fun selectMode(name: String) {
        ui.onNodeWithTag("paper-mode").performScrollTo().performClick()
        ui.onNodeWithTag("paper-$name").performClick()
        // The selection is saved before the popup's exit animation releases Back.
        ui.waitUntil(10_000) {
            ui.onAllNodesWithTag("paper-$name").fetchSemanticsNodes().isEmpty()
        }
        inst.waitForIdleSync()
    }

    private fun awaitTag(tag: String) {
        ui.waitUntil(30_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun awaitEnabled(tag: String) {
        ui.waitUntil(30_000) {
            ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun back() {
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        ui.waitForIdle()
    }

    private fun assertBatchScope(count: Int) {
        awaitTag("batch-scope-label")
        ui.onNodeWithTag("batch-scope-label")
            .assertTextEquals(context.getString(R.string.batch_scope_selected, count))
        awaitTag("batch-ai-import-model")
        ui.onNodeWithTag("batch-ai-start").assertIsNotEnabled()
    }

    @After fun clean() {
        runBlocking {
            if (docs.isNotEmpty()) data().documents.deleteDocuments(docs)
            data().aiPreferences.setBinarizationEnabled(true)
        }
        files.forEach { it.delete() }
    }

    @Test fun automaticSingleAndBatchChoicesDoNotOverwriteManualMemory() {
        noModels()
        data().aiPreferences.setBinarizationEnabled(false)
        val doc = import(null, listOf(image()))
        assertMode(R.string.paper_none)
        selectMode("COLOR_ENHANCEMENT")
        ui.onNodeWithTag("paper-ink").performScrollTo().performClick()
        ui.activityRule.scenario.recreate()
        assertMode(R.string.paper_enhance)
        ui.onNodeWithTag("paper-ink").assertIsOn()
        assertFalse(data().aiPreferences.current.binarizationEnabled)
        back()
        awaitEnabled("editor-tab-3")
        ui.onNodeWithTag("editor-tab-3").performClick()
        assertMode(R.string.paper_none)
        ui.onNodeWithTag("paper-ink").assertIsOff()
        selectMode("GAUSSIAN_BINARY")
        ui.waitUntil(10_000) { data().aiPreferences.current.binarizationEnabled }
        selectMode("NONE")
        ui.waitUntil(10_000) { !data().aiPreferences.current.binarizationEnabled }
        back()
        awaitEnabled("editor-done")
        back()
        awaitEnabled("document-ai")

        import(doc, listOf(image(), image()))
        assertMode(R.string.paper_none)
        selectMode("AUTO")
        ui.activityRule.scenario.recreate()
        assertMode(R.string.paper_auto)
        back()
        awaitEnabled("document-ai")
        ui.onNodeWithTag("document-ai").performClick()
        assertMode(R.string.paper_none)
        selectMode("GAUSSIAN_BINARY")
        assertTrue(data().aiPreferences.current.binarizationEnabled)
        back()
        awaitEnabled("selection-close")
        ui.onNodeWithTag("selection-close").performClick()
        ui.onNodeWithTag("document-ai").performClick()
        assertMode(R.string.paper_binary)
    }

    @Test fun singleImportWaitsForSuccessfulPreviewBeforeConsumingAutomaticSheet() {
        noModels()
        data().aiPreferences.setBinarizationEnabled(false)
        lateinit var editor: EditorViewModel
        ui.activityRule.scenario.onActivity { activity ->
            editor = ViewModelProvider(activity)["page-editor", EditorViewModel::class.java]
            editor.beforePreview = { if (it == EditorPreviewStage.SNAPSHOT) error("Snapshot unavailable") }
        }
        import(null, listOf(image()))
        awaitEnabled("editor-preview-retry")
        assertNull(editor.state.value.initialHandwritingHandledSession)
        ui.onNodeWithTag("paper-mode").assertDoesNotExist()
        // Changing manual memory while waiting must not replace the pending NONE.
        data().aiPreferences.setBinarizationEnabled(true)
        ui.activityRule.scenario.recreate()
        awaitEnabled("editor-preview-retry")
        editor.beforePreview = { if (it == EditorPreviewStage.BITMAP) error("Bitmap unavailable") }
        ui.onNodeWithTag("editor-preview-retry").performClick()
        ui.waitUntil(30_000) {
            val state = editor.state.value
            !state.busy && state.previewFailed && state.snapshot != null
        }
        assertNull(editor.state.value.initialHandwritingHandledSession)
        editor.beforePreview = {}
        awaitEnabled("editor-preview-retry")
        ui.onNodeWithTag("editor-preview-retry").performClick()
        assertMode(R.string.paper_none)
        assertNotNull(editor.state.value.initialHandwritingHandledSession)
        assertTrue(data().aiPreferences.current.binarizationEnabled)
        back()
        awaitEnabled("editor-tab-3")
        ui.activityRule.scenario.recreate()
        awaitEnabled("editor-tab-3")
        ui.onNodeWithTag("paper-mode").assertDoesNotExist()
        ui.onNodeWithTag("editor-tab-3").performClick()
        assertMode(R.string.paper_binary)
    }

    @Test fun singleNewAndAppendOpenAiOnlyOncePerEditorSession() {
        noModels()
        val doc = import(null, listOf(image()))
        awaitEnabled("ai-import-model")
        ui.onNodeWithTag("ai-run").assertIsNotEnabled()
        back()
        awaitEnabled("editor-done")
        ui.onNodeWithTag("ai-import-model").assertDoesNotExist()
        ui.activityRule.scenario.recreate()
        awaitEnabled("editor-done")
        ui.onNodeWithTag("ai-import-model").assertDoesNotExist()
        back()
        awaitEnabled("page-" + pages(doc).single())

        import(doc, listOf(image()))
        awaitEnabled("ai-import-model")
        back()
        awaitEnabled("editor-previous")
        ui.onNodeWithTag("editor-previous").performClick()
        awaitEnabled("editor-next")
        ui.onNodeWithTag("ai-import-model").assertDoesNotExist()
        ui.onNodeWithTag("editor-next").performClick()
        awaitEnabled("editor-previous")
        ui.onNodeWithTag("ai-import-model").assertDoesNotExist()
        back()
        awaitEnabled("document-ai")
    }

    @Test fun automaticSingleChoiceSurvivesSettingsAndModelManagement() {
        noModels()
        data().aiPreferences.setBinarizationEnabled(true)
        val doc = import(null, listOf(image()))
        val page = pages(doc).single()
        assertMode(R.string.paper_binary)
        selectMode("NONE")
        assertMode(R.string.paper_none)

        for (entry in listOf("ai-open-settings", "ai-import-model")) {
            awaitEnabled(entry)
            ui.onNodeWithTag(entry).performScrollTo().performClick()
            awaitEnabled("settings-back")
            ui.onNodeWithTag("settings-back").performClick()
            assertMode(R.string.paper_none)
            assertTrue(data().aiPreferences.current.binarizationEnabled)
            ui.activityRule.scenario.onActivity { activity ->
                val editor = ViewModelProvider(activity)["page-editor", EditorViewModel::class.java]
                assertEquals(page, editor.state.value.snapshot?.page?.id)
            }
        }

        back()
        awaitEnabled("editor-done")
        ui.onNodeWithTag("paper-mode").assertDoesNotExist()
        ui.onNodeWithTag("editor-tab-3").performClick()
        assertMode(R.string.paper_binary)
    }

    @Test fun automaticBatchKeepsPageSelectionAndChoiceWhileModelListRefreshes() {
        noModels()
        data().aiPreferences.setBinarizationEnabled(true)
        val doc = import(null, listOf(image(), image()))
        assertBatchScope(2)
        assertMode(R.string.paper_binary)
        selectMode("NONE")
        ui.onNodeWithTag("batch-ai-open-settings").performScrollTo().performClick()
        awaitEnabled("settings-gaussian")
        ui.onNodeWithTag("settings-gaussian").performScrollTo().performClick()
        awaitEnabled("quality-window")
        ui.onNodeWithTag("settings-back").performClick()
        awaitEnabled("settings-paper-mode")
        ui.onNodeWithTag("settings-back").performClick()
        assertBatchScope(2)
        assertMode(R.string.paper_none)
        ui.onNodeWithTag("batch-ai-import-model").performScrollTo().performClick()
        awaitTag("models-empty")
        val model = runBlocking {
            data().models.importModel("strnet2-256.onnx") { inst.context.assets.open("generated/strnet2-256.onnx") }
        }
        try {
            awaitTag("model-card-${model.id}")
            ui.onNodeWithTag("settings-back").performClick()
            awaitTag("batch-ai-local-card")
            awaitEnabled("batch-ai-start")
            assertMode(R.string.paper_none)
            ui.onNodeWithTag("batch-scope-label").assertTextEquals(context.getString(R.string.batch_scope_selected, 2))
            assertTrue(data().aiPreferences.current.binarizationEnabled)
            assertEquals(2, pages(doc).size)
        } finally {
            runBlocking { data().models.deleteModel(model.id) }
        }
    }

    @Test fun dismissedInitialPanelDoesNotReplayWithFreshViewModelAndRestoredActivityState() {
        noModels()
        val doc = import(null, listOf(image()))
        val pageId = pages(doc).single()
        awaitEnabled("ai-import-model")
        back()
        awaitEnabled("editor-done")
        ui.onNodeWithTag("ai-import-model").assertDoesNotExist()

        // Recreate with saved activity state but without retained ViewModels. Unlike
        // recreate() alone, this approximates the process-death navigation boundary.
        val scenario = ui.activityRule.scenario
        lateinit var before: EditorViewModel
        scenario.onActivity { activity ->
            before = ViewModelProvider(activity)["page-editor", EditorViewModel::class.java]
        }
        scenario.recreateWithoutRetainedViewModels()
        awaitEnabled("editor-done")
        scenario.onActivity { activity ->
            val after = ViewModelProvider(activity)["page-editor", EditorViewModel::class.java]
            assertNotSame(before, after)
            assertEquals(pageId, after.state.value.snapshot?.page?.id)
        }
        ui.onNodeWithTag("ai-import-model").assertDoesNotExist()
        // The normal manual entry remains available after consuming the auto request.
        ui.onNodeWithTag("editor-tab-3").performClick()
        awaitEnabled("ai-import-model")
        back()
        awaitEnabled("editor-done")
        back()
        awaitEnabled("page-$pageId")
    }

    @Test fun singleAutoPanelShowsBatchConflictAndDisablesRealAiWithModelInstalled() {
        noModels()
        val source = data()
        val model = runBlocking {
            source.models.importModel("strnet2-256.onnx") {
                inst.context.assets.open("generated/strnet2-256.onnx")
            }
        }
        try {
            val doc = import(null, listOf(image()), automatic = false)
            awaitEnabled("document-ai")
            // A queued job is active without launching inference or a foreground service.
            val job = runBlocking { source.batch.createJob(doc) }
            try {
                import(doc, listOf(image()))
                awaitTag("ai-local-card")
                val conflict = context.getString(R.string.batch_active_conflict)
                ui.waitUntil(30_000) {
                    ui.onAllNodesWithText(conflict).fetchSemanticsNodes().isNotEmpty()
                }
                ui.onNodeWithText(conflict).assertExists()
                ui.onNodeWithTag("ai-run").assertIsNotEnabled()

                runBlocking { source.batch.cancelJob(job.id) }
                awaitEnabled("ai-run")
                ui.onNodeWithText(conflict).assertDoesNotExist()
                back()
                ui.waitUntil(30_000) {
                    ui.onAllNodesWithTag("paper-mode").fetchSemanticsNodes().isEmpty()
                }
                awaitEnabled("editor-done")
                back()
                awaitEnabled("document-ai")
            } finally {
                runBlocking {
                    source.batch.cancelJob(job.id)
                    source.batch.dismissJob(job.id)
                }
            }
        } finally {
            runBlocking { source.models.deleteModel(model.id) }
        }
    }

    @Test fun newMultiAndAppendSelectOnlyNewPagesAndKeepSelectionAfterDismissal() {
        noModels()
        val doc = import(null, listOf(image(), image()))
        assertBatchScope(2)
        back()
        awaitEnabled("document-ai")
        ui.onNodeWithText(context.resources.getQuantityString(R.plurals.selected_pages, 2, 2)).assertExists()
        ui.onNodeWithTag("selection-close").performClick()
        val old = pages(doc)

        import(doc, listOf(image(), image()))
        assertBatchScope(2)
        ui.activityRule.scenario.recreate()
        assertBatchScope(2)
        back()
        awaitEnabled("document-ai")
        ui.onNodeWithText(context.resources.getQuantityString(R.plurals.selected_pages, 2, 2)).assertExists()
        val added = pages(doc).filterNot { it in old }
        assertEquals(2, added.size)
        ui.onNodeWithTag("page-" + old.first()).performClick()
        ui.onNodeWithText(context.resources.getQuantityString(R.plurals.selected_pages, 3, 3)).assertExists()
        ui.onNodeWithTag("page-" + old.first()).performClick()
        ui.onNodeWithTag("document-ai").performClick()
        assertBatchScope(2)
        back()
        awaitEnabled("selection-close")
        ui.onNodeWithTag("selection-close").performClick()
        awaitEnabled("document-ai")
    }

    @Test fun ordinaryImageAndPdfUseRememberedBinarizationAndOnlyNewPages() {
        noModels()
        data().aiPreferences.setBinarizationEnabled(false)
        val doc = import(null, listOf(image()))
        assertMode(R.string.paper_none)
        selectMode("GAUSSIAN_BINARY")
        ui.activityRule.scenario.recreate()
        assertMode(R.string.paper_binary)
        assertFalse(data().aiPreferences.current.binarizationEnabled)
        back()
        back()
        awaitEnabled("document-ai")

        import(doc, listOf(pdf(2)), "PDF")
        assertBatchScope(2)
        assertMode(R.string.paper_none)
        assertEquals(3, pages(doc).size)
        back()
        awaitEnabled("selection-close")
        ui.onNodeWithTag("selection-close").performClick()
        awaitEnabled("document-ai")
    }

    @Test fun partialFailureKeepsSuccessfulPagesWithoutHandoff() {
        val doc = import(null, listOf(image()), automatic = false)
        awaitEnabled("document-ai")
        val absent = Uri.fromFile(File(context.cacheDir, "absent-post-scan-${java.util.UUID.randomUUID()}.png"))
        import(doc, listOf(image(), absent, image()))
        assertEquals(3, pages(doc).size)
        awaitEnabled("document-ai")
        ui.onNodeWithTag("batch-scope-label").assertDoesNotExist()
        ui.onNodeWithTag("editor-done").assertDoesNotExist()
        assertNull(vm.postScanHandoff.value)
    }
}

/** Preserves saved activity state while forcing a fresh ViewModel store. */
internal fun ActivityScenario<MainActivity>.recreateWithoutRetainedViewModels() {
    lateinit var original: MainActivity
    val clearStore = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityPostSaveInstanceState(activity: Activity, state: Bundle) {
            if (activity === original) original.viewModelStore.clear()
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
    onActivity { activity ->
        original = activity
        activity.application.registerActivityLifecycleCallbacks(clearStore)
    }
    try {
        recreate()
    } finally {
        original.application.unregisterActivityLifecycleCallbacks(clearStore)
    }
}
