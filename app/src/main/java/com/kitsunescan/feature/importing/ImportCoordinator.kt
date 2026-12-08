package com.kitsunescan.feature.importing

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.room.withTransaction
import com.kitsunescan.core.data.DocumentRepository
import com.kitsunescan.core.data.PendingImportRow
import com.kitsunescan.core.data.ScanDatabase
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.engine.renderer.PageFilter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import kotlin.math.ceil

private data class PageInfo(
    val width: Int, val height: Int, val pdfIndex: Int? = null,
    val widthMm: Double? = null, val heightMm: Double? = null
)

/** A reservation survives process death; READY assets are linked exactly once. */
class ImportCoordinator internal constructor(
    private val db: ScanDatabase, private val store: AssetStore, private val repo: DocumentRepository,
    private val defaultFilter: () -> PageFilter = { PageFilter.ORIGINAL }
) {
    private val mutex = Mutex()
    fun observeImports() = db.imports().observe()

    suspend fun import(documentId: String, kind: String, dpi: Int = 300, open: () -> InputStream): List<String> =
        mutex.withLock {
            require(kind == "IMAGE" || kind == "PDF")
            require(dpi in setOf(150, 200, 300, 600))
            val asset = store.ingestForDocument(kind, documentId, dpi, open)
            val pending = checkNotNull(db.imports().get(asset.id))
            link(pending)
        }

    internal suspend fun recoverPending() = mutex.withLock {
        for (pending in db.imports().pending()) {
            try {
                link(pending)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // link records validation errors; other failures can be retried on next startup.
            }
        }
    }

    private suspend fun link(pending: PendingImportRow): List<String> {
        val asset = checkNotNull(db.assets().get(pending.assetId))
        if (asset.state != "READY") {
            db.imports().fail(asset.id, "Interrupted or invalid asset")
            error("Interrupted or invalid asset")
        }
        val pages = try {
            withContext(Dispatchers.IO) {
                val file = store.verifiedFile(asset.id)
                if (asset.kind == "PDF") pdfInfo(file, pending.dpi) else listOf(imageInfo(file))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            db.imports().fail(asset.id, "Unreadable or unsupported document")
            throw e
        }
        return db.withTransaction {
            if (db.imports().get(asset.id) == null) return@withTransaction emptyList()
            val filter = defaultFilter()
            val pageIds = pages.map { page ->
                repo.appendPage(pending.documentId, asset.id,
                    page.width, page.height, page.pdfIndex, page.widthMm, page.heightMm, filter).id
            }
            repo.finishDocument(pending.documentId)
            check(db.imports().complete(asset.id) == 1)
            pageIds
        }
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
        require(w > 0 && h > 0 && w.toLong() * h <= 40_000_000L) { "Page exceeds pixel limit" }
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
