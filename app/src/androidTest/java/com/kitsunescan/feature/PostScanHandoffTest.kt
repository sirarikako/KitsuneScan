package com.kitsunescan.feature

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.inspector.WindowInspector
import androidx.activity.BackEventCompat
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.R
import com.kitsunescan.core.data.BatchJobStatus
import com.kitsunescan.core.data.RestorationRow
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.ai.choice
import com.kitsunescan.feature.documents.DocumentsViewModel
import com.kitsunescan.feature.editor.EditorPreviewStage
import com.kitsunescan.feature.editor.EditorViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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

    private fun openProcessingSettings(entry: String) {
        val title = hasText(context.getString(R.string.settings_local_ai)) and
            hasAnyAncestor(hasTestTag("sheet-settings"))
        val body = hasTestTag("settings-gaussian")
        val samples = mutableListOf<Pair<Float, Float>>()
        ui.onNodeWithTag(entry).performScrollTo()
        ui.mainClock.autoAdvance = false
        try {
            ui.onNodeWithTag(entry).performClick()
            repeat(24) {
                ui.mainClock.advanceTimeByFrame()
                val heading = ui.onAllNodes(title).fetchSemanticsNodes().singleOrNull()
                val row = ui.onAllNodes(body).fetchSemanticsNodes().singleOrNull()
                if (heading != null && row != null) {
                    samples += heading.positionInRoot.y to row.positionInRoot.y
                }
            }
        } finally {
            ui.mainClock.autoAdvance = true
        }
        awaitEnabled("settings-gaussian")
        val titleY = ui.onNode(title).fetchSemanticsNode().positionInRoot.y
        val bodyY = ui.onNode(body).fetchSemanticsNode().positionInRoot.y
        assertTrue("Missing settings entry frames", samples.size >= 2)
        for ((heading, row) in samples) {
            assertEquals("Title moved vertically", titleY, heading, 1f)
            assertEquals("Settings row moved vertically", bodyY, row, 1f)
        }
        ui.runOnIdle {
            val decor = WindowInspector.getGlobalWindowViews().first { it.hasWindowFocus() }
            val params = decor.layoutParams as android.view.WindowManager.LayoutParams
            assertEquals(0, params.windowAnimations)
            val xy = IntArray(2)
            decor.getLocationOnScreen(xy)
            assertEquals(0, xy[1])
        }
    }

    private fun previewSheetSettings(edge: Int, cancel: Boolean) {
        if (android.os.Build.VERSION.SDK_INT < 29) {
            if (!cancel) back()
            return
        }
        val page = ui.onNodeWithTag("sheet-settings")
        val origin = page.fetchSemanticsNode().positionInRoot.x
        // Dispatch to the focused window, never to the activity underneath the sheet.
        val dispatcher = ui.runOnIdle {
            val decor = WindowInspector.getGlobalWindowViews().first { it.hasWindowFocus() }
            checkNotNull(decor.findViewTreeOnBackPressedDispatcherOwner()).onBackPressedDispatcher
        }
        val left = edge == BackEventCompat.EDGE_LEFT
        ui.runOnIdle { dispatcher.dispatchOnBackStarted(BackEventCompat(if (left) 0f else 900f, 120f, 0f, edge)) }
        ui.runOnIdle { dispatcher.dispatchOnBackProgressed(BackEventCompat(if (left) 180f else 720f, 120f, 0.5f, edge)) }
        val x = page.fetchSemanticsNode().positionInRoot.x
        assertTrue(if (left) x > origin else x < origin)
        ui.onNodeWithTag("paper-mode").assertExists()
        if (cancel) {
            ui.runOnIdle { dispatcher.dispatchOnBackCancelled() }
            assertEquals(origin, page.fetchSemanticsNode().positionInRoot.x, 1f)
            ui.onNodeWithTag("settings-back").assertIsDisplayed()
        } else {
            ui.runOnIdle { dispatcher.onBackPressed() }
            page.assertDoesNotExist()
        }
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
            if (entry == "ai-open-settings") openProcessingSettings(entry)
            else ui.onNodeWithTag(entry).performScrollTo().performClick()
            awaitEnabled("settings-back")
            previewSheetSettings(BackEventCompat.EDGE_LEFT, cancel = true)
            ui.onNodeWithTag("settings-back").performClick()
            ui.onNodeWithTag("sheet-settings").assertDoesNotExist()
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
        openProcessingSettings("batch-ai-open-settings")
        ui.onNodeWithTag("settings-gaussian").performScrollTo().performClick()
        awaitEnabled("quality-window")
        ui.onNodeWithTag("settings-back").performClick()
        awaitEnabled("settings-paper-mode")
        previewSheetSettings(BackEventCompat.EDGE_RIGHT, cancel = true)
        previewSheetSettings(BackEventCompat.EDGE_LEFT, cancel = false)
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

    @Test fun singleSettingsRoundTripWithInstalledModels() = installedModelRoundTrip(batch = false)

    @Test fun batchSettingsRoundTripWithInstalledModels() = installedModelRoundTrip(batch = true)

    private fun installedModelRoundTrip(batch: Boolean) {
        noModels()
        val source = data()
        source.aiPreferences.resetDefaults()
        source.aiPreferences.setBinarizationEnabled(true)
        val defaults = source.aiPreferences.current.choice
        val (original, replacement) = runBlocking {
            suspend fun install(tile: Int) = source.models.importModel("strnet2-$tile.onnx") {
                inst.context.assets.open("generated/strnet2-$tile.onnx")
            }
            install(512) to install(256)
        }

        fun click(tag: String) {
            awaitEnabled(tag)
            ui.onNodeWithTag(tag).performScrollTo().performClick()
        }
        fun up(parent: String) {
            ui.onNodeWithTag("settings-back").performClick()
            awaitTag(parent)
        }
        fun expectText(text: String) {
            ui.waitUntil(15_000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        }
        val prefix = if (batch) "batch-ai" else "ai"
        fun verifySheet(model: String, backend: Int) {
            awaitTag("$prefix-local-card")
            expectText(context.getString(R.string.ai_local_offline_summary, model))
            expectText(context.getString(R.string.ai_processing_summary, context.getString(backend)))
            if (batch) ui.onNodeWithTag("batch-scope-label")
                .assertTextEquals(context.getString(R.string.batch_scope_selected, 2))
        }
        fun verifyResult(row: RestorationRow) {
            assertEquals(replacement.id, row.modelId)
            assertEquals(replacement.sha256, row.modelSha256)
            assertEquals("CPU", row.actualBackend)
            // AUTO can also fall back to CPU. Check the request, not only the device outcome.
            val request = JSONObject(row.configJson).getJSONObject("requestedConfig")
            assertEquals("CPU", request.getString("backend"))
            val parameters = JSONObject(request.getString("serializedParameters"))
            assertEquals("NONE", parameters.getString("paperMode"))
            assertFalse(parameters.getBoolean("edgesEnabled"))
            assertTrue(parameters.getBoolean("inkEnabled"))
        }

        try {
            // A real append must process the two new pages only, not the entire document.
            val existing = if (batch) import(null, listOf(image()), automatic = false) else null
            val old = existing?.let { awaitEnabled("document-ai"); pages(it).single() }
            val doc = import(existing, List(if (batch) 2 else 1) { image() })
            val targets = pages(doc).filterNot { it == old }
            assertEquals(if (batch) 2 else 1, targets.size)
            verifySheet(original.displayName, R.string.ai_backend_auto)
            assertMode(R.string.paper_binary)
            selectMode("NONE")
            ui.onNodeWithTag("paper-edges").assertIsOn()
            ui.onNodeWithTag("paper-ink").assertIsOff()
            click("paper-edges")
            click("paper-ink")
            click("$prefix-open-settings")
            awaitTag("settings-engine")
            ui.onNodeWithTag("settings-handwriting-reset").performScrollTo()
            ui.onNodeWithTag("settings-engine").assertIsDisplayed()
            captureSettings("entry")
            click("settings-engine")
            click("settings-backend")
            click("choice-backend-CPU")
            ui.onNodeWithTag("choice-backend-CPU").assertIsSelected()
            up("settings-models")
            click("settings-models")
            click("model-detail-${replacement.id}")
            click("model-detail-set-default")
            ui.waitUntil(15_000) {
                runBlocking { source.models.defaultModel()?.id == replacement.id } &&
                    ui.onAllNodesWithTag("model-detail-set-default").fetchSemanticsNodes().isEmpty()
            }
            up("model-card-${replacement.id}")
            up("settings-diagnostics")
            click("settings-diagnostics")
            awaitEnabled("ai-release-session")
            back()
            awaitTag("settings-models")
            expectText(replacement.displayName)
            ui.onNodeWithTag("settings-backend").assertTextContains(context.getString(R.string.ai_backend_cpu))
            captureSettings("engine")
            back()
            awaitTag("settings-paper-mode")
            ui.onNodeWithTag("settings-engine").assertExists()
            up("paper-mode")
            verifySheet(replacement.displayName, R.string.ai_backend_cpu)
            assertMode(R.string.paper_none)
            ui.onNodeWithTag("paper-edges").assertIsOff()
            ui.onNodeWithTag("paper-ink").assertIsOn()
            assertEquals(defaults, source.aiPreferences.current.choice)
            captureSettings("returned")

            if (batch) {
                click("batch-ai-start")
                ui.waitUntil(60_000) { ui.onAllNodesWithTag("batch-close").fetchSemanticsNodes().isNotEmpty() }
                runBlocking {
                    val job = source.batch.observeJobs().first().single { it.documentId == doc }
                    assertEquals(BatchJobStatus.COMPLETED, job.status)
                    assertEquals(targets, source.batch.getItems(job.id).map { it.pageId })
                    assertNull(source.documents.renderSnapshot(checkNotNull(old)).restoration)
                }
                ui.onNodeWithTag("batch-close").performClick()
                awaitEnabled("document-ai")
            } else {
                click("ai-run")
                awaitEnabled("mock-apply")
                ui.onNodeWithTag("mock-apply").performClick()
                awaitEnabled("page-${targets.single()}")
                ui.onNodeWithTag("editor-done").assertDoesNotExist()
            }
            for (id in targets) {
                verifyResult(checkNotNull(runBlocking { source.documents.renderSnapshot(id).restoration }))
            }
        } finally {
            runBlocking {
                for (job in source.batch.observeJobs().first().filter { it.documentId in docs }) {
                    source.batch.cancelJob(job.id)
                    source.batch.dismissJob(job.id)
                }
                source.models.deleteModel(replacement.id)
                source.models.deleteModel(original.id)
                source.aiPreferences.resetDefaults()
            }
        }
    }

    private fun captureSettings(name: String) {
        if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") != "true") return
        ui.awaitScreenshotFrames(name)
        val image = checkNotNull(inst.uiAutomation.takeScreenshot())
        try {
            val file = File(context.cacheDir, "comparison-screenshots/$name.png")
            file.parentFile?.mkdirs()
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            image.recycle()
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
