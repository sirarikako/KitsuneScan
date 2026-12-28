package com.kitsunescan.core.data

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.feature.importing.ImportCoordinator
import com.kitsunescan.feature.importing.StagedImport
import com.kitsunescan.engine.renderer.Adjustment
import com.kitsunescan.engine.renderer.PageFilter
import com.kitsunescan.engine.renderer.PageRenderer
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ImportCoordinatorTest {
    private lateinit var db: ScanDatabase
    private lateinit var root: File
    private lateinit var store: AssetStore
    private lateinit var repo: DocumentRepository
    private lateinit var importer: ImportCoordinator

    @Before fun setup() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, ScanDatabase::class.java).build()
        root = File(context.cacheDir, "import-" + UUID.randomUUID())
        store = AssetStore(db, root)
        repo = DocumentRepository(db)
        importer = ImportCoordinator(db, store, repo)
    }
    @After fun cleanup() { db.close(); root.deleteRecursively() }

    private fun imageBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            bitmap.recycle()
            it.toByteArray()
        }
    }
    private fun pdfBytes(width: Int = 360, height: Int = 720): ByteArray {
        val pdf = PdfDocument()
        try {
            for (i in 1..2) {
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(width, height, i).create())
                page.canvas.drawColor(Color.RED)
                pdf.finishPage(page)
            }
            return ByteArrayOutputStream().use { pdf.writeTo(it); it.toByteArray() }
        } finally { pdf.close() }
    }

    private suspend fun assertOriginal(pageId: String) {
        assertNull(repo.current(pageId).adjustmentId)
        val snapshot = repo.renderSnapshot(pageId)
        assertEquals(PageFilter.ORIGINAL, Adjustment.parse(snapshot.adjustment?.parametersJson).filter)
    }

    private suspend fun saveFilter(pageId: String, filter: PageFilter): EditRevisionRow {
        val adjustment = AdjustmentRow(UUID.randomUUID().toString(), pageId,
            Adjustment(brightness = 20, filter = filter).json())
        val draft = repo.saveEditorChange(repo.beginDraft(pageId), null, adjustment)
        return repo.commitDraft(pageId, draft.token, draft.generation)
    }

    @Test fun appendingImagesAndPdfPagesStartsCleanAndPreservesExistingEdits() = runBlocking {
        val doc = repo.createDocument("append")
        val existing = importer.import(doc.id, "IMAGE") { ByteArrayInputStream(imageBytes()) }.single()
        val history = saveFilter(existing, PageFilter.GRAYSCALE)
        val current = saveFilter(existing, PageFilter.BLACK_WHITE)

        val image = importer.import(doc.id, "IMAGE") { ByteArrayInputStream(imageBytes()) }.single()
        val pdf = importer.import(doc.id, "PDF") { ByteArrayInputStream(pdfBytes()) }
        assertEquals(2, pdf.size)
        assertOriginal(image)
        pdf.forEach { assertOriginal(it) }
        assertEquals(current, repo.current(existing))
        assertEquals(Adjustment(brightness = 20, filter = PageFilter.BLACK_WHITE),
            Adjustment.parse(repo.renderSnapshot(existing).adjustment?.parametersJson))
        assertNull(db.documents().revision(history.id))
        assertNull(db.documents().adjustment(checkNotNull(history.adjustmentId)))
        assertEquals(listOf(current), db.documents().revisions(existing))
    }

    @Test fun imageIsLinkedAndDocumentFinished() = runBlocking {
        val doc = repo.createDocument("image")
        importer.import(doc.id, "IMAGE") { ByteArrayInputStream(imageBytes()) }
        val page = repo.observePages(doc.id).first().single()
        assertFalse(repo.observeDocuments().first().single().draft)
        assertEquals(100, db.documents().geometry(repo.current(page.id).geometryId)?.width)
        assertTrue(db.imports().pending().isEmpty())
    }

    @Test fun highDpiPdfKeepsOriginalAndMillimetresAcrossFilteredRender() = runBlocking {
        val original = pdfBytes(720, 960)
        val doc = repo.createDocument("high dpi")
        val id = importer.import(doc.id, "PDF", 600) { ByteArrayInputStream(original) }.first()
        saveFilter(id, PageFilter.GRAYSCALE)
        val snapshot = repo.renderSnapshot(id)
        val g = snapshot.geometry
        assertEquals(3000 to 4000, g.width to g.height)
        assertEquals(254.0, checkNotNull(g.physicalWidthMm), 0.001)
        assertEquals(960 * 25.4 / 72, checkNotNull(g.physicalHeightMm), 0.001)
        val bitmap = PageRenderer(store).render(snapshot, RenderSpec())
        try {
            assertEquals(g.width to g.height, bitmap.width to bitmap.height)
            val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
            assertEquals(Color.red(pixel), Color.green(pixel))
            assertEquals(Color.red(pixel), Color.blue(pixel))
            assertTrue(Color.red(pixel) in 1..254)
        } finally { bitmap.recycle() }
        assertArrayEquals(original, store.verifiedFile(snapshot.page.sourceAssetId).readBytes())
    }

    @Test fun legacyGeometryCanAcceptWorkingSizeResultWithoutRewritingHistory() = runBlocking {
        val doc = repo.createDocument("legacy")
        val id = importer.import(doc.id, "IMAGE") { ByteArrayInputStream(imageBytes()) }.single()
        val base = repo.renderSnapshot(id)
        val legacy = base.geometry.copy(id = UUID.randomUUID().toString(), width = 4032, height = 3024)
        db.documents().insertGeometry(legacy)
        val draft = repo.beginDraft(id)
        val saved = repo.saveDraft(id, draft.token, draft.generation, legacy.id)
        val snapshot = repo.renderSnapshot(id, saved.workingRevisionId)
        assertEquals(4000 to 3000, snapshot.geometry.width to snapshot.geometry.height)
        assertEquals(legacy, db.documents().geometry(legacy.id))
        val output = store.ingest("RESTORATION") { ByteArrayInputStream(imageBytes()) }
        repo.addRestoration(RestorationRow("legacy-result", legacy.id, base.page.sourceAssetId, output.id,
            "test", "1", "hash", "{}", "CPU", 4000, 3000, true))
    }

    @Test fun pdfUsesSharedAssetAndPhysicalDimensions() = runBlocking {
        val doc = repo.createDocument("pdf")
        importer.import(doc.id, "PDF", 300) { ByteArrayInputStream(pdfBytes()) }
        val pages = repo.observePages(doc.id).first()
        assertEquals(2, pages.size)
        assertEquals(pages[0].sourceAssetId, pages[1].sourceAssetId)
        assertEquals(listOf(0, 1), pages.map { it.pdfPageIndex })
        val geometry = checkNotNull(db.documents().geometry(repo.current(pages[0].id).geometryId))
        assertEquals(1500, geometry.width)
        assertEquals(127.0, checkNotNull(geometry.physicalWidthMm), 0.001)
        assertEquals("PDF", geometry.physicalSource)
        val preview = importer.thumbnail(pages[0].sourceAssetId, 0)
        assertEquals(512, preview.height)
        preview.recycle()
    }

    @Test fun readyAssetRecoveredExactlyOnce() = runBlocking {
        val doc = repo.createDocument("interrupted")
        val asset = store.ingestForDocument("IMAGE", doc.id, 300) { ByteArrayInputStream(imageBytes()) }
        assertNotNull(db.imports().get(asset.id))
        importer.recoverPending()
        importer.recoverPending()
        assertOriginal(repo.pages(doc.id).single().id)
        assertNull(db.imports().get(asset.id))
    }

    @Test fun stagedRequestResumesCommittedReadyAndInterruptedResourcesWithoutRepeatingPages() = runBlocking {
        val id = UUID.randomUUID().toString()
        val staged = File(root, "000_$id.ready").apply { check(mkdirs()) }
        val request = StagedImport(staged, "IMAGE", 300, 3)
        val bytes = imageBytes()
        for (index in 0..2) request.file(index).writeBytes(bytes)
        fun assetId(index: Int) = UUID.nameUUIDFromBytes("$id:$index".toByteArray()).toString()
        repo.createDocument("external", id)

        // First asset and its pages were committed before the request was consumed.
        store.ingestForDocument("IMAGE", id, 300, assetId(0)) { ByteArrayInputStream(bytes) }
        importer.recoverPending()
        val firstPage = repo.pages(id).single()
        assertOriginal(firstPage.id)
        val edited = saveFilter(firstPage.id, PageFilter.ENHANCE)
        // Next asset was published but page linking had not committed.
        store.ingestForDocument("IMAGE", id, 300, assetId(1)) { ByteArrayInputStream(bytes) }
        // The last write was interrupted before its checksum was committed.
        db.assets().insert(AssetRow(assetId(2), "IMAGE", "WRITING", createdAt = 1))
        db.imports().insert(PendingImportRow(assetId(2), id, 300, 1))
        store.recover()
        val recovered = ImportCoordinator(db, store, repo)
        recovered.recoverPending()
        val result = recovered.importExternal(request, "ignored on recovery")
        assertTrue(result.complete)
        assertEquals(firstPage.id, result.pageIds.first())
        assertEquals((0..2).map(::assetId), repo.pages(id).map { it.sourceAssetId })
        assertEquals(result, recovered.importExternal(request, "ignored on replay"))
        assertEquals(3, repo.pages(id).size)
        assertEquals(edited, repo.current(firstPage.id))
        repo.pages(id).drop(1).forEach { assertOriginal(it.id) }
        assertEquals(1, repo.observeDocuments().first().size)
        assertTrue(db.imports().pending().isEmpty())
    }

    @Test fun legacyPendingImageIsInsertedBeforeAlreadyLinkedSuccessors() = runBlocking {
        val request = stagedImages(4)
        repo.createDocument("legacy", request.id)
        val first = seedLinked(request, 0)
        val pending = request.assetId(1)
        store.ingestForDocument("IMAGE", request.id, 300, pending) { request.file(1).inputStream() }
        val third = seedLinked(request, 2)
        val fourth = seedLinked(request, 3)

        importer.recoverPending(setOf(request.id))
        assertEquals(listOf(first, third, fourth), repo.pages(request.id).map { it.id })
        importer.recoverPending()
        val restored = repo.pages(request.id)
        assertEquals((0..3).map { request.assetId(it) }, restored.map { it.sourceAssetId })
        assertEquals((0..3).toList(), restored.map { it.position })
        assertEquals(listOf(first, third, fourth), restored.filter { it.sourceAssetId != pending }.map { it.id })
        importer.recoverPending()
        assertEquals(restored, repo.pages(request.id))
    }

    @Test fun temporaryLinkFailureStopsLaterResourcesAndRetryReusesCommittedPages() = runBlocking {
        val request = stagedImages(4)
        var calls = 0
        // Image size lookup runs inside the link transaction, after inserting the page.
        val failingRepo = DocumentRepository(db) {
            if (++calls == 2) error("Injected link transaction failure")
            null
        }
        val temporarilyFailing = ImportCoordinator(db, store, failingRepo)
        try {
            temporarilyFailing.importExternal(request, "test")
            fail("Expected request to pause")
        } catch (e: IllegalStateException) {
            assertEquals("Injected link transaction failure", e.message)
        }
        val first = repo.pages(request.id).single()
        assertEquals(request.assetId(0), first.sourceAssetId)
        assertEquals("READY", db.assets().get(request.assetId(1))?.state)
        val pending = checkNotNull(db.imports().get(request.assetId(1)))
        assertNull(pending.error)
        assertNull(db.assets().get(request.assetId(2)))
        assertNull(db.assets().get(request.assetId(3)))

        assertTrue(temporarilyFailing.importExternal(request, "retry").complete)
        val restored = repo.pages(request.id)
        assertEquals(first, restored.first())
        assertEquals((0..3).map { request.assetId(it) }, restored.map { it.sourceAssetId })
        assertEquals((0..3).toList(), restored.map { it.position })
        assertEquals(restored.map { it.id }, importer.importExternal(request, "replay").pageIds)
        assertEquals(4, repo.pages(request.id).size)
        assertEquals(1, repo.observeDocuments().first().size)
    }

    @Test fun recoveryPreservesUserReorderingAndDoesNotResurrectDeletedPages() = runBlocking {
        val request = stagedImages(4)
        repo.createDocument("legacy", request.id)
        val deleted = seedLinked(request, 0)
        store.ingestForDocument("IMAGE", request.id, 300, request.assetId(1)) { request.file(1).inputStream() }
        val third = seedLinked(request, 2)
        val fourth = seedLinked(request, 3)
        repo.movePage(request.id, fourth, -1)
        repo.deletePages(request.id, setOf(deleted))

        importer.recoverPending()
        importer.importExternal(request, "replay")
        val pages = repo.pages(request.id)
        assertEquals(listOf(fourth, third), pages.take(2).map { it.id })
        assertEquals(listOf(3, 2, 1).map { request.assetId(it) }, pages.map { it.sourceAssetId })
        assertEquals(listOf(0, 1, 2), pages.map { it.position })
        assertFalse(pages.any { it.id == deleted })

        repo.deleteDocuments(setOf(request.id))
        assertTrue(importer.importExternal(request, "deleted").pageIds.isEmpty())
        assertNull(db.documents().document(request.id))
    }

    private fun stagedImages(count: Int): StagedImport {
        val directory = File(root, "000_${UUID.randomUUID()}.ready").apply { check(mkdirs()) }
        val request = StagedImport(directory, "IMAGE", 300, count)
        val bytes = imageBytes()
        repeat(count) { request.file(it).writeBytes(bytes) }
        return request
    }

    private fun StagedImport.assetId(index: Int) = UUID.nameUUIDFromBytes("$id:$index".toByteArray()).toString()

    private suspend fun seedLinked(request: StagedImport, index: Int): String {
        val asset = store.ingestForDocument("IMAGE", request.id, 300, request.assetId(index)) {
            request.file(index).inputStream()
        }
        return db.withTransaction {
            val page = repo.appendPage(request.id, asset.id, 100, 200)
            repo.finishDocument(request.id)
            check(db.imports().complete(asset.id) == 1)
            page.id
        }
    }

    @Test fun stagedPartialFailureRemovesOnlyInvalidBytesAndRetainsFailureRecord() = runBlocking {
        val id = UUID.randomUUID().toString()
        val staged = File(root, "000_$id.ready").apply { check(mkdirs()) }
        val request = StagedImport(staged, "IMAGE", 300, 3)
        val bytes = imageBytes()
        request.file(0).writeBytes(bytes)
        request.file(1).writeBytes(byteArrayOf(1, 2, 3))
        request.file(2).writeBytes(bytes)

        val result = importer.importExternal(request, "partial")
        assertFalse(result.complete)
        assertEquals(2, result.pageIds.size)
        val ordered = repo.pages(id)
        assertEquals(listOf(0, 2).map { request.assetId(it) }, ordered.map { it.sourceAssetId })
        assertEquals(listOf(0, 1), ordered.map { it.position })
        val failure = importer.observeImports().first().single()
        assertNotNull(failure.error)
        assertEquals("BROKEN", db.assets().get(failure.assetId)?.state)
        assertFalse(File(root, "assets/${failure.assetId}").exists())
        repo.pages(id).forEach { page ->
            assertArrayEquals(bytes, store.openVerified(page.sourceAssetId).use { it.readBytes() })
        }
    }

    @Test fun invalidImageDoesNotReplaceCommittedPage() = runBlocking {
        val doc = repo.createDocument("partial")
        importer.import(doc.id, "IMAGE") { ByteArrayInputStream(imageBytes()) }
        try {
            importer.import(doc.id, "IMAGE") { ByteArrayInputStream(byteArrayOf(1,2,3)) }
            fail("expected invalid image")
        } catch (_: Exception) { }
        assertEquals(1, repo.observePages(doc.id).first().size)
        assertTrue(importer.observeImports().first().isEmpty())
        assertEquals(listOf(repo.pages(doc.id).single().sourceAssetId), File(root, "assets").list()?.toList())
    }

    @Test fun oldFailuresRespectExternalJournalReferencesAndUnfinishedImports() = runBlocking {
        val doc = repo.createDocument("old")
        val external = repo.createDocument("external")
        suspend fun failed(owner: String): String {
            val row = store.ingestForDocument("PDF", owner, 300) { byteArrayOf(1, 2).inputStream() }
            db.imports().fail(row.id, "invalid")
            return row.id
        }
        val bad = failed(doc.id)
        val live = failed(external.id)
        val shared = failed(doc.id)
        repo.appendPage(doc.id, shared, 100, 200, 0)
        val valid = store.ingestForDocument("IMAGE", doc.id, 300) { imageBytes().inputStream() }
        repeat(2) { importer.retireOldFailures(setOf(external.id)) }
        assertNull(db.assets().get(bad))
        assertNull(db.imports().get(bad))
        assertFalse(File(root, "assets/$bad").exists())
        for (id in listOf(live, shared, valid.id)) {
            assertNotNull(db.imports().get(id))
            assertTrue(File(root, "assets/$id").isFile)
        }
        importer.retireOldFailures(emptySet())
        assertNull(db.assets().get(live))
        assertNotNull(db.assets().get(shared))
        assertEquals(valid.id, db.imports().pending().single().assetId)
    }

    @Test fun failedUnlinkKeepsReservationForNextStartup() = runBlocking {
        val doc = repo.createDocument("retry")
        val row = store.ingestForDocument("IMAGE", doc.id, 300) { imageBytes().inputStream() }
        db.imports().fail(row.id, "terminal")
        val file = File(root, "assets/" + row.id)
        check(file.delete() && file.mkdir())
        importer.retireOldFailures(emptySet())
        assertNotNull(db.imports().get(row.id))
        assertNotNull(db.assets().get(row.id))
        check(file.delete())
        importer.retireOldFailures(emptySet())
        assertNull(db.imports().get(row.id))
        assertNull(db.assets().get(row.id))
    }

    @Test fun deletePdfPageRetainsSharedAssetAndCompactsOrder() = runBlocking {
        val doc = repo.createDocument("pdf")
        importer.import(doc.id, "PDF", 300) { ByteArrayInputStream(pdfBytes()) }
        val pages = repo.observePages(doc.id).first()
        val first = pages.first()
        val draft = repo.beginDraft(first.id)
        assertNotNull(draft)
        repo.deletePages(doc.id, setOf(first.id))
        val remaining = repo.observePages(doc.id).first().single()
        assertEquals(pages[1].id, remaining.id)
        assertEquals(0, remaining.position)
        assertNull(db.documents().head(first.id))
        assertNull(db.documents().draft(first.id))
        assertEquals("READY", db.assets().get(remaining.sourceAssetId)?.state)
        assertArrayEquals(pdfBytes().take(4).toByteArray(),
            store.openVerified(remaining.sourceAssetId).use { it.readNBytes(4) })
    }

    @Test fun deleteDocumentClearsPendingAndKeepsOtherDocument() = runBlocking {
        val doc = repo.createDocument("remove")
        val other = repo.createDocument("keep")
        importer.import(doc.id, "IMAGE") { ByteArrayInputStream(imageBytes()) }
        val asset = store.ingestForDocument("IMAGE", doc.id, 300) { ByteArrayInputStream(imageBytes()) }
        importer.import(other.id, "IMAGE") { ByteArrayInputStream(imageBytes()) }
        repo.deleteDocuments(setOf(doc.id))
        importer.recoverPending()
        assertEquals(other.id, repo.observeDocuments().first().single().id)
        assertEquals(1, repo.observePages(other.id).first().size)
        assertNull(db.imports().get(asset.id))
        assertEquals("GC_PENDING", db.assets().get(asset.id)?.state)
    }

    @Test fun failedSourceReadRetiresBrokenReservation() = runBlocking {
        val doc = repo.createDocument("failed-read")
        try {
            importer.import(doc.id, "IMAGE") { throw java.io.IOException("test source unavailable") }
            fail("expected I/O failure")
        } catch (_: java.io.IOException) { }
        assertTrue(importer.observeImports().first().isEmpty())
        assertTrue(repo.observePages(doc.id).first().isEmpty())
        assertTrue(File(root, "staging").list().orEmpty().isEmpty())
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM assets").use {
            assertTrue(it.moveToFirst())
            assertEquals(0, it.getInt(0))
        }
    }

    @Test fun reorderMaintainsUniquePositions() = runBlocking {
        val doc = repo.createDocument("reorder")
        repeat(2) { importer.import(doc.id, "IMAGE") { ByteArrayInputStream(imageBytes()) } }
        val before = repo.observePages(doc.id).first()
        repo.movePage(doc.id, before[1].id, -1)
        assertEquals(before.reversed().map { it.id }, repo.observePages(doc.id).first().map { it.id })
    }
}
