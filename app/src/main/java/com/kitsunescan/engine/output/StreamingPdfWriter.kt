package com.kitsunescan.engine.output

import java.io.IOException
import java.io.OutputStream
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import kotlin.math.abs

enum class PdfExportProblem { PAGE_TOO_LARGE, NO_SPACE, PAGE_FAILED, WRITE_FAILED }

class PdfExportException(
    val problem: PdfExportProblem,
    val pageNumber: Int? = null,
    cause: Throwable? = null
) : IOException(problem.name + (pageNumber?.let { " (page $it)" } ?: ""), cause)

internal data class PdfRect(val leftPt: Double, val topPt: Double, val rightPt: Double, val bottomPt: Double) {
    val widthPt get() = rightPt - leftPt
    val heightPt get() = bottomPt - topPt
}

internal data class PdfLine(val x1Pt: Double, val y1Pt: Double, val x2Pt: Double, val y2Pt: Double)

/** Supplies ARGB_8888 pixels in small strips so encoding never buffers a full uncompressed page. */
internal interface RgbRaster {
    val width: Int
    val height: Int
    /** Reads [rowCount] rows starting at [startY] into [dest] packed with stride [width]. */
    fun readRows(startY: Int, rowCount: Int, dest: IntArray)
}

/**
 * Pure-Kotlin streaming PDF 1.4 writer for rasterized pages.
 * Each image is lossless RGB24 compressed with FlateDecode (PNG Up predictor) and written directly
 * to the output stream row-by-row; only object byte offsets and page IDs stay in memory (O(1) per page).
 */
