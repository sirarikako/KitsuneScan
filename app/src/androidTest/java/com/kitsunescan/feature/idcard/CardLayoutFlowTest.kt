package com.kitsunescan.feature.idcard

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.print.PrintAttributes
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.intent.IntentCallback
import androidx.test.runner.intent.IntentMonitorRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.output.*
import com.kitsunescan.feature.awaitScreenshotFrames
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CardLayoutFlowTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val data get() = runBlocking { ScanData.get(app) }
    private var doc = ""
    private var ids = emptyList<String>()
    private val artifacts = File(app.cacheDir, "comparison-screenshots")
    private val capture get() = InstrumentationRegistry.getArguments().getString("comparisonScreenshots") == "true"

    // Deliberately non-personal synthetic test charts, with a corner orientation fiducial.
    private fun chart(index: Int): ByteArray {
        val portrait = index == 1
        val w = if (portrait) 540 else 856
        val h = if (portrait) 856 else 540
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            if (portrait) { canvas.translate(0f, h.toFloat()); canvas.rotate(-90f) }
            canvas.drawColor(listOf(0xffc7def5.toInt(), 0xffc4e7d8.toInt(), 0xfff7d5af.toInt())[index])
            val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff203549.toInt() }
            canvas.drawRect(0f, 0f, 48f, 48f, ink)
            ink.textSize = 38f
            canvas.drawText("TEST CHART   /   0" + (index + 1), 65f, 110f, ink)
            ink.textSize = 26f
            canvas.drawText("KitsuneScan    •    SAMPLE ONLY", 65f, 475f, ink)
            for (x in 0..8) {
                ink.color = Color.rgb(40 + x * 19, 98 + x * 13, 170 - x * 9)
                canvas.drawRect(65f + x * 82, 370f, 132f + x * 82, 410f, ink)
            }
            return ByteArrayOutputStream().use {
                check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally { bmp.recycle() }
    }

    private fun seed(count: Int) = runBlocking {
        val source = data
        doc = source.documents.createDocument("Sample charts").id
        repeat(count) { i ->
            val png = chart(i)
            source.importer.import(doc, "IMAGE") { ByteArrayInputStream(png) }
        }
        ids = source.documents.pages(doc).map { it.id }
    }

    @After fun cleanup() {
        if (doc.isNotBlank()) runBlocking { data.documents.deleteDocuments(setOf(doc)) }
    }

    private fun await(tag: String) {
        ui.waitUntil(30_000) { ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun click(tag: String) {
        await(tag)
        ui.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick) { it() }
    }

    private fun shot(name: String, tag: String) {
        if (!capture) return
        ui.onNodeWithTag(tag).performScrollTo()
        ui.waitForIdle()
        ui.awaitScreenshotFrames(name)
        artifacts.mkdirs()
        val bmp = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(artifacts, "$name.png").outputStream().use { check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bmp.recycle() }
    }

    private fun checkPage(side: Side, number: Int) {
        val label = app.getString(if (side == Side.FRONT) R.string.card_front else R.string.card_back)
        ui.onNodeWithTag("card-$side-label").assertTextEquals(app.getString(R.string.card_page, label, number))
    }

    @Test fun selectionReplacementSwapAndNoSourceMutation() {
        seed(3)
        val before = runBlocking { data.documents.outputSnapshots(doc) }
        click("document-$doc")
        await("page-" + ids[2])
        ui.onNodeWithTag("page-" + ids[2]).performSemanticsAction(SemanticsActions.OnLongClick)
        click("page-" + ids[1])
        click("selection-more")
        click("card-layout-open")
        await("card-save")
        checkPage(Side.FRONT, 2)
        checkPage(Side.BACK, 3)
        click("card-FRONT-rotate")
        ui.onNodeWithTag("card-save").assertIsNotEnabled()
        click("card-swap")
        checkPage(Side.FRONT, 3)
        checkPage(Side.BACK, 2)
        click("card-BACK-rotate")
        await("card-save")
        click("card-FRONT")
        await("card-pick-" + ids[0])
        ui.onNodeWithTag("card-pick-" + ids[1]).assertIsNotEnabled()
        click("card-pick-" + ids[0])
        await("card-save")
        checkPage(Side.FRONT, 1)
        click("card-FRONT-remove")
        ui.onNodeWithTag("card-save").assertIsEnabled()
        click("card-FRONT")
        click("card-pick-" + ids[2])
        await("card-save")
        checkPage(Side.FRONT, 3)
        click("card-back")
        await("selection-close")
        assertEquals(before, runBlocking { data.documents.outputSnapshots(doc) })
    }

    @Test fun onePageKeepsItsBackSlotAndRejectsPrinterReflow() {
        seed(1)
        click("document-$doc")
        await("page-" + ids[0])
        click("document-more")
        click("card-layout-open")
        await("card-save")
        checkPage(Side.FRONT, 1)
        ui.onNodeWithTag("card-BACK-rotate").assertIsNotEnabled()
        click("card-swap")
        checkPage(Side.BACK, 1)
        val face = Face(ids.single(), 856, 540)
        val plan = CardPlan(Faces(back = face), Paper.A6.mm, emptyList())
        val driver = PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A6)
            .setMinMargins(PrintAttributes.Margins(0, 236, 0, 157)).build()
        assertNull(plan.checkPrinter(driver))
        assertEquals(LayoutProblem.MARGINS, plan.copy(faces = Faces(face)).checkPrinter(driver))
        assertEquals(LayoutProblem.PAPER_CHANGED, plan.checkPrinter(ScanPrintAdapter.attributes(Paper.A4.mm)))
        assertEquals(LayoutProblem.PAPER_CHANGED, plan.checkPrinter(ScanPrintAdapter.attributes(Paper.A6.mm.landscape())))
        val bytes = runBlocking {
            val page = data.documents.outputSnapshots(doc).single()
            ByteArrayOutputStream().use {
                CardArtwork(data.renderer, plan, mapOf(face.id to page)).png(it)
                it.toByteArray()
            }
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        try {
            assertEquals(Color.WHITE, bmp.getPixel(bmp.width / 2, rasterPixels(30.0)))
            assertNotEquals(Color.WHITE, bmp.getPixel(bmp.width / 2, rasterPixels(114.0)))
        } finally { bmp.recycle() }
    }

    @Test fun portraitWatermarkAndSharedFiles() {
        seed(2)
        val before = runBlocking { data.documents.outputSnapshots(doc) }
        click("document-$doc")
        await("page-" + ids[0])
        click("document-more")
        click("card-layout-open")
        await("card-save")
        checkPage(Side.FRONT, 1)
        checkPage(Side.BACK, 2)
        shot("s38-off", "card-FRONT-label")
        shot("s38-off-options", "card-mark")
        click("card-mark")
        shot("s38-on", "card-limit")
        click("card-limit")
        ui.onNodeWithTag("card-purpose").performScrollTo().performTextInput("测试")
        ui.onNodeWithTag("card-purpose").assertTextContains("测试").performImeAction()
        ui.waitForIdle()
        ui.onNodeWithTag("card-purpose").assertIsNotFocused().assertTextContains("测试")
        shot("s38-purpose", "card-purpose")
        shot("s38-marked", "card-FRONT-label")
        val captured = CopyOnWriteArrayList<Intent>()
        val callback = IntentCallback { if (it.action == Intent.ACTION_CHOOSER) captured += it }
        val monitor = instrumentation.addMonitor(IntentFilter(Intent.ACTION_CHOOSER),
            Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true)
        IntentMonitorRegistry.getInstance().addIntentCallback(callback)
        try {
            for ((index, format) in listOf("PNG", "PDF").withIndex()) {
                click("card-share")
                click("card-share-$format")
                ui.waitUntil(40_000) { captured.size > index }
                val send = checkNotNull(captured[index].getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
                assertEquals(if (index == 0) "image/png" else "application/pdf", send.type)
                assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                val uri = checkNotNull(send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
                artifacts.mkdirs()
                val file = File(artifacts, "s38-test." + format.lowercase())
                checkNotNull(app.contentResolver.openInputStream(uri)).use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
                if (index == 0) verifyPng(file) else verifyPdf(file)
                if (!capture) file.delete()
            }
        } finally {
            IntentMonitorRegistry.getInstance().removeIntentCallback(callback)
            instrumentation.removeMonitor(monitor)
        }
        click("card-back")
        await("document-more")
        assertEquals(before, runBlocking { data.documents.outputSnapshots(doc) })
    }

    private fun verifyPng(file: File) {
        val bmp = BitmapFactory.decodeFile(file.path)
        try {
            assertEquals(2480, bmp.width)
            assertEquals(3508, bmp.height)
            checkPositions(bmp)
        } finally { bmp.recycle() }
        val header = file.inputStream().use { it.readNBytes(512) }
        val start = String(header, Charsets.ISO_8859_1).indexOf("pHYs")
        assertTrue(start > 0)
        val chunk = java.nio.ByteBuffer.wrap(header, start + 4, 9)
        assertEquals(11811, chunk.int)
        assertEquals(11811, chunk.int)
        assertEquals(1, chunk.get().toInt())
    }

    private fun verifyPdf(file: File) {
        PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
            assertEquals(1, pdf.pageCount)
            pdf.openPage(0).use { page ->
                assertEquals(595, page.width)
                assertEquals(842, page.height)
                val bmp = Bitmap.createBitmap(2480, 3508, Bitmap.Config.ARGB_8888)
                try {
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                    checkPositions(bmp)
                } finally { bmp.recycle() }
            }
        }
    }

    private fun checkPositions(bmp: Bitmap) {
        fun marked(x: Double, y: Double) = bmp.getPixel(rasterPixels(x), rasterPixels(y)) != Color.WHITE
        for (top in listOf(79.52, 163.50)) {
            assertFalse(marked(61.7, top + 22))
            assertTrue(marked(62.7, top + 22))
            assertTrue(marked(147.3, top + 22))
            assertFalse(marked(148.3, top + 22))
            assertFalse(marked(105.0, top - .5))
            assertTrue(marked(105.0, top + .5))
            assertTrue(marked(105.0, top + 53.48))
            assertFalse(marked(105.0, top + 54.48))
            // Both charts, including portrait input 2, have the fiducial at top left.
            assertTrue(Color.red(bmp.getPixel(rasterPixels(64.2), rasterPixels(top + 2))) < 80)
        }
    }
}
