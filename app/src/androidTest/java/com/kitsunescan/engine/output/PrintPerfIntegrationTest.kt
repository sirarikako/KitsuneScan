package com.kitsunescan.engine.output

import android.content.Context
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.data.EditRevisionRow
import com.kitsunescan.core.data.GeometryRow
import com.kitsunescan.core.data.PageRow
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.engine.renderer.PageRenderer
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class PrintPerfIntegrationTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun samplePages(count: Int, perSheet: PagesPerSheet): List<OutputPage> {
        val rules = LayoutRules(
            paper = if (perSheet == PagesPerSheet.TWO) Paper.A4.mm.landscape() else Paper.A4.mm,
            perSheet = perSheet,
            mode = PrintMode.FIT
        )
        return (0 until count).map { i ->
            val p = PageRow("secret-page-id-$i", "secret-doc-id", i, "secret-asset-$i")
            val r = EditRevisionRow("secret-rev-$i", p.id, "secret-geo-$i", null, null, null, 0)
            val g = GeometryRow("secret-geo-$i", p.id, 1000, 1400, "{}", 210.0, 297.0, "USER_CONFIRMED")
            OutputPage(RenderSnapshot(p, r, g, null, null, null), rules)
        }
    }

    private fun makeAttrs(colorMode: Int = PrintAttributes.COLOR_MODE_COLOR): PrintAttributes =
        PrintAttributes.Builder()
            .setMediaSize(PrintAttributes.MediaSize.ISO_A4.asLandscape())
            .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
            .setResolution(PrintAttributes.Resolution("r", "r", 300, 300))
            .setColorMode(colorMode)
            .build()

    private class FakeExporter(private val delayMs: Long = 0L) : PdfExporter {
        val writes = AtomicInteger(0)
        override suspend fun write(pages: List<OutputPage>, target: File, systemMargins: Margins, progress: (Int, Int) -> Unit) {
            writes.incrementAndGet()
            if (delayMs > 0L) delay(delayMs)
            target.writeText("%PDF-1.4\n%%EOF\n")
            pages.indices.forEach { progress(it + 1, pages.size) }
        }
        override suspend fun calibration(rules: LayoutRules, target: File, systemMargins: Margins) {
            target.writeText("%PDF-1.4\n%%EOF\n")
        }
    }

    private fun runLayout(adapter: ScanPrintAdapter, old: PrintAttributes?, new: PrintAttributes): Pair<PrintDocumentInfo, Boolean> {
        val latch = CountDownLatch(1)
        var out: Pair<PrintDocumentInfo, Boolean>? = null
        var failure: CharSequence? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            adapter.handleLayout(
                oldAttributes = old,
                newAttributes = new,
                cancellationSignal = CancellationSignal(),
                finished = { info, changed ->
                    out = info to changed
                    latch.countDown()
                },
                failed = { error ->
                    failure = error
                    latch.countDown()
                },
                cancelled = {
                    failure = "CANCELLED"
                    latch.countDown()
                }
            )
        }
        assertTrue("onLayout timed out", latch.await(10, TimeUnit.SECONDS))
        assertTrue("Unexpected layout failure: $failure", failure == null)
        return checkNotNull(out)
    }

    @Test fun scanPrintAdapterRecordsLayoutDiffsDuplicateWritesCancellationAndNoSensitiveData() = runBlocking {
        val logs = mutableListOf<String>()
        val pages = samplePages(6, PagesPerSheet.TWO)
        val adapter = ScanPrintAdapter(
            context = context,
            name = "MyPrivateExam.pdf",
            exporter = FakeExporter(),
            pages = pages,
            calibrationRules = null,
            problemLabel = { com.kitsunescan.R.string.output_failed }
        )
        val session = PrintPerfSession(
            sessionId = 42,
            pageCount = 6,
            perSheet = 2,
            sheetCount = 3,
            clockNanos = { android.os.SystemClock.elapsedRealtimeNanos() },
            sink = { logs.add(it) },
            heapProvider = { PrintPerfLog.heapSnapshot() }
        )
        adapter.setPerfSessionForTest(session)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { adapter.onStart() }

        val a1 = makeAttrs(PrintAttributes.COLOR_MODE_COLOR)
        val a2 = makeAttrs(PrintAttributes.COLOR_MODE_MONOCHROME)
        val (info1, changed1) = runLayout(adapter, null, a1)
        assertEquals(3, info1.pageCount)
        assertTrue(changed1)
        val (_, changed2) = runLayout(adapter, a1, a1)
        assertFalse(changed2)
        val (_, changed3) = runLayout(adapter, a1, a2)
        // Current contract behavior is preserved while contentChanged=false is logged for diagnosis.
        assertTrue(changed3)

        fun writeRanges(ranges: Array<PageRange>, cancelImmediately: Boolean = false): String {
            val outFile = File.createTempFile("pp-test-", ".pdf", context.cacheDir)
            val latch = CountDownLatch(1)
            var status = "NONE"
            val signal = CancellationSignal()
            if (cancelImmediately) signal.cancel()
            try {
                val pfd = ParcelFileDescriptor.open(
                    outFile,
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY
                )
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    adapter.handleWrite(
                        ranges = ranges,
                        destination = pfd,
                        cancellationSignal = signal,
                        finished = {
                            status = "SUCCESS"
                            latch.countDown()
                        },
                        failed = { error ->
                            status = "FAILED:$error"
                            latch.countDown()
                        },
                        cancelled = {
                            status = "CANCELLED"
                            latch.countDown()
                        }
                    )
                }
                assertTrue("onWrite timed out", latch.await(15, TimeUnit.SECONDS))
                return status
            } finally {
                outFile.delete()
            }
        }

        assertEquals("SUCCESS", writeRanges(arrayOf(PageRange.ALL_PAGES)))
        assertEquals("SUCCESS", writeRanges(arrayOf(PageRange.ALL_PAGES)))
        assertEquals("SUCCESS", writeRanges(arrayOf(PageRange(0, 0), PageRange(2, 2))))
        assertEquals("CANCELLED", writeRanges(arrayOf(PageRange(1, 1)), cancelImmediately = true))
        InstrumentationRegistry.getInstrumentation().runOnMainSync { adapter.onFinish() }

        val joined = logs.joinToString("\n")
        assertTrue(joined, joined.contains("session=42 START pages=6 perSheet=2 sheets=3"))
        assertTrue(joined, joined.contains("attrDiff=none") && joined.contains("contentChanged=false"))
        assertTrue(joined, joined.contains("attrDiff=color") && joined.contains("contentChanged=false changed=true"))
        assertTrue(joined, joined.contains("sameAsWrite=1"))
        assertTrue(joined, joined.contains("result=CANCELLED"))
        assertTrue(joined, joined.contains("session=42 FINISH layouts=3 repeatLayouts=1 writes=4 success=3 cancelled=1 failed=0"))
        // Strict privacy check: no doc title, page ID, asset ID, or file path.
        for (secret in listOf("MyPrivateExam", "secret-page-id", "secret-doc-id", "secret-asset", "secret-rev", "secret-geo", context.cacheDir.path)) {
            assertFalse("Sensitive data leaked in KitsunePrintPerf log: $secret", joined.contains(secret))
        }
    }

    @Test fun nativePdfExporterReportsPerPageAndFinalizeTimingsWithoutDoubleCounting() = runBlocking {
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, com.kitsunescan.core.data.ScanDatabase::class.java).build()
        val root = File(context.cacheDir, "pp-store-" + java.util.UUID.randomUUID()).apply { mkdirs() }
        val target = File.createTempFile("pp-native-", ".pdf", context.cacheDir)
        try {
            val store = com.kitsunescan.core.storage.AssetStore(db, root)
            val repo = com.kitsunescan.core.data.DocumentRepository(db) { MmSize(100.0, 140.0) }
            val renderer = PageRenderer(store)
            val doc = repo.createDocument("SecretPrintPerfDoc")
            val bmpBytes = java.io.ByteArrayOutputStream().use { out ->
                val bmp = android.graphics.Bitmap.createBitmap(120, 160, android.graphics.Bitmap.Config.ARGB_8888)
                try {
                    bmp.eraseColor(android.graphics.Color.WHITE)
                    check(bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
                } finally { bmp.recycle() }
                out.toByteArray()
            }
            val importer = com.kitsunescan.feature.importing.ImportCoordinator(db, store, repo)
            repeat(4) { importer.import(doc.id, "IMAGE") { java.io.ByteArrayInputStream(bmpBytes) } }
            val rules = LayoutRules(paper = Paper.A4.mm, perSheet = PagesPerSheet.FOUR, mode = PrintMode.FIT)
            val pages = repo.outputSnapshots(doc.id).map { OutputPage(it, rules) }

            val logs = mutableListOf<String>()
            val session = PrintPerfSession(99, 4, 4, 1, { android.os.SystemClock.elapsedRealtimeNanos() }, { logs.add(it) })
            val handle = session.beginWrite("[ALL_PAGES]", listOf(0), listOf(0, 1, 2, 3), null, false)
            NativePdfExporter(renderer).writeTracked(pages, target, perfSink = handle)
            session.finishWrite(handle, PrintWriteResult.SUCCESS, "[0]", target.length())
            session.onFinish()
            assertEquals(4, handle.renderedCount)
            assertTrue(logs.any { it.contains("page=1 px=120x160") })
            assertTrue(logs.any { it.contains("page=4 px=120x160") })
            assertTrue(logs.any { it.contains("result=SUCCESS") })
            assertTrue(logs.last().contains("rendered=4 repeated=0"))
            assertFalse(logs.joinToString("\n").contains("SecretPrintPerfDoc"))
        } finally {
            target.delete()
            db.close()
            root.deleteRecursively()
        }
    }
}
