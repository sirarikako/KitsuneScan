package com.kitsunescan.feature.importing

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.room.withTransaction
import com.kitsunescan.core.data.WorkingImage
import com.kitsunescan.core.data.DocumentRepository
import com.kitsunescan.core.data.PendingImportRow
import com.kitsunescan.core.data.ScanDatabase
import com.kitsunescan.core.storage.AssetStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlin.math.ceil

private data class PageInfo(
    val width: Int, val height: Int, val pdfIndex: Int? = null,
    val widthMm: Double? = null, val heightMm: Double? = null
)

/** A reservation survives process death; READY assets are linked exactly once. */
class ImportCoordinator internal constructor(
    private val db: ScanDatabase, private val store: AssetStore, private val repo: DocumentRepository
) {
    private val mutex = Mutex()
    fun observeImports() = db.imports().observe()

    suspend fun import(documentId: String, kind: String, dpi: Int = 300, open: () -> InputStream): List<String> =
        mutex.withLock {
            require(kind == "IMAGE" || kind == "PDF")
            require(dpi in setOf(150, 200, 300, 600))
            val id = UUID.randomUUID().toString()
            try {
                store.ingestForDocument(kind, documentId, dpi, id, open = open)
                link(checkNotNull(db.imports().get(id)))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                try {
                    store.retireFailedImport(id, documentId)
                } catch (cleanup: Exception) {
                    failure.addSuppressed(cleanup)
                }
                throw failure
            }
        }

    internal suspend fun importExternal(
        request: StagedImport, name: String
    ): ExternalImportResult = mutex.withLock {
        val documentId = request.id
        val assetIds = externalAssetIds(documentId).take(request.count)
        if (db.documents().document(documentId) == null) {
            // Keep user deletions and terminal empty requests terminal on replay.
            if (assetIds.any { db.assets().get(it) != null } ||
                (0 until request.count).none { request.file(it).isFile }
            ) return@withLock ExternalImportResult(documentId, emptyList(), false)
            repo.createDocument(name, documentId)
        }
        var complete = true
        val pageIds = mutableListOf<String>()
        val existingPages = db.documents().pages(documentId).groupBy { it.sourceAssetId }
        for ((index, assetId) in assetIds.withIndex()) {
            val file = request.file(index)
            val pages = existingPages[assetId].orEmpty()
            if (pages.isNotEmpty()) {
                pageIds += pages.map { it.id }
                continue
            }
            val asset = db.assets().get(assetId)
            if (asset?.state == "WRITING" || asset?.state == "PREPARED") store.recoverExternalWrite(assetId)
            val needsIngest = asset == null ||
                (file.isFile && store.resetInterruptedImport(assetId, documentId))
            if (needsIngest && file.isFile) {
                try {
                    store.ingestForDocument(request.kind, documentId, request.dpi, assetId, retryWrite = true) { file.inputStream() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The store records an input/write failure. Publication and database
                    // errors with an unfinished reservation must suspend this request.
                    if (db.imports().get(assetId)?.error == null) throw e
                }
            }
            val pending = db.imports().get(assetId)
            if (pending != null && pending.error == null) {
                try {
                    pageIds += link(pending, assetIds)
                    continue
                } catch (_: PermanentImportFailure) {
                    // Keep going in source order only after recording a terminal failure.
                }
            }
            complete = false
            store.discardFailedImportBytes(assetId, documentId)
        }
        if (pageIds.isEmpty()) discardEmptyDocument(documentId)
        ExternalImportResult(documentId, pageIds, complete && pageIds.isNotEmpty())
    }

    private suspend fun hasRecoverableImport(documentId: String): Boolean =
        db.imports().pending().any { it.documentId == documentId }

    internal suspend fun discardEmptyDocument(documentId: String) = db.withTransaction {
        if (db.documents().document(documentId) != null && db.documents().pages(documentId).isEmpty() &&
            !hasRecoverableImport(documentId)
        ) {
            repo.deleteDocuments(setOf(documentId))
        }
    }

    internal suspend fun recoverPending(managedExternal: Set<String> = emptySet()) = mutex.withLock {
        for ((documentId, pending) in db.imports().pending().groupBy { it.documentId }) {
            if (documentId in managedExternal) continue
            val ids = externalAssetIds(documentId)
            val indexed = pending.map { it to ids.indexOf(it.assetId) }
            // Room's timestamp tie-breaker is an asset UUID, not the share order.
            var pauseExternal = false
            for ((row, index) in indexed.sortedBy { (_, index) -> if (index >= 0) index else Int.MAX_VALUE }) {
                val isExternal = index >= 0
                if (isExternal && pauseExternal) continue
                try {
                    link(row, ids.takeIf { isExternal })
                } catch (e: CancellationException) {
                    throw e
                } catch (_: PermanentImportFailure) {
                    // Validation already recorded the permanent failure.
                } catch (_: Exception) {
                    if (isExternal) pauseExternal = true
                }
            }
        }
    }

    internal suspend fun retireOldFailures(managedExternal: Set<String>) {
        for (row in db.imports().failed()) {
            if (row.documentId in managedExternal) continue
            try {
                store.retireFailedImport(row.assetId, row.documentId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A protected or inaccessible file must not block unrelated imports.
            }
        }
    }

    private class PermanentImportFailure(cause: Exception? = null) : IllegalStateException("Invalid import resource", cause)

    private suspend fun link(pending: PendingImportRow, externalIds: List<String>? = null): List<String> {
        val asset = checkNotNull(db.assets().get(pending.assetId))
        if (asset.state == "BROKEN") {
            db.imports().fail(asset.id, "Interrupted or invalid asset")
            throw PermanentImportFailure()
        }
        check(asset.state == "READY")
        val file = try {
            store.verifiedFile(asset.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (db.assets().get(asset.id)?.state != "BROKEN") throw e
            db.imports().fail(asset.id, "Unreadable or unsupported document")
            throw PermanentImportFailure(e)
        }
        val pages = try {
            withContext(Dispatchers.IO) {
                if (asset.kind == "PDF") pdfInfo(file, pending.dpi) else listOf(imageInfo(file))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            db.imports().fail(asset.id, "Unreadable or unsupported document")
            throw PermanentImportFailure(e)
        }
        val committed = db.withTransaction {
            if (db.imports().get(asset.id) == null) return@withTransaction emptyList()
            val beforePageId = externalIds?.takeIf { pages.size == 1 && asset.kind == "IMAGE" }
                ?.let { insertionAnchor(pending, it) }
            val appended = pages.map { page ->
                val (row, revisionId) = repo.appendPageInTx(pending.documentId, asset.id,
                    page.width, page.height, page.pdfIndex, page.widthMm, page.heightMm, beforePageId = beforePageId)
                row.id to revisionId
            }
            repo.finishDocument(pending.documentId)
            check(db.imports().complete(asset.id) == 1)
            appended
        }
        repo.notifyPagesCommitted(committed)
        return committed.map { it.first }
    }

    /** Legacy requests could have already linked later resources. Preserve all existing
     * relative positions, and only infer a gap when the imported pages are still ordered. */
    private suspend fun insertionAnchor(pending: PendingImportRow, ids: List<String>): String? {
        val index = ids.indexOf(pending.assetId)
        val ordered = db.documents().pages(pending.documentId).mapNotNull { page ->
            ids.indexOf(page.sourceAssetId).takeIf { it >= 0 }?.let { it to page.id }
        }
        if (ordered.zipWithNext().any { (a, b) -> a.first > b.first }) return null
        return ordered.firstOrNull { it.first > index }?.second
    }

    internal fun externalAssetIds(documentId: String) = (0 until MAX_EXTERNAL_IMAGES).map { index ->
        UUID.nameUUIDFromBytes("$documentId:$index".toByteArray()).toString()
    }

    private fun imageInfo(file: File): PageInfo {
        lateinit var info: PageInfo
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, header, _ ->
            val w = header.size.width
            val h = header.size.height
            checkSize(w, h)
            info = PageInfo(w, h)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val scale = maxOf(1.0, maxOf(w, h) / 512.0)
            decoder.setTargetSize(maxOf(1, (w / scale).toInt()), maxOf(1, (h / scale).toInt()))
        }
        bitmap.recycle()
        return info
    }

    private fun pdfInfo(file: File, dpi: Int): List<PageInfo> =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            // PdfRenderer owns the duplicate descriptor; the original remains scoped here.
            val duplicate = ParcelFileDescriptor.dup(descriptor.fileDescriptor)
            val renderer = try { PdfRenderer(duplicate) } catch (e: Exception) { duplicate.close(); throw e }
            renderer.use {
                require(it.pageCount in 1..500) { "PDF page count exceeds limit" }
                (0 until it.pageCount).map { index ->
                    it.openPage(index).use { page ->
                        val w = ceil(page.width.toDouble() * dpi / 72).toInt()
                        val h = ceil(page.height.toDouble() * dpi / 72).toInt()
                        checkSize(w, h)
                        PageInfo(w, h, index, page.width * 25.4 / 72, page.height * 25.4 / 72)
                    }
                }
            }
        }

    private fun checkSize(w: Int, h: Int) {
        require(w > 0 && h > 0 && w.toLong() * h <= WorkingImage.MAX_SOURCE_PIXELS) { "Page exceeds pixel limit" }
    }

    /** Only small baseline thumbnails; full-resolution renderer belongs to phase 01-4. */
    suspend fun thumbnail(assetId: String, pdfIndex: Int?): Bitmap = withContext(Dispatchers.IO) {
        val file = store.verifiedFile(assetId)
        if (pdfIndex == null) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, header, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val scale = maxOf(1.0, maxOf(header.size.width, header.size.height) / 512.0)
                decoder.setTargetSize(maxOf(1, (header.size.width / scale).toInt()),
                    maxOf(1, (header.size.height / scale).toInt()))
            }
        } else {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                val duplicate = ParcelFileDescriptor.dup(descriptor.fileDescriptor)
                val renderer = try { PdfRenderer(duplicate) } catch (e: Exception) { duplicate.close(); throw e }
                renderer.use {
                    it.openPage(pdfIndex).use { page ->
                        val scale = maxOf(page.width, page.height) / 512.0
                        Bitmap.createBitmap(maxOf(1, (page.width / scale).toInt()),
                            maxOf(1, (page.height / scale).toInt()), Bitmap.Config.ARGB_8888).also { bitmap ->
                            bitmap.eraseColor(android.graphics.Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        }
                    }
                }
            }
        }
    }
}
