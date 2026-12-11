package com.kitsunescan.core.data

import android.graphics.Bitmap
import android.graphics.pdf.PdfDocument
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.feature.importing.ImportCoordinator
import com.kitsunescan.feature.importing.StagedImport
import com.kitsunescan.engine.renderer.Adjustment
import com.kitsunescan.engine.renderer.PageFilter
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
    private fun pdfBytes(): ByteArray {
        val pdf = PdfDocument()
        try {
            for (i in 1..2) {
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(360, 720, i).create())
                pdf.finishPage(page)
            }
            return ByteArrayOutputStream().use { pdf.writeTo(it); it.toByteArray() }
        } finally { pdf.close() }
    }

    @Test fun defaultFilterOnlyAppliesToNewPages() = runBlocking {
        var filter = PageFilter.ORIGINAL
        val configured = ImportCoordinator(db, store, repo) { filter }
        val doc = repo.createDocument("defaults")
        configured.import(doc.id, "IMAGE") { ByteArrayInputStream(imageBytes()) }
        filter = PageFilter.GRAYSCALE
        configured.import(doc.id, "IMAGE") { ByteArrayInputStream(imageBytes()) }
        val pages = repo.observePages(doc.id).first()
        assertEquals(PageFilter.ORIGINAL, Adjustment.parse(repo.renderSnapshot(pages[0].id).adjustment?.parametersJson).filter)
        assertEquals(PageFilter.GRAYSCALE, Adjustment.parse(repo.renderSnapshot(pages[1].id).adjustment?.parametersJson).filter)
        filter = PageFilter.BLACK_WHITE
        configured.import(doc.id, "PDF") { ByteArrayInputStream(pdfBytes()) }
        assertEquals(PageFilter.GRAYSCALE, Adjustment.parse(repo.renderSnapshot(pages[1].id).adjustment?.parametersJson).filter)
        assertTrue(repo.observePages(doc.id).first().drop(2).all {
            Adjustment.parse(repo.renderSnapshot(it.id).adjustment?.parametersJson).filter == PageFilter.BLACK_WHITE
        })
    }

    @Test fun imageIsLinkedAndDocumentFinished() = runBlocking {
        val doc = repo.createDocument("image")
        importer.import(doc.id, "IMAGE") { ByteArrayInputStream(imageBytes()) }
        val page = repo.observePages(doc.id).first().single()
        assertFalse(repo.observeDocuments().first().single().draft)
        assertEquals(100, db.documents().geometry(repo.current(page.id).geometryId)?.width)
        assertTrue(db.imports().pending().isEmpty())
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
        assertEquals(1, repo.observePages(doc.id).first().size)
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
        assertEquals(1, repo.observeDocuments().first().size)
        assertTrue(db.imports().pending().isEmpty())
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
        assertEquals(1, importer.observeImports().first().count { it.error != null })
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
        assertEquals("READY", db.assets().get(asset.id)?.state)
    }

    @Test fun failedSourceReadImmediatelyMarksPendingImportBroken() = runBlocking {
        val doc = repo.createDocument("failed-read")
        try {
            importer.import(doc.id, "IMAGE") { throw java.io.IOException("test source unavailable") }
            fail("expected I/O failure")
        } catch (_: java.io.IOException) { }
        val pending = importer.observeImports().first().single()
        assertNotNull(pending.error)
        assertEquals("BROKEN", db.assets().get(pending.assetId)?.state)
        assertTrue(repo.observePages(doc.id).first().isEmpty())
        assertFalse(File(root,"staging/"+pending.assetId).exists())
    }

    @Test fun reorderMaintainsUniquePositions() = runBlocking {
        val doc = repo.createDocument("reorder")
        repeat(2) { importer.import(doc.id, "IMAGE") { ByteArrayInputStream(imageBytes()) } }
        val before = repo.observePages(doc.id).first()
        repo.movePage(doc.id, before[1].id, -1)
        assertEquals(before.reversed().map { it.id }, repo.observePages(doc.id).first().map { it.id })
    }
}