internal class StreamingPdfWriter(
    output: OutputStream,
    // Favor faster print previews and exports. Compression level affects size, never pixels.
    private val compressionLevel: Int = Deflater.BEST_SPEED
) {
    private val out = CountingOutputStream(output)
    private var offsets = LongArray(64)
    private val pageObjIds = mutableListOf<Int>()
    // Objects 1 (/Catalog) and 2 (/Pages) are written during finish() so Kids/Count are known.
    private var nextObjId = 3
    private var started = false
    private var finished = false
    private var sheetOpen = false

    fun begin() {
        check(!started) { "PDF already started" }
        started = true
        // Standard PDF 1.4 binary header with four high-bit bytes.
        out.write(HEADER_BYTES)
    }

    fun startSheet(paperWidthMm: Double, paperHeightMm: Double): SheetWriter {
        check(started && !finished) { "PDF writer is not open for sheets" }
        check(!sheetOpen) { "Previous sheet has not been finished" }
        require(paperWidthMm.isFinite() && paperHeightMm.isFinite() && paperWidthMm > 0.0 && paperHeightMm > 0.0) {
            "Paper dimensions must be finite and positive"
        }
        val widthPt = PrintLayout.points(paperWidthMm)
        val heightPt = PrintLayout.points(paperHeightMm)
        require(widthPt.isFinite() && heightPt.isFinite() && widthPt >= MIN_POINT_DIMENSION && heightPt >= MIN_POINT_DIMENSION) {
            "Paper dimensions in points must be finite and at least $MIN_POINT_DIMENSION pt"
        }
        sheetOpen = true
        return SheetWriter(widthPt, heightPt)
    }

    inner class SheetWriter internal constructor(
        private val pageWidthPt: Double,
        private val pageHeightPt: Double
    ) {
        private val pageWidthStr = formatPt(pageWidthPt)
        private val pageHeightStr = formatPt(pageHeightPt)
        private val imageRefs = mutableListOf<Pair<String, Int>>()
        private val content = StringBuilder(256).apply {
            append("q 1 g 0 0 ").append(pageWidthStr).append(' ').append(pageHeightStr).append(" re f Q\n")
        }
        private var closed = false

        fun drawImage(
            raster: RgbRaster,
            imageRect: PdfRect,
            clipRect: PdfRect? = null,
            clockwise: Boolean = false,
            onRowChunk: () -> Unit = {}
        ) {
            check(!closed) { "Sheet already finished" }
            require(raster.width > 0 && raster.height > 0) { "Raster dimensions must be positive" }
            val imageObjId = writeImageXObject(raster, onRowChunk)
            val name = "/Im${imageRefs.size}"
            imageRefs.add(name to imageObjId)
            content.append("q\n")
            if (clipRect != null) {
                val clipY = pageHeightPt - clipRect.bottomPt
                content.append(formatPt(clipRect.leftPt)).append(' ')
                    .append(formatPt(clipY)).append(' ')
                    .append(formatPt(clipRect.widthPt)).append(' ')
                    .append(formatPt(clipRect.heightPt)).append(" re W n\n")
            }
            // PDF uses a bottom-left origin. The rotated unit square starts at top-left.
            if (clockwise) {
                content.append("0 ").append(formatPt(-imageRect.heightPt)).append(' ')
                    .append(formatPt(imageRect.widthPt)).append(" 0 ")
                    .append(formatPt(imageRect.leftPt)).append(' ')
                    .append(formatPt(pageHeightPt - imageRect.topPt))
            } else {
                content.append(formatPt(imageRect.widthPt)).append(" 0 0 ")
                    .append(formatPt(imageRect.heightPt)).append(' ')
                    .append(formatPt(imageRect.leftPt)).append(' ')
                    .append(formatPt(pageHeightPt - imageRect.bottomPt))
            }
            content.append(" cm\n").append(name).append(" Do\nQ\n")
        }

        fun drawDividers(lines: List<PdfLine>) {
            check(!closed) { "Sheet already finished" }
            if (lines.isEmpty()) return
            content.append("q\n0.5333 G\n0.5 w\n")
            for (line in lines) {
                val y1 = pageHeightPt - line.y1Pt
                val y2 = pageHeightPt - line.y2Pt
                content.append(formatPt(line.x1Pt)).append(' ')
                    .append(formatPt(y1)).append(" m ")
                    .append(formatPt(line.x2Pt)).append(' ')
                    .append(formatPt(y2)).append(" l S\n")
            }
            content.append("Q\n")
        }

        fun finishSheet() {
            check(!closed) { "Sheet already finished" }
            closed = true
            sheetOpen = false
            val contentBytes = content.toString().toByteArray(Charsets.US_ASCII)
            val contentObjId = allocateObject()
            beginObject(contentObjId)
            writeAscii("<< /Length ${contentBytes.size} >>\nstream\n")
            out.write(contentBytes)
            writeAscii("\nendstream\nendobj\n")

            val pageObjId = allocateObject()
            beginObject(pageObjId)
            val resources = buildString {
                append("<< /ProcSet [/PDF /ImageC]")
                if (imageRefs.isNotEmpty()) {
                    append(" /XObject << ")
                    imageRefs.forEach { (name, objId) ->
                        append(name).append(' ').append(objId).append(" 0 R ")
                    }
                    append(">>")
                }
                append(" >>")
            }
            writeAscii(
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $pageWidthStr $pageHeightStr] " +
                    "/Resources $resources /Contents $contentObjId 0 R >>\nendobj\n"
            )
            pageObjIds.add(pageObjId)
        }
    }

    fun finish() {
        check(started && !finished && !sheetOpen) { "PDF writer cannot finish in current state" }
        require(pageObjIds.isNotEmpty()) { "PDF must contain at least one page" }
        finished = true

        beginObject(PAGES_OBJ_ID)
        writeAscii("<< /Type /Pages /Kids [")
        pageObjIds.forEachIndexed { idx, id ->
            if (idx > 0) writeAscii(" ")
            writeAscii("$id 0 R")
        }
        writeAscii("] /Count ${pageObjIds.size} >>\nendobj\n")

        beginObject(CATALOG_OBJ_ID)
        writeAscii("<< /Type /Catalog /Pages $PAGES_OBJ_ID 0 R >>\nendobj\n")

        val xrefOffset = out.count
        if (xrefOffset > MAX_XREF_OFFSET) {
            throw PdfExportException(PdfExportProblem.WRITE_FAILED)
        }
        writeAscii("xref\n0 $nextObjId\n")
        writeAscii("0000000000 65535 f \n")
        for (id in 1 until nextObjId) {
            val offset = offsets[id]
            check(offset > 0L) { "Missing xref offset for object $id" }
            writeAscii(String.format(Locale.ROOT, "%010d 00000 n \n", offset))
        }
        writeAscii("trailer\n<< /Size $nextObjId /Root $CATALOG_OBJ_ID 0 R >>\nstartxref\n$xrefOffset\n%%EOF\n")
        out.flush()
    }

    private fun writeImageXObject(raster: RgbRaster, onRowChunk: () -> Unit): Int {
        val width = raster.width
        val height = raster.height
        val imageObjId = allocateObject()
        val lengthObjId = allocateObject()
        beginObject(imageObjId)
        writeAscii(
            "<< /Type /XObject /Subtype /Image /Width $width /Height $height " +
                "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /FlateDecode " +
                "/DecodeParms << /Predictor 12 /Colors 3 /BitsPerComponent 8 /Columns $width >> " +
                "/Length $lengthObjId 0 R >>\nstream\n"
        )
        val streamStart = out.count
        encodeRgbRows(raster, onRowChunk)
        val streamLength = out.count - streamStart
        writeAscii("\nendstream\nendobj\n")

        beginObject(lengthObjId)
        writeAscii("$streamLength\nendobj\n")
        return imageObjId
    }

    private fun encodeRgbRows(raster: RgbRaster, onRowChunk: () -> Unit) {
        val width = raster.width
        val height = raster.height
        val rowBytes = Math.multiplyExact(width, 3)
        // Bound working strip allocation to ~1 MiB for normal widths (1 row minimum for ultra-wide rasters).
        val maxChunkRows = (MAX_STRIP_PIXELS / width).coerceIn(1, 64)
        val pixels = IntArray(width * maxChunkRows)
        val prevRow = ByteArray(rowBytes)
        val encodedRow = ByteArray(rowBytes + 1)
        val deflater = Deflater(compressionLevel)
        try {
            val deflaterOut = DeflaterOutputStream(out, deflater, DEFLATER_BUFFER_BYTES)
            var y = 0
            while (y < height) {
                onRowChunk()
                val chunkRows = minOf(maxChunkRows, height - y)
                raster.readRows(y, chunkRows, pixels)
                for (rIdx in 0 until chunkRows) {
                    val rowStart = rIdx * width
                    val isFirstRow = (y + rIdx) == 0
                    encodedRow[0] = if (isFirstRow) 0 else 2
                    var dst = 1
                    var prevIdx = 0
                    for (x in 0 until width) {
                        val px = pixels[rowStart + x]
                        val a = (px ushr 24) and 0xFF
                        val r: Int
                        val g: Int
                        val b: Int
                        if (a == 255) {
                            r = (px ushr 16) and 0xFF
                            g = (px ushr 8) and 0xFF
                            b = px and 0xFF
                        } else {
                            // Composite translucent pixels over white to match Canvas.drawColor(WHITE).
                            val inv = 255 - a
                            r = (((px ushr 16) and 0xFF) * a + 255 * inv + 127) / 255
                            g = (((px ushr 8) and 0xFF) * a + 255 * inv + 127) / 255
                            b = ((px and 0xFF) * a + 255 * inv + 127) / 255
                        }
                        if (isFirstRow) {
                            encodedRow[dst++] = r.toByte()
                            encodedRow[dst++] = g.toByte()
                            encodedRow[dst++] = b.toByte()
                        } else {
                            encodedRow[dst++] = ((r - (prevRow[prevIdx].toInt() and 0xFF)) and 0xFF).toByte()
                            encodedRow[dst++] = ((g - (prevRow[prevIdx + 1].toInt() and 0xFF)) and 0xFF).toByte()
                            encodedRow[dst++] = ((b - (prevRow[prevIdx + 2].toInt() and 0xFF)) and 0xFF).toByte()
                        }
                        prevRow[prevIdx] = r.toByte()
                        prevRow[prevIdx + 1] = g.toByte()
                        prevRow[prevIdx + 2] = b.toByte()
                        prevIdx += 3
                    }
                    deflaterOut.write(encodedRow)
                }
                y += chunkRows
            }
            deflaterOut.finish()
        } finally {
            deflater.end()
        }
    }

    private fun allocateObject(): Int {
        val id = nextObjId++
        if (id >= offsets.size) {
            offsets = offsets.copyOf(maxOf(offsets.size * 2, id + 1))
        }
        return id
    }

    private fun beginObject(id: Int) {
        val offset = out.count
        if (offset > MAX_XREF_OFFSET) {
            throw PdfExportException(PdfExportProblem.WRITE_FAILED)
        }
        offsets[id] = offset
        writeAscii("$id 0 obj\n")
    }

    private fun writeAscii(text: String) {
        out.write(text.toByteArray(Charsets.US_ASCII))
    }

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            count += len
        }

        override fun flush() {
            delegate.flush()
        }

        override fun close() {
            delegate.close()
        }
    }

    companion object {
        private const val CATALOG_OBJ_ID = 1
        private const val PAGES_OBJ_ID = 2
        private const val MAX_STRIP_PIXELS = 262_144
        private const val DEFLATER_BUFFER_BYTES = 32 * 1024
        // PDF 1.4 xref byte offsets are fixed 10-digit ASCII decimals.
        private const val MAX_XREF_OFFSET = 9_999_999_999L
        // Prevents formatPt from normalizing tiny positive sheet sizes down to 0.0000 pt.
        private const val MIN_POINT_DIMENSION = 0.0001
        internal fun formatPt(value: Double): String {
            require(value.isFinite()) { "PDF coordinate must be finite: $value" }
            val normalized = if (abs(value) < 0.00005) 0.0 else value
            return String.format(Locale.ROOT, "%.4f", normalized)
        }
        private val HEADER_BYTES = byteArrayOf(
            '%'.code.toByte(), 'P'.code.toByte(), 'D'.code.toByte(), 'F'.code.toByte(),
            '-'.code.toByte(), '1'.code.toByte(), '.'.code.toByte(), '4'.code.toByte(),
            '\n'.code.toByte(), '%'.code.toByte(),
            0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), '\n'.code.toByte()
        )
    }
}
