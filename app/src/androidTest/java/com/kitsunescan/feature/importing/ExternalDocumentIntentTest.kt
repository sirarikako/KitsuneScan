package com.kitsunescan.feature.importing

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kitsunescan.engine.ai.BatchRestorationService
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExternalDocumentIntentTest {
    private val first = Uri.parse("content://photos/first")
    private val second = Uri.parse("content://photos/second")
    private val third = Uri.parse("content://photos/third")
    private val pdf = Uri.parse("content://files/book.pdf")

    private fun parse(intent: Intent) = ExternalDocumentIntent.parse(intent)

    @Test fun singleSendAndViewSupportImagesAndPdf() {
        for ((uri, mime, kind) in listOf(Triple(first, "image/png", "IMAGE"), Triple(pdf, "application/pdf", "PDF"))) {
            val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            assertEquals(listOf(uri), parse(send).uris)
            assertEquals(kind, parse(view).kind)
            assertEquals(listOf(uri), parse(view).uris)
            assertEquals(listOf(uri), parse(Intent(Intent.ACTION_SEND).setType(mime).apply {
                clipData = ClipData.newRawUri("document", uri)
            }).uris)
        }
    }

    @Test fun multiplePreservesStreamOrderAndAppendsUniqueClipAndDataEntries() {
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setDataAndType(third, "image/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(second, first, second))
            .apply {
                clipData = ClipData.newRawUri("images", first).apply { addItem(ClipData.Item(third)) }
            }
        assertEquals(listOf(second, first, third), parse(intent).uris)
        intent.removeExtra(Intent.EXTRA_STREAM)
        assertEquals(listOf(first, third), parse(intent).uris)
    }

    @Test fun rejectsInvalidActionMimeSchemeMissingPayloadAndOverLimit() {
        val inferred = parse(Intent(Intent.ACTION_VIEW, first))
        assertNull(inferred.kind)
        assertEquals(listOf(first), inferred.uris)
        val invalid = listOf(
            Intent(Intent.ACTION_EDIT).setDataAndType(first, "image/png"),
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, first),
            Intent(Intent.ACTION_SEND).setType("image/png"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("https://example.org/photo"), "image/png"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file:///data/example.png"), "image/png"),
            Intent(Intent.ACTION_SEND_MULTIPLE).setType("application/pdf")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(pdf, pdf)),
            Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first, pdf)),
            Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM,
                    ArrayList((0..50).map { Uri.parse("content://photos/$it") }))
        )
        invalid.forEach { assertThrows(IllegalArgumentException::class.java) { parse(it) } }
    }

    @Test fun batchNotificationDoesNotEnterDocumentParser() {
        val notification = Intent().putExtra(BatchRestorationService.EXTRA_OPEN_JOB_ID, "test-job")
        assertFalse(ExternalDocumentIntent.handles(notification))
        assertThrows(IllegalArgumentException::class.java) { parse(notification) }
    }
}
