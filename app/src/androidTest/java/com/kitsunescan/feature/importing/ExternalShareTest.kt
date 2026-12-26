package com.kitsunescan.feature.importing

import android.app.Application
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import android.view.inspector.WindowInspector
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.feature.documents.DocumentsViewModel
import com.kitsunescan.engine.ai.BatchRestorationService
import com.kitsunescan.feature.editor.EditorViewModel
import com.kitsunescan.engine.renderer.Adjustment
import com.kitsunescan.engine.renderer.PageFilter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ExternalShareTest {
    @get:Rule val ui = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val uris = mutableSetOf<Uri>()
    private lateinit var source: ScanData
    private lateinit var oldDocuments: Set<String>
    private lateinit var vm: DocumentsViewModel
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before fun setup() = runBlocking {
        source = ScanData.get(context)
        oldDocuments = documentIds()
    }

    @After fun cleanup() {
        scenario?.close()
        uris.toList().forEach(::revoke)
        runBlocking {
            val added = documentIds() - oldDocuments
            if (added.isNotEmpty()) source.documents.deleteDocuments(added)
        }
    }

    private suspend fun documentIds() = source.documents.observeDocuments().first().map { it.id }.toSet()

    private fun publish(bytes: ByteArray, mime: String = "image/png", grant: Boolean = true): Uri {
        val payload = Bundle().apply {
            putByteArray("bytes", bytes)
            putString("mime", mime)
            putBoolean("grant", grant)
        }
        val reply = checkNotNull(context.contentResolver.call(ShareFixtureProvider.ROOT, "publish", null, payload))
        val uri = checkNotNull(reply.getParcelable("uri", Uri::class.java))
        uris.add(uri)
        if (grant) {
            assertEquals(android.content.pm.PackageManager.PERMISSION_GRANTED, context.checkUriPermission(
                uri, android.os.Process.myPid(), android.os.Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION
            ))
        }
        return uri
    }

    private fun revoke(uri: Uri) {
        context.contentResolver.call(ShareFixtureProvider.ROOT, "revoke", uri.toString(), null)
        uris.remove(uri)
    }

    private fun share(vararg items: Uri) = Intent(
        if (items.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE
    ).setClass(context, MainActivity::class.java).setType("image/*").apply {
        if (items.size == 1) putExtra(Intent.EXTRA_STREAM, items.single())
        else putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(items.toList()))
        clipData = ClipData.newRawUri("documents", items.first()).apply {
            items.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun launch(intent: Intent): ActivityScenario<MainActivity> =
        ActivityScenario.launch<MainActivity>(intent).also { opened ->
            scenario = opened
            opened.onActivity { vm = ViewModelProvider(it)[DocumentsViewModel::class.java] }
        }

    private fun deliver(intent: Intent) {
        checkNotNull(scenario).onActivity { it.startActivity(intent) }
    }

    private fun image(width: Int, color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, 120, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return try {
            ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally { bitmap.recycle() }
    }

    private fun pdf(): ByteArray {
        val pdf = PdfDocument()
        return try {
            for (index in 1..2) {
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(72, 144, index).create())
                pdf.finishPage(page)
            }
            ByteArrayOutputStream().use { pdf.writeTo(it); it.toByteArray() }
        } finally { pdf.close() }
    }

    private fun awaitTag(tag: String) {
        try {
            // singleTop delivery can temporarily detach all roots. Only a real matching node
            // completes this positive wait, even while MainActivity is being resumed.
            ui.waitUntil(30_000) {
                ui.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("Timed out waiting for $tag. Waiting requests: ${vm.externalImports.waiting.value}, " +
                "receipt error: ${vm.externalImports.notice.value}, selected: ${vm.selected.value}", e)
        }
    }

    private fun press(tag: String) {
        ui.waitUntil(30_000) {
            ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        ui.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick) { it() }
    }

    private fun back() {
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        ui.waitForIdle()
    }

    private fun dismissEditorHandwriting() {
        // These tests exercise import handoff. Target the focused sheet directly, as
        // in PostScanHandoffTest, so system overlays cannot consume our Back event.
        var activityRoot: android.view.View? = null
        checkNotNull(scenario).onActivity { activityRoot = it.window.decorView }
        ui.waitUntil(30_000) {
            ui.runOnUiThread {
                WindowInspector.getGlobalWindowViews().any {
                    it !== activityRoot && it.hasWindowFocus() && it.isShown
                }
            }
        }
        ui.runOnIdle {
            val sheet = WindowInspector.getGlobalWindowViews().single {
                it !== activityRoot && it.hasWindowFocus() && it.isShown
            }
            checkNotNull(sheet.findViewTreeOnBackPressedDispatcherOwner())
                .onBackPressedDispatcher.onBackPressed()
        }
        ui.waitUntil(30_000) {
            ui.onAllNodesWithTag("paper-mode").fetchSemanticsNodes().isEmpty()
        }
    }

    private fun awaitStaged() = ui.waitUntil(30_000) { vm.externalImports.ready.value.isNotEmpty() }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    @Test fun implicitShareStartsTheAppThroughTheExportedReceiver() {
        val uri = publish(image(77, Color.GRAY))
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        var opened: MainActivity? = null
        try {
            context.startActivity(share(uri).setComponent(null).setPackage(context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val main = checkNotNull(monitor.waitForActivityWithTimeout(15_000) as? MainActivity)
            opened = main
            instrumentation.runOnMainSync { vm = ViewModelProvider(main)[DocumentsViewModel::class.java] }
            awaitTag("paper-mode")
            assertEquals(1, runBlocking { (documentIds() - oldDocuments).size })
        } finally {
            instrumentation.removeMonitor(monitor)
            opened?.let { main -> instrumentation.runOnMainSync { main.finishAndRemoveTask() } }
            instrumentation.waitForIdleSync()
        }
    }

    @Test fun coldSharePreservesOrderAndBytesAndRecreationDoesNotReimport() {
        val bytes = listOf(image(71, Color.RED), image(83, Color.BLUE))
        val incoming = bytes.map { publish(it) }
        val opened = launch(share(*incoming.toTypedArray()))
        awaitTag("batch-scope-label")
        ui.onNodeWithTag("batch-scope-label").assertTextEquals(context.getString(R.string.batch_scope_selected, 2))
        val id = checkNotNull(vm.selected.value)
        incoming.forEach(::revoke)
        opened.recreate()
        awaitTag("batch-scope-label")
        back()
        opened.recreate()
        awaitTag("selection-close")
        ui.onNodeWithTag("batch-scope-label").assertDoesNotExist()
        runBlocking {
            val pages = source.documents.pages(id)
            assertEquals(listOf(id), (documentIds() - oldDocuments).toList())
            assertEquals(2, pages.size)
            for ((index, page) in pages.withIndex()) {
                assertEquals(listOf(71, 83)[index], source.documents.renderSnapshot(page.id).geometry.width)
                assertArrayEquals(sha(bytes[index]), source.assets.openVerified(page.sourceAssetId).use { sha(it.readBytes()) })
            }
        }
        assertTrue(File(context.filesDir, "external-imports").listFiles().orEmpty().isEmpty())
    }

    @Test fun newIntentsQueueBehindDirtyEditorAndAllowSharingSameFileAgain() {
        val uri = publish(image(70, Color.GRAY))
        val opened = launch(share(uri))
        awaitTag("paper-mode")
        val original = checkNotNull(vm.selected.value)
        dismissEditorHandwriting()
        lateinit var editor: EditorViewModel
        opened.onActivity { activity ->
            editor = ViewModelProvider(activity)["page-editor", EditorViewModel::class.java]
            editor.adjustment(Adjustment(
                filter = PageFilter.GRAYSCALE
            ))
        }
        ui.waitUntil(30_000) { editor.state.value.dirty && !editor.state.value.busy }
        deliver(share(uri))
        deliver(share(uri))
        ui.waitUntil(30_000) { vm.externalImports.ready.value.size == 2 }
        revoke(uri)
        opened.recreate()
        press("editor-back")
        awaitTag("editor-continue")
        assertEquals(original, vm.selected.value)
        assertEquals(setOf(original), runBlocking { documentIds() - oldDocuments })
        press("editor-discard")

        awaitTag("paper-mode")
        val second = checkNotNull(vm.selected.value)
        assertNotEquals(original, second)
        dismissEditorHandwriting()
        press("editor-back")
        awaitTag("paper-mode")
        val third = checkNotNull(vm.selected.value)
        assertNotEquals(second, third)
        assertEquals(setOf(original, second, third), runBlocking { documentIds() - oldDocuments })
    }

    @Test fun editorSettingsAndFilterPreserveShareOrderUntilTheDraftIsSaved() {
        val original = publish(image(75, Color.GRAY))
        val second = publish(image(77, Color.RED))
        val third = publish(image(79, Color.BLUE))
        launch(share(original))
        awaitTag("paper-mode")
        val firstId = checkNotNull(vm.selected.value)
        val firstPage = runBlocking { source.documents.pages(firstId).single().id }
        ui.onNodeWithTag("ai-open-settings").performScrollTo()
        press("ai-open-settings")
        awaitTag("settings-back")
        deliver(share(second))
        awaitStaged()
        assertEquals(firstId, vm.selected.value)

        press("settings-back")
        awaitTag("paper-mode")
        // Keep the draft open while the pending shares wait.
        dismissEditorHandwriting()
        press("editor-tab-2")
        press("filter-GRAYSCALE")
        ui.waitUntil(30_000) {
            ui.onAllNodes(hasTestTag("filter-GRAYSCALE") and isSelected()).fetchSemanticsNodes().isNotEmpty()
        }
        deliver(share(third))
        ui.waitUntil(30_000) { vm.externalImports.ready.value.size == 2 }
        revoke(second)
        revoke(third)
        assertEquals(firstId, vm.selected.value)
        assertEquals(setOf(firstId), runBlocking { documentIds() - oldDocuments })

        back()
        press("editor-back")
        awaitTag("editor-save")
        assertEquals(firstId, vm.selected.value)
        press("editor-save")
        for (width in listOf(77, 79)) {
            awaitTag("paper-mode")
            val importedId = checkNotNull(vm.selected.value)
            assertNotEquals(firstId, importedId)
            assertEquals(width, runBlocking {
                val page = source.documents.pages(importedId).single()
                source.documents.renderSnapshot(page.id).geometry.width
            })
            dismissEditorHandwriting()
            press("editor-back")
        }
        assertEquals(3, runBlocking { (documentIds() - oldDocuments).size })
        assertEquals(PageFilter.GRAYSCALE, runBlocking {
            Adjustment.parse(source.documents.renderSnapshot(firstPage).adjustment?.parametersJson).filter
        })
    }

    @Test fun backgroundViewPdfWaitsForSettingsThenUsesRememberedDpi() {
        val bytes = pdf()
        val uri = publish(bytes, "application/pdf")
        val preferences = com.kitsunescan.core.designsystem.UiPreferences(context)
        val previous = preferences.settings.pdfDpi
        preferences.update { it.copy(pdfDpi = 150) }
        try {
            val opened = launch(Intent.makeMainActivity(ComponentName(context, MainActivity::class.java)))
            press("settings-open")
            awaitTag("settings-back")
            ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME")
            ).use { it.readBytes() }
            ui.waitUntil(30_000) { opened.state == Lifecycle.State.CREATED }
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).setClass(context, ExternalShareActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
            ui.waitUntil(30_000) { opened.state == Lifecycle.State.RESUMED }
            awaitStaged()
            revoke(uri)
            assertEquals(oldDocuments, runBlocking { documentIds() })
            press("settings-back")
            awaitTag("batch-scope-label")
            runBlocking {
                val pages = source.documents.pages(checkNotNull(vm.selected.value))
                assertEquals(listOf(0, 1), pages.map { it.pdfPageIndex })
                val geometry = source.documents.renderSnapshot(pages.first().id).geometry
                assertEquals(150, geometry.width)
                assertEquals(50.8, checkNotNull(geometry.physicalHeightMm), 0.001)
                assertArrayEquals(sha(bytes), source.assets.openVerified(pages.first().sourceAssetId).use { sha(it.readBytes()) })
            }
        } finally {
            preferences.update { it.copy(pdfDpi = previous) }
        }
    }

    @Test fun cropAndOutputMustCloseBeforeQueuedImportCanNavigate() {
        val uri = publish(image(75, Color.GRAY))
        launch(share(uri))
        awaitTag("paper-mode")
        val first = checkNotNull(vm.selected.value)
        dismissEditorHandwriting()
        press("editor-tab-0")
        awaitTag("geometry-back")
        deliver(share(uri))
        awaitStaged()
        assertEquals(first, vm.selected.value)
        press("geometry-back")
        assertEquals(first, vm.selected.value)
        press("editor-back")
        awaitTag("paper-mode")
        val second = checkNotNull(vm.selected.value)
        assertNotEquals(first, second)
        dismissEditorHandwriting()
        press("editor-back")
        press("document-share")
        press("share-files")
        awaitTag("export-content")
        deliver(share(uri))
        awaitStaged()
        assertEquals(second, vm.selected.value)
        press("output-back")
        awaitTag("paper-mode")
        assertNotEquals(second, vm.selected.value)
    }

    @Test fun notificationWinsAtSafePointAndActiveBatchStillDisablesAi() {
        val first = publish(image(81, Color.GRAY))
        val second = publish(image(82, Color.GRAY))
        val existingModel = runBlocking { source.models.defaultModel() }
        val model = existingModel ?: runBlocking {
            source.models.importModel("strnet2-256.onnx") {
                instrumentation.context.assets.open("generated/strnet2-256.onnx")
            }
        }
        try {
            launch(share(first))
            awaitTag("paper-mode")
            val original = checkNotNull(vm.selected.value)
            dismissEditorHandwriting()
            val job = runBlocking { source.batch.createJob(original) }
            try {
                deliver(share(first, second))
                deliver(Intent(context, MainActivity::class.java)
                    .putExtra(BatchRestorationService.EXTRA_OPEN_JOB_ID, job.id))
                awaitStaged()
                ui.onNodeWithTag("batch-back").assertDoesNotExist()
                press("editor-back")
                awaitTag("batch-back")
                assertEquals(original, vm.selected.value)
                press("batch-back")
                awaitTag("batch-scope-label")
                ui.onNodeWithTag("batch-ai-start").assertIsNotEnabled()
                assertNotEquals(original, vm.selected.value)
            } finally {
                runBlocking { source.batch.cancelJob(job.id) }
            }
        } finally {
            if (existingModel == null) runBlocking { source.models.deleteModel(model.id) }
        }
    }

    @Test fun cleanupFailureDoesNotBlockFollowingSharesAndRetrySurvivesRecreation() {
        val opened = launch(Intent.makeMainActivity(ComponentName(context, MainActivity::class.java)))
        press("settings-open")
        awaitTag("settings-back")
        for (width in listOf(61, 62, 63)) deliver(share(publish(image(width, Color.BLUE))))
        ui.waitUntil(30_000) { vm.externalImports.ready.value.size == 3 }
        val (a, b, c) = vm.externalImports.ready.value
        val collision = File(a.directory.parentFile, a.directory.nameWithoutExtension + ".done")
        check(collision.mkdir())
        File(collision, "block-rename").writeText("non-empty")
        try {
            press("settings-back")
            for (request in listOf(a, b, c)) {
                ui.waitUntil(30_000) { vm.selected.value == request.id }
                awaitTag("paper-mode")
                dismissEditorHandwriting()
                press("editor-back")
                ui.waitUntil(30_000) { ui.onAllNodesWithTag("editor-back").fetchSemanticsNodes().isEmpty() ||
                    vm.selected.value != request.id }
            }
            assertEquals(listOf(a), vm.externalImports.paused.value)
            val before = runBlocking { source.documents.pages(a.id).single() }
            opened.recreate()
            awaitTag("retry-external-import")
            check(collision.deleteRecursively())
            press("retry-external-import")
            ui.waitUntil(30_000) { !vm.busy.value && vm.externalImports.waiting.value == 0 }
            assertEquals(c.id, vm.selected.value)
            ui.onNodeWithTag("paper-mode").assertDoesNotExist()
            runBlocking {
                assertEquals(setOf(a.id, b.id, c.id), documentIds() - oldDocuments)
                assertEquals(before, source.documents.pages(a.id).single())
                assertEquals(1, source.documents.pages(b.id).size)
                assertEquals(1, source.documents.pages(c.id).size)
            }
            assertFalse(a.directory.exists())
        } finally {
            collision.deleteRecursively()
        }
    }

    @Test fun committedMarkerFailureRetainsPagesAndHandsOffAfterRetry() {
        val opened = launch(Intent.makeMainActivity(ComponentName(context, MainActivity::class.java)))
        press("settings-open")
        awaitTag("settings-back")
        deliver(share(publish(image(64, Color.BLUE))))
        awaitStaged()
        val request = vm.externalImports.ready.value.single()
        val collision = File(request.directory, "committed")
        check(collision.mkdir())
        try {
            press("settings-back")
            ui.waitUntil(30_000) { !vm.busy.value && request in vm.externalImports.paused.value }
            val page = runBlocking { source.documents.pages(request.id).single() }
            assertNull(vm.selected.value)
            ui.onNodeWithTag("paper-mode").assertDoesNotExist()
            opened.recreate()
            awaitTag("retry-external-import")
            check(collision.delete())
            press("retry-external-import")
            awaitTag("paper-mode")
            assertEquals(request.id, vm.selected.value)
            dismissEditorHandwriting()
            ui.waitUntil(30_000) { !vm.busy.value && vm.externalImports.waiting.value == 0 }
            opened.recreate()
            awaitTag("editor-back")
            ui.onNodeWithTag("paper-mode").assertDoesNotExist()
            runBlocking {
                assertEquals(setOf(request.id), documentIds() - oldDocuments)
                assertEquals(page, source.documents.pages(request.id).single())
            }
            assertFalse(request.directory.exists())
        } finally {
            collision.deleteRecursively()
        }
    }

    @Test fun freshQueueAndViewModelRecoverCommittedSingleMultiAndPartialResults() = runBlocking {
        verifyRecoveredHandoff(inputCount = 1, stagedCount = 1)
        verifyRecoveredHandoff(inputCount = 2, stagedCount = 2)
        verifyRecoveredHandoff(inputCount = 2, stagedCount = 1)
    }

    @Test fun storedResultOmitsDeletedPagesAndDoesNotRestoreDeletedDocuments() = runBlocking {
        verifyRecoveredHandoff(inputCount = 2, stagedCount = 2, deleteCount = 1)
        verifyRecoveredHandoff(inputCount = 1, stagedCount = 1, deleteCount = 1)
    }

    private suspend fun verifyRecoveredHandoff(inputCount: Int, stagedCount: Int, deleteCount: Int = 0) {
        val root = File(context.cacheDir, "share-recovery-${UUID.randomUUID()}")
        val directory = File(root, "00000000000000000001_${UUID.randomUUID()}.ready")
        check(directory.mkdirs())
        val request = StagedImport(directory, "IMAGE", 200, inputCount)
        File(directory, "request").writeText("IMAGE\n200\n$inputCount")
        repeat(stagedCount) { index -> request.file(index).writeBytes(image(63 + index, Color.BLUE)) }
        val prior = documentIds()
        val committed = source.importer.importExternal(request, "Recovered share")
        assertEquals(stagedCount, committed.pageIds.size)
        assertEquals(inputCount == stagedCount, committed.complete)
        if (deleteCount > 0) {
            File(directory, "result").writeText(
                (listOf(committed.complete.toString()) + committed.pageIds).joinToString("\n")
            )
            File(directory, "committed").createNewFile()
            if (deleteCount == stagedCount) source.documents.deleteDocuments(setOf(request.id))
            else source.documents.deletePages(request.id, committed.pageIds.take(deleteCount).toSet())
        }
        val before = source.documents.pages(request.id)
        val app = context.applicationContext as Application
        val queue = ExternalImportQueue(app, root)
        val restored = withContext(Dispatchers.Main) { DocumentsViewModel(app, SavedStateHandle(), queue) }
        try {
            withTimeout(30_000) {
                restored.data.filterNotNull().first()
                restored.busy.first { !it }
                val ready = queue.ready.first { it.isNotEmpty() }.single()
                withContext(Dispatchers.Main) { restored.importExternal(ready) }
                if (committed.complete && before.isNotEmpty()) {
                    val handoff = restored.postScanHandoff.filterNotNull().first()
                    assertEquals(request.id, handoff.documentId)
                    assertEquals(before.map { it.id }, handoff.pageIds)
                    withContext(Dispatchers.Main) {
                        assertTrue(restored.consumePostScanHandoff(handoff))
                        assertFalse(restored.consumePostScanHandoff(handoff))
                    }
                }
                restored.busy.first { !it }
            }
            assertEquals(if (committed.complete) null else R.string.import_partial_failure, restored.message.value)
            assertNull(restored.postScanHandoff.value)
            assertEquals(request.id.takeIf { before.isNotEmpty() }, restored.selected.value)
            assertEquals(before, source.documents.pages(request.id))
            assertEquals(if (before.isEmpty()) prior else prior + request.id, documentIds())
            assertEquals(0, queue.waiting.value)
            assertFalse(directory.exists())
        } finally {
            restored.viewModelScope.cancel()
            root.deleteRecursively()
        }
    }

    @Test fun ungrantedAndMixedPayloadsFailWhileReadableImagesSurvivePartialFailure() {
        val good = publish(image(72, Color.BLACK))
        val bad = publish(image(73, Color.WHITE))
        val ungranted = publish(image(74, Color.RED), grant = false)
        revoke(bad)
        val pdf = publish(pdf(), "application/pdf")
        launch(share(good, pdf))
        val error = context.getString(R.string.external_import_failed)
        ui.waitUntil(30_000) { ui.onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(oldDocuments, runBlocking { documentIds() })
        deliver(share(good, bad, ungranted).apply { flags = 0 })
        awaitTag("document-ai")
        val pages = runBlocking { source.documents.pages(checkNotNull(vm.selected.value)) }
        assertEquals(1, pages.size)
        ui.onNodeWithTag("paper-mode").assertDoesNotExist()
    }
}
