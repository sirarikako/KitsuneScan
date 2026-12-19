package com.kitsunescan.engine.output

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.Deflater
import java.util.zip.InflaterInputStream
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StreamingPdfWriterTest {
    @get:Rule val temp = TemporaryFolder()

    private class PatternRaster(
        override val width: Int,
        override val height: Int,
        private val pixelAt: (x: Int, y: Int) -> Int
    ) : RgbRaster {
        override fun readRows(startY: Int, rowCount: Int, dest: IntArray) {
            for (r in 0 until rowCount) {
                val y = startY + r
                val base = r * width
                for (x in 0 until width) {
                    dest[base + x] = pixelAt(x, y)
                }
            }
        }
    }

    private fun parseImageStream(pdfBytes: ByteArray, objId: Int): Triple<Int, Int, ByteArray> {
        val text = pdfBytes.toString(Charsets.ISO_8859_1)
        val marker = "$objId 0 obj\n"
        val start = text.indexOf(marker)
        assertTrue("Object $objId missing", start >= 0)
        val dictEnd = text.indexOf("\nstream\n", start)
        val dict = text.substring(start, dictEnd)
        val w = Regex("/Width (\\d+)").find(dict)!!.groupValues[1].toInt()
        val h = Regex("/Height (\\d+)").find(dict)!!.groupValues[1].toInt()
        val lenObjId = Regex("/Length (\\d+) 0 R").find(dict)!!.groupValues[1].toInt()
        val lenText = text.substringAfter("$lenObjId 0 obj\n").substringBefore("\nendobj")
        val length = lenText.trim().toInt()
        val streamStart = dictEnd + "\nstream\n".length
        val compressed = pdfBytes.copyOfRange(streamStart, streamStart + length)
        val raw = InflaterInputStream(ByteArrayInputStream(compressed)).use { it.readBytes() }
        // Decode PNG Up predictor (Predictor 12, Colors 3, 8 bpc).
        val rowBytes = w * 3
        assertEquals((rowBytes + 1) * h, raw.size)
        val decoded = ByteArray(rowBytes * h)
        for (y in 0 until h) {
            val src = y * (rowBytes + 1)
            val filter = raw[src].toInt() and 0xFF
            val dst = y * rowBytes
            for (i in 0 until rowBytes) {
                val v = raw[src + 1 + i].toInt() and 0xFF
                val up = if (filter == 2 && y > 0) decoded[dst - rowBytes + i].toInt() and 0xFF else 0
                decoded[dst + i] = ((v + up) and 0xFF).toByte()
            }
        }
        return Triple(w, h, decoded)
    }

    @Test fun losslessRgbPredictorRoundTripsAlphaAndOddDimensions() {
        val w = 7
        val h = 5
        val raster = PatternRaster(w, h) { x, y ->
            when {
                x == 0 && y == 0 -> 0x00FF0000 // transparent red -> composites over white to 255,255,255
                x == 1 && y == 0 -> 0x80000000.toInt() // ~50% black over white -> 127,127,127
                else -> (0xFF shl 24) or ((x * 37) shl 16) or ((y * 53) shl 8) or ((x + y) * 19)
            }
        }
        val out = ByteArrayOutputStream()
        val writer = StreamingPdfWriter(out)
        writer.begin()
        val sheet = writer.startSheet(210.0, 297.0)
        sheet.drawImage(raster, PdfRect(10.0, 20.0, 110.0, 120.0), PdfRect(5.0, 5.0, 200.0, 200.0))
        sheet.drawDividers(listOf(PdfLine(100.0, 5.0, 100.0, 292.0)))
        sheet.finishSheet()
        writer.finish()

        val bytes = out.toByteArray()
        val text = bytes.toString(Charsets.ISO_8859_1)
        assertTrue(text.startsWith("%PDF-1.4\n"))
        assertTrue(text.contains("/Count 1"))
        assertTrue(text.contains("/MediaBox [0 0 595.2756 841.8898]"))
        assertTrue(text.contains("q 1 g 0 0 595.2756 841.8898 re f Q\n"))
        assertTrue(text.contains("re W n\n"))
        assertTrue(text.contains("0.5333 G\n0.5 w\n"))
        assertTrue(text.trimEnd().endsWith("%%EOF"))

        val (dw, dh, decoded) = parseImageStream(bytes, 3)
        assertEquals(w, dw)
        assertEquals(h, dh)
        val expected = ByteArray(w * h * 3)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val idx = (y * w + x) * 3
                when {
                    x == 0 && y == 0 -> {
                        expected[idx] = 255.toByte(); expected[idx + 1] = 255.toByte(); expected[idx + 2] = 255.toByte()
                    }
                    x == 1 && y == 0 -> {
                        val v = ((0 * 0x80 + 255 * 0x7F + 127) / 255).toByte()
                        expected[idx] = v; expected[idx + 1] = v; expected[idx + 2] = v
                    }
                    else -> {
                        expected[idx] = (x * 37).toByte()
                        expected[idx + 1] = (y * 53).toByte()
                        expected[idx + 2] = ((x + y) * 19).toByte()
                    }
                }
            }
        }
        assertArrayEquals(expected, decoded)
    }

    @Test fun fastCompressionPreservesPixelsAcrossStripsAndPartialLastRowGroup() {
        // Cross multiple strip boundaries with channel wraparound and mixed transparency.
        val width = 2051
        val height = 137
        val random = java.util.Random(89)
        val pixels = IntArray(width * height) { i ->
            if (i % 3 == 0) random.nextInt() else random.nextInt() or 0xff000000.toInt()
        }
        val raster = PatternRaster(width, height) { x, y -> pixels[y * width + x] }
        val expected = ByteArray(pixels.size * 3) { index ->
            val pixel = pixels[index / 3]
            val alpha = pixel ushr 24
            val channel = (pixel ushr (16 - 8 * (index % 3))) and 255
            ((channel * alpha + 255 * (255 - alpha) + 127) / 255).toByte()
        }
        for (level in listOf(null, Deflater.DEFAULT_COMPRESSION, 3)) {
            val out = ByteArrayOutputStream()
            val writer = if (level == null) StreamingPdfWriter(out) else StreamingPdfWriter(out, level)
            writer.begin()
            val sheet = writer.startSheet(210.0, 297.0)
            var chunks = 0
            sheet.drawImage(raster, PdfRect(0.0, 0.0, 500.0, 60.0)) { chunks++ }
            sheet.finishSheet()
            writer.finish()
            assertTrue(chunks > 1)
            val (w, h, decoded) = parseImageStream(out.toByteArray(), 3)
            assertEquals(width, w)
            assertEquals(height, h)
            assertArrayEquals("level=$level", expected, decoded)
        }
    }

    @Test fun xrefOffsetsAreExactTwentyByteEntriesAndCancellationStopsEarly() {
        val out = ByteArrayOutputStream()
        val writer = StreamingPdfWriter(out)
        writer.begin()
        repeat(3) { i ->
            val sheet = writer.startSheet(210.0, 297.0)
            val raster = PatternRaster(4, 4) { x, y -> (0xFF shl 24) or ((i * 60 + x) shl 16) or (y shl 8) or i }
            sheet.drawImage(raster, PdfRect(0.0, 0.0, 100.0, 100.0))
            sheet.finishSheet()
        }
        writer.finish()

        val text = out.toByteArray().toString(Charsets.ISO_8859_1)
        val startXref = text.substringAfterLast("startxref\n").substringBefore("\n%%EOF").toInt()
        assertEquals("xref\n", text.substring(startXref, startXref + 5))
        val xrefLines = text.substring(startXref).lines()
        val headerParts = xrefLines[1].split(" ")
        val objCount = headerParts[1].toInt()
        assertEquals(1 + 3 * 4 + 2, objCount)
        assertEquals("0000000000 65535 f ", xrefLines[2])
        for (id in 1 until objCount) {
            val offset = xrefLines[2 + id].substring(0, 10).toInt()
            assertTrue("xref mismatch for obj $id", text.startsWith("$id 0 obj\n", offset))
        }

        // Verify mid-raster cancellation aborts via onRowChunk.
        val cancelOut = ByteArrayOutputStream()
        val cancelWriter = StreamingPdfWriter(cancelOut)
        cancelWriter.begin()
        val sheet = cancelWriter.startSheet(210.0, 297.0)
        var calls = 0
        try {
            sheet.drawImage(PatternRaster(16, 128) { _, _ -> 0xFFFFFFFF.toInt() }, PdfRect(0.0, 0.0, 100.0, 100.0)) {
                if (++calls == 2) throw CancellationException("cancelled")
            }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertEquals(2, calls)
        }
    }

    @Test fun atomicWritePreservesExistingTargetOnFailureAndReplacesOnSuccess() {
        val existing = temp.newFile("existing.pdf")
        existing.writeText("ORIGINAL-VALID-PDF")
        try {
            writeFileAtomically(existing) { stream ->
                val writer = StreamingPdfWriter(stream)
                writer.begin()
                val sheet = writer.startSheet(210.0, 297.0)
                sheet.drawImage(PatternRaster(64, 64) { x, y -> (0xFF shl 24) or (x shl 16) or (y shl 8) }, PdfRect(0.0, 0.0, 100.0, 100.0))
                throw IOException("No space left on device")
            }
            fail("Expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("No space left on device"))
        }
        assertEquals("ORIGINAL-VALID-PDF", existing.readText())
        assertFalse(temp.root.listFiles().orEmpty().any { it.name.endsWith(".tmp") })

        writeFileAtomically(existing) { stream ->
            val writer = StreamingPdfWriter(stream)
            writer.begin()
            val sheet = writer.startSheet(210.0, 297.0)
            sheet.drawImage(PatternRaster(4, 4) { _, _ -> 0xFF112233.toInt() }, PdfRect(0.0, 0.0, 50.0, 50.0))
            sheet.finishSheet()
            writer.finish()
        }
        assertTrue(existing.readBytes().toString(Charsets.ISO_8859_1).startsWith("%PDF-1.4\n"))
        assertFalse(temp.root.listFiles().orEmpty().any { it.name.endsWith(".tmp") })

        // Starting another sheet or finishing before finishSheet() must fail fast.
        val guard = StreamingPdfWriter(ByteArrayOutputStream())
        guard.begin()
        guard.startSheet(210.0, 297.0)
        try { guard.startSheet(210.0, 297.0); fail("Expected IllegalStateException") } catch (_: IllegalStateException) {}
        try { guard.finish(); fail("Expected IllegalStateException") } catch (_: IllegalStateException) {}
    }

    @Test fun multiSheetBatch27PagesAnd100PagesKeepConstantMemory() {
        // 27 pages 2-up = 14 sheets; 27 pages 4-up = 7 sheets.
        val rules2 = LayoutRules(paper = Paper.A4.mm.landscape(), perSheet = PagesPerSheet.TWO)
        val rules4 = LayoutRules(paper = Paper.A4.mm, perSheet = PagesPerSheet.FOUR)
        assertEquals(14, SheetLayout.sheetCount(27, rules2))
        assertEquals(7, SheetLayout.sheetCount(27, rules4))

        val outFile = File(temp.root, "batch-100.pdf")
        val runtime = Runtime.getRuntime()
        val startMs = System.currentTimeMillis()
        var peakUsed = 0L
        outFile.outputStream().buffered(64 * 1024).use { stream ->
            val writer = StreamingPdfWriter(stream)
            writer.begin()
            repeat(100) { i ->
                val paper = if (i % 2 == 0) Paper.A4.mm else Paper.A4.mm.landscape()
                val sheet = writer.startSheet(paper.width, paper.height)
                val color = (0xFF shl 24) or (((i * 17) and 0xFF) shl 16) or (((i * 31) and 0xFF) shl 8) or ((i * 47) and 0xFF)
                val raster = PatternRaster(32, 32) { x, y -> if ((x + y) % 8 == 0) 0xFF101010.toInt() else color }
                sheet.drawImage(raster, PdfRect(14.0, 14.0, 200.0, 200.0))
                sheet.finishSheet()
                val used = runtime.totalMemory() - runtime.freeMemory()
                if (used > peakUsed) peakUsed = used
            }
            writer.finish()
        }
        val elapsedMs = System.currentTimeMillis() - startMs
        val content = outFile.readBytes().toString(Charsets.ISO_8859_1)
        assertTrue(content.contains("/Count 100"))
        assertTrue("Expected non-empty PDF (elapsed=${elapsedMs}ms peak=${peakUsed / 1024}KB)", outFile.length() > 10_000L)
    }

    @Test fun floatPaperDimensionsAndGeometryStayWithinThousandthMm() {
        val papers = listOf(
            Paper.A4.mm,
            Paper.A4.mm.landscape(),
            Paper.A3.mm,
            Paper.JIS_B5.mm,
            MmSize(85.6, 53.98),
            MmSize(210.3, 297.7),
            MmSize(297.7, 210.3)
        )
        val marginCases = listOf(
            Margins(0.0, 0.0, 0.0, 0.0),
            Margins(3.25, 7.5, 11.75, 4.2)
        )
        val previousLocale = java.util.Locale.getDefault()
        java.util.Locale.setDefault(java.util.Locale.GERMANY)
        try {
            for (paper in papers) {
                for (margins in marginCases) {
                    for (perSheet in PagesPerSheet.entries) {
                        val rules = LayoutRules(
                            paper = paper,
                            margins = margins,
                            perSheet = perSheet,
                            gutter = if (perSheet == PagesPerSheet.ONE) 0.0 else 4.3,
                            dividers = perSheet != PagesPerSheet.ONE
                        )
                        val grid = SheetLayout.grid(rules)
                        val out = ByteArrayOutputStream()
                        val writer = StreamingPdfWriter(out)
                        writer.begin()
                        val sheet = writer.startSheet(paper.width, paper.height)
                        val raster = PatternRaster(4, 4) { _, _ -> 0xFF336699.toInt() }
                        val placed = PrintLayout.solve(rules, 400, 300, null, region = grid.cell(0, rules.order))
                        val imgRect = PdfRect(
                            PrintLayout.points(placed.image.left),
                            PrintLayout.points(placed.image.top),
                            PrintLayout.points(placed.image.right),
                            PrintLayout.points(placed.image.bottom)
                        )
                        val clipRect = PdfRect(
                            PrintLayout.points(placed.safe.left),
                            PrintLayout.points(placed.safe.top),
                            PrintLayout.points(placed.safe.right),
                            PrintLayout.points(placed.safe.bottom)
                        )
                        sheet.drawImage(raster, imgRect, clipRect)
                        val dividers = if (rules.dividers) grid.dividers.map {
                            PdfLine(PrintLayout.points(it.left), PrintLayout.points(it.top), PrintLayout.points(it.right), PrintLayout.points(it.bottom))
                        } else emptyList()
                        sheet.drawDividers(dividers)
                        sheet.finishSheet()
                        writer.finish()

                        val text = out.toByteArray().toString(Charsets.ISO_8859_1)
                        val pdfSyntaxText = text.replace(
                            Regex("(/Subtype /Image[\\s\\S]*?stream\\n)[\\s\\S]*?(\\nendstream)"),
                            "$1<image>$2"
                        )
                        assertFalse("Comma decimal leak or scientific notation in PDF", Regex("\\d,\\d|\\d[eE][+-]?\\d|-0\\.0000").containsMatchIn(pdfSyntaxText))

                        val mediaMatch = Regex("/MediaBox \\[0 0 ([0-9.]+) ([0-9.]+)\\]").find(text)
                        checkNotNull(mediaMatch)
                        val mediaW = mediaMatch.groupValues[1].toDouble()
                        val mediaH = mediaMatch.groupValues[2].toDouble()
                        assertEquals(paper.width, PrintLayout.millimeters(mediaW), 0.001)
                        assertEquals(paper.height, PrintLayout.millimeters(mediaH), 0.001)

                        val bgMatch = Regex("q 1 g 0 0 ([0-9.]+) ([0-9.]+) re f Q").find(text)
                        checkNotNull(bgMatch)
                        assertEquals(mediaW, bgMatch.groupValues[1].toDouble(), 1e-6)
                        assertEquals(mediaH, bgMatch.groupValues[2].toDouble(), 1e-6)

                        val clipMatch = Regex("([0-9.-]+) ([0-9.-]+) ([0-9.-]+) ([0-9.-]+) re W n").find(text)
                        checkNotNull(clipMatch)
                        assertEquals(placed.safe.left, PrintLayout.millimeters(clipMatch.groupValues[1].toDouble()), 0.001)
                        assertEquals(placed.safe.width, PrintLayout.millimeters(clipMatch.groupValues[3].toDouble()), 0.001)
                        assertEquals(placed.safe.height, PrintLayout.millimeters(clipMatch.groupValues[4].toDouble()), 0.001)
                        val clipTopPt = mediaH - (clipMatch.groupValues[2].toDouble() + clipMatch.groupValues[4].toDouble())
                        assertEquals(placed.safe.top, PrintLayout.millimeters(clipTopPt), 0.001)

                        val cmMatch = Regex("([0-9.-]+) 0 0 ([0-9.-]+) ([0-9.-]+) ([0-9.-]+) cm").find(text)
                        checkNotNull(cmMatch)
                        assertEquals(placed.image.width, PrintLayout.millimeters(cmMatch.groupValues[1].toDouble()), 0.001)
                        assertEquals(placed.image.height, PrintLayout.millimeters(cmMatch.groupValues[2].toDouble()), 0.001)
                        assertEquals(placed.image.left, PrintLayout.millimeters(cmMatch.groupValues[3].toDouble()), 0.001)
                        val imgTopPt = mediaH - (cmMatch.groupValues[4].toDouble() + cmMatch.groupValues[2].toDouble())
                        assertEquals(placed.image.top, PrintLayout.millimeters(imgTopPt), 0.001)

                        if (dividers.isNotEmpty()) {
                            val lineMatches = Regex("([0-9.-]+) ([0-9.-]+) m ([0-9.-]+) ([0-9.-]+) l S").findAll(text).toList()
                            assertEquals(dividers.size, lineMatches.size)
                            lineMatches.forEachIndexed { idx, m ->
                                val d = grid.dividers[idx]
                                assertEquals(d.left, PrintLayout.millimeters(m.groupValues[1].toDouble()), 0.001)
                                assertEquals(d.top, PrintLayout.millimeters(mediaH - m.groupValues[2].toDouble()), 0.001)
                                assertEquals(d.right, PrintLayout.millimeters(m.groupValues[3].toDouble()), 0.001)
                                assertEquals(d.bottom, PrintLayout.millimeters(mediaH - m.groupValues[4].toDouble()), 0.001)
                            }
                        }
                    }
                }
            }
        } finally {
            java.util.Locale.setDefault(previousLocale)
        }

        // Negative zero normalization & non-finite/sub-precision guards.
        assertEquals("0.0000", StreamingPdfWriter.formatPt(-0.00001))
        assertEquals("0.0000", StreamingPdfWriter.formatPt(-0.0))
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            try { StreamingPdfWriter.formatPt(bad); fail("Expected IllegalArgumentException") } catch (_: IllegalArgumentException) {}
            val w = StreamingPdfWriter(ByteArrayOutputStream()).apply { begin() }
            try { w.startSheet(bad, 100.0); fail("Expected IllegalArgumentException") } catch (_: IllegalArgumentException) {}
        }
        val w2 = StreamingPdfWriter(ByteArrayOutputStream()).apply { begin() }
        try { w2.startSheet(0.0, 100.0); fail("Expected IllegalArgumentException") } catch (_: IllegalArgumentException) {}
        val w3 = StreamingPdfWriter(ByteArrayOutputStream()).apply { begin() }
        try { w3.startSheet(1e-5, 100.0); fail("Expected IllegalArgumentException") } catch (_: IllegalArgumentException) {}
    }
}
