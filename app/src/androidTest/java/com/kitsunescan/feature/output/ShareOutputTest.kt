package com.kitsunescan.feature.output

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.view.inspector.WindowInspector
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.MediaStore.Images.Media
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.intent.IntentCallback
import androidx.test.runner.intent.IntentMonitorRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.R
import com.kitsunescan.core.data.RestorationRow
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.core.designsystem.UiPreferences
import com.kitsunescan.engine.output.LayoutRules
import com.kitsunescan.engine.output.PrintMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShareOutputTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val captured = CopyOnWriteArrayList<Intent>()
    private var chooser: Instrumentation.ActivityMonitor? = null
    private val callback = IntentCallback { if (it.action == Intent.ACTION_CHOOSER) captured += it }
    private val ids = mutableListOf<String>()
    private val albumNames = mutableListOf<String>()
    private val images = Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val data get() = runBlocking { ScanData.get(context) }

    private fun watchChooser() {
        IntentMonitorRegistry.getInstance().addIntentCallback(callback)
        chooser = instrumentation.addMonitor(IntentFilter(Intent.ACTION_CHOOSER),
            Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true)
    }

    @After fun cleanup() {
        chooser?.let {
            IntentMonitorRegistry.getInstance().removeIntentCallback(callback)
            instrumentation.removeMonitor(it)
        }
        runBlocking {
            if (ids.isNotEmpty()) data.documents.deleteDocuments(ids.toSet())
        }
        for (name in albumNames) albumEntries(name).forEach { context.contentResolver.delete(it.uri, null, null) }
    }

    private fun png(): ByteArray {
        val bitmap = Bitmap.createBitmap(80, 120, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.LTGRAY)
        return try {
            ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally { bitmap.recycle() }
    }

    private fun seed(name: String, count: Int): Pair<String, List<String>> = runBlocking {
        val source = data
        val document = source.documents.createDocument(name)
        ids += document.id
        val png = png()
        repeat(count) { source.importer.import(document.id, "IMAGE") { ByteArrayInputStream(png) } }
        document.id to source.documents.observePages(document.id).first().map { it.id }
    }

    private fun await(tag: String) {
        try {
            ui.waitUntil(20_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError("Timed out waiting for $tag\n" + ui.onAllNodes(isRoot()).printToString(), error)
        }
    }

    private fun click(tag: String) {
        try {
            ui.waitUntil(20_000) { ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            val node = ui.onNodeWithTag(tag)
            if (tag in listOf("share-pdf", "share-images", "share-gallery", "share-files")) node.performScrollTo()
            node.performSemanticsAction(SemanticsActions.OnClick) { it() }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError("Timed out waiting for $tag\n" + ui.onAllNodes(isRoot()).printToString(), error)
        }
    }

    private fun awaitSheetClosed() {
        ui.waitUntil(20_000) { ui.onAllNodesWithTag("share-sheet").fetchSemanticsNodes().isEmpty() }
    }

    private fun select(tag: String) = ui.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnLongClick)

    private fun takeShare(expectedCount: Int, mime: String): List<Uri> {
        ui.waitUntil(20_000) { captured.isNotEmpty() }
        val intent = checkNotNull(captured.removeAt(0).getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(mime, intent.type)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val streams = if (expectedCount == 1) {
            assertEquals(Intent.ACTION_SEND, intent.action)
            listOf(checkNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)))
        } else {
            assertEquals(Intent.ACTION_SEND_MULTIPLE, intent.action)
            checkNotNull(intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java))
        }
        assertEquals(expectedCount, streams.size)
        val clip = checkNotNull(intent.clipData)
        assertEquals(streams, (0 until clip.itemCount).map { clip.getItemAt(it).uri })
        streams.forEach { assertEquals(context.packageName + ".camera", it.authority) }
        awaitSheetClosed()
        return streams
    }

    @Test fun sharesCommittedPngAndPdfWithOrderedUrisAndPerDocumentFilenames() {
        val suffix = UUID.randomUUID().toString().take(8)
        val alpha = "Alpha-$suffix"
        val beta = "Beta-$suffix"
        val preferences = UiPreferences(context)
        val priorSort = preferences.settings.homeSortByName
        val prefs = data.outputPreferences
        val priorPreset = prefs.defaultPreset()
        prefs.setDefaultPreset(null)
        preferences.update { it.copy(homeSortByName = true) }
        try {
            ui.activityRule.scenario.recreate()
            val (a, pages) = seed(alpha, 2)
            val (b, _) = seed(beta, 1)
            watchChooser()

            click("document-$a")
            await("page-${pages.last()}")
            select("page-${pages.last()}")
            click("document-share")
            click("share-images")
            assertEquals("${alpha}_002.png", takeShare(1, "image/png").single().lastPathSegment)

            click("selection-close")
            click("document-share")
            click("share-pdf")
            assertEquals("$alpha.pdf", takeShare(1, "application/pdf").single().lastPathSegment)

            click("document-share")
            click("share-images")
            assertEquals(listOf("${alpha}_001.png", "${alpha}_002.png"),
                takeShare(2, "image/png").map { it.lastPathSegment })

            click("document-back")
            await("document-$b")
            select("document-$b")
            click("document-$a")
            click("home-selection-share")
            click("share-images")
            assertEquals(listOf("${alpha}_001.png", "${alpha}_002.png", "${beta}_001.png"),
                takeShare(3, "image/png").map { it.lastPathSegment })
            click("home-selection-share")
            ui.onNodeWithTag("share-pdf").performScrollTo().assertIsEnabled()
            click("share-pdf")
            val pdf = takeShare(1, "application/pdf").single()
            assertEquals("KitsuneScan.pdf", pdf.lastPathSegment)
            val descriptor = checkNotNull(context.contentResolver.openFileDescriptor(pdf, "r"))
            android.graphics.pdf.PdfRenderer(descriptor).use { assertEquals(3, it.pageCount) }
        } finally {
            prefs.setDefaultPreset(priorPreset)
            preferences.update { it.copy(homeSortByName = priorSort) }
        }
    }

    @Test fun emptyDocumentsAreExcludedFromSharingAndSaveToFiles() {
        val (empty, _) = seed("Empty", 0)
        val (full, _) = seed("Included", 2)
        click("card-menu-$empty")
        ui.onNodeWithTag("card-share").assertIsNotEnabled()
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        select("document-$empty")
        click("home-selection-share")
        await("share-empty-notice")
        ui.onNodeWithTag("share-empty-notice").assertTextEquals(context.getString(R.string.share_no_pages))
        for (tag in listOf("share-pdf", "share-images", "share-gallery", "share-files")) {
            ui.onNodeWithTag(tag).assertIsNotEnabled()
        }
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        awaitSheetClosed()
        click("document-$full")
        click("home-selection-share")
        await("share-empty-notice")
        ui.onNodeWithTag("share-empty-notice").assertTextEquals(context.getString(R.string.share_skipped_empty))
        click("share-files")
        await("export-content")
        ui.waitUntil(20_000) {
            ui.onAllNodesWithText(context.getString(R.string.output_scope, 2)).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithTag("output-filename").assertTextContains("Included")
    }

    @Test fun mockCommittedResultDisablesEveryOption() {
        val (doc, pages) = seed("Mock", 2)
        runBlocking {
            val source = data
            val snapshot = source.documents.renderSnapshot(pages.last())
            val draft = source.documents.beginDraft(snapshot.page.id)
            val output = source.assets.ingest("RESTORATION") { ByteArrayInputStream(png()) }
            val candidate = RestorationRow(UUID.randomUUID().toString(), snapshot.geometry.id,
                snapshot.page.sourceAssetId, output.id, "mock", "1", "mock", "{}", "MOCK",
                snapshot.geometry.width, snapshot.geometry.height, true)
            val applied = source.documents.applyRestorationCandidate(draft, draft.workingRevisionId, candidate)
            source.documents.commitDraft(applied.pageId, applied.token, applied.generation)
        }
        click("document-$doc")
        click("document-share")
        await("share-error")
        ui.onNodeWithTag("share-error").performScrollTo().assertTextEquals(context.getString(R.string.output_mock_error))
        for (tag in listOf("share-pdf", "share-images", "share-gallery", "share-files")) {
            ui.onNodeWithTag(tag).assertIsNotEnabled()
        }
    }

    private fun withInvalidDefault(block: () -> Unit) {
        val prefs = data.outputPreferences
        val prior = prefs.defaultPreset()
        val name = "1:1-" + UUID.randomUUID()
        prefs.savePreset(name, LayoutRules(mode = PrintMode.ORIGINAL_SIZE))
        prefs.setDefaultPreset(name)
        try { block() } finally {
            prefs.deletePreset(name)
            prefs.setDefaultPreset(prior)
        }
    }

    @Test fun strictPdfErrorStaysOnSheetWithoutOpeningChooser() = withInvalidDefault {
        val (doc, _) = seed("Unknown dimensions", 1)
        watchChooser()
        click("document-$doc")
        click("document-share")
        click("share-pdf")
        await("share-error")
        ui.onNodeWithTag("share-error").performScrollTo().assertTextEquals(context.getString(R.string.output_unknown_error))
        ui.onNodeWithTag("share-files").assertIsEnabled()
        assertTrue(captured.isEmpty())
    }

    private data class AlbumEntry(val uri: Uri, val name: String, val mime: String, val pending: Int)

    private fun albumEntries(prefix: String): List<AlbumEntry> {
        val args = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${Media.RELATIVE_PATH} = ? AND ${Media.DISPLAY_NAME} LIKE ?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("Pictures/KitsuneScan/", "$prefix%"))
        }
        val cols = arrayOf(Media._ID, Media.DISPLAY_NAME, Media.MIME_TYPE, Media.IS_PENDING)
        return checkNotNull(context.contentResolver.query(images, cols, args, null)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(AlbumEntry(ContentUris.withAppendedId(images, cursor.getLong(0)),
                    cursor.getString(1), cursor.getString(2), cursor.getInt(3)))
            }
        }
    }

    @Test fun gallerySavesEveryPageAsPublishedPng() {
        val name = "Gallery-" + UUID.randomUUID().toString().take(8)
        albumNames += name
        val (doc, pages) = seed(name, 2)
        click("document-$doc")
        await("page-${pages.last()}")
        click("document-share")
        await("share-sheet")
        click("share-gallery")
        awaitSheetClosed()
        val message = context.resources.getQuantityString(R.plurals.share_gallery_saved, 2, 2)
        ui.waitUntil(10_000) { ui.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
        val records = albumEntries(name).sortedBy { it.name }
        assertEquals(listOf("${name}_001.png", "${name}_002.png"), records.map { it.name })
        records.forEach {
            assertEquals("image/png", it.mime)
            assertEquals(0, it.pending)
        }
    }

    @Test fun galleryCancellationRemovesTheHalfWrittenRowButKeepsEarlierPages() = runBlocking {
        val name = "Cancelled-" + UUID.randomUUID().toString().take(8)
        albumNames += name
        val second = CompletableDeferred<Unit>()
        val writer = launch(Dispatchers.IO) {
            GalleryWriter(context).save(2) { batch ->
                batch.publish("${name}_001.png") { it.write(png()) }
                batch.publish("${name}_002.png") {
                    it.write(byteArrayOf(1, 2, 3))
                    second.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        withTimeout(20_000) { second.await() }
        try {
            assertEquals(1, albumEntries("KitsuneScan-pending-").count { it.pending == 1 })
        } finally {
            writer.cancelAndJoin()
        }
        assertEquals(emptyList<AlbumEntry>(), albumEntries("KitsuneScan-pending-"))
        assertEquals(listOf("${name}_001.png"), albumEntries(name).map { it.name })
    }

    @Test fun galleryRecoveryRemovesAnInterruptedPendingInsertBeforeUriIsRecorded() = runBlocking {
        val marker = "KitsuneScan-pending-${UUID.randomUUID()}.png"
        albumNames += marker
        withContext(Dispatchers.IO) {
            val journal = context.getSharedPreferences("gallery_output", android.content.Context.MODE_PRIVATE)
            check(journal.edit().putInt("total", 3).putInt("saved", 1).putString("pending", marker).commit())
            checkNotNull(context.contentResolver.insert(images, ContentValues().apply {
                put(Media.DISPLAY_NAME, marker)
                put(Media.MIME_TYPE, "image/png")
                put(Media.RELATIVE_PATH, "Pictures/KitsuneScan")
                put(Media.IS_PENDING, 1)
            }))
            assertEquals(GalleryWriter.Interrupted(1, 3), GalleryWriter(context).recover())
            assertEquals(emptyList<AlbumEntry>(), albumEntries(marker))
        }
    }

    @Test fun recoveryClosesRestoredGallerySheetAndRetainsPartialCountUntilAcknowledged() = runBlocking {
        val journal = context.getSharedPreferences("gallery_output", android.content.Context.MODE_PRIVATE)
        check(journal.edit().putInt("total", 3).putInt("saved", 1).commit())
        val handle = SavedStateHandle(mapOf("shareRunning" to true))
        val controller = ShareController(context, this, handle)
        val notice = withTimeout(10_000) { checkNotNull(controller.notice.first { it != null }) }
        assertTrue(controller.state.value.close)
        assertEquals(1, notice.saved)
        assertEquals(3, notice.total)
        assertEquals(R.string.output_cancelled, notice.error?.label)
        controller.reset()
        assertSame(notice, controller.notice.value)
        controller.acknowledgeNotice(notice)
        assertNull(controller.notice.value)
    }

    private var lastCapture: File? = null

    private fun capture(name: String, visibleTag: String) {
        if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") != "true") return
        ui.waitUntil(20_000) { ui.onNodeWithTag(visibleTag).isDisplayed() }
        ui.waitForIdle()
        // Compose semantics can precede the frame seen by UiAutomation. Include
        // dialog windows so this also waits for the share sheet's own surface.
        val committed = ui.runOnIdle {
            val roots = WindowInspector.getGlobalWindowViews().filter { it.isShown && it.isHardwareAccelerated }
            check(roots.isNotEmpty())
            CountDownLatch(roots.size).also { latch ->
                for (root in roots) {
                    root.viewTreeObserver.registerFrameCommitCallback { latch.countDown() }
                    root.invalidate()
                }
            }
        }
        check(committed.await(5, TimeUnit.SECONDS)) { "No committed frame for $name" }
        val previous = lastCapture?.let { checkNotNull(BitmapFactory.decodeFile(it.path)) }
        try {
            val folder = File(context.cacheDir, "comparison-screenshots").apply { mkdirs() }
            val file = File(folder, "$name.png")
            ui.waitUntil(5_000) {
                val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    if (previous != null && bitmap.sameAs(previous)) false else {
                        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                        true
                    }
                } finally { bitmap.recycle() }
            }
            lastCapture = file
        } finally { previous?.recycle() }
    }

    @Test fun shareAndSelectionScreenshots() = withInvalidDefault {
        val (doc, pages) = seed("Geometry notes", 3)
        seed("Field notes", 2)
        await("document-$doc")
        capture("s01-home", "document-$doc")
        select("document-$doc")
        await("home-selection-share")
        capture("s01-selection", "home-selection-share")
        click("selection-close")
        click("document-$doc")
        await("page-${pages.first()}")
        val full = context.getString(R.string.document_add_pages)
        val compact = context.getString(R.string.document_add_compact)
        val label = ui.onNode((hasText(full) or hasText(compact)) and hasAnyAncestor(hasTestTag("document-add")),
            useUnmergedTree = true)
        label.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { getLayout ->
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            assertTrue(getLayout(layouts))
            val layout = layouts.single()
            val text = layout.layoutInput.text.text
            val detail = "Label '$text', size ${layout.size}, lines ${layout.lineCount}, " +
                "width overflow=${layout.didOverflowWidth}, height overflow=${layout.didOverflowHeight}"
            assertEquals(detail, 1, layout.lineCount)
            assertEquals(detail, text.length, layout.getLineEnd(0, visibleEnd = true))
            assertFalse(detail, layout.isLineEllipsized(0))
            assertTrue(detail, layout.getLineLeft(0) >= -1f && layout.getLineRight(0) <= layout.size.width + 1f)
            assertTrue(detail, layout.getLineBottom(0) <= layout.size.height + 1f)
        }
        if (ui.onAllNodesWithText(compact).fetchSemanticsNodes().isNotEmpty()) {
            ui.onNodeWithTag("document-add").assertContentDescriptionEquals(full)
        }
        capture("s04-document", "document-add")
        select("page-${pages.first()}")
        await("selection-delete")
        capture("s04-selection", "selection-delete")
        click("document-share")
        ui.waitUntil(20_000) { ui.onAllNodes(hasTestTag("share-pdf") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        capture("s37-share", "share-pdf")
        click("share-pdf")
        await("share-error")
        ui.onNodeWithTag("share-error").performScrollTo()
        capture("s37-error", "share-error")
        runBlocking {
            val locked = CompletableDeferred<Unit>()
            val holder = launch(Dispatchers.IO) {
                GalleryWriter(context).save(1) {
                    locked.complete(Unit)
                    awaitCancellation()
                }
            }
            withTimeout(20_000) { locked.await() }
            try {
                ui.onNodeWithTag("share-gallery").performScrollTo()
                click("share-gallery")
                await("share-progress")
                ui.onNodeWithTag("share-progress").performScrollTo()
                capture("s37-progress", "share-progress")
                ui.activityRule.scenario.recreate()
                await("share-progress")
                ui.onNodeWithTag("share-cancel").performScrollTo().performClick()
                awaitSheetClosed()
            } finally { holder.cancelAndJoin() }
        }
        // The selected range survives cancellation and returns to the same document.
        ui.onNodeWithTag("selection-close").assertIsDisplayed()
    }
}
