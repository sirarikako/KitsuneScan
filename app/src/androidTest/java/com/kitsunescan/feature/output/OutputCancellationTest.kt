package com.kitsunescan.feature.output

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class OutputCancellationTest {
    @Test fun cancelledSaveReturnsToIdleAndAllowsAnotherSave() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val controller = OutputExportController()
        val target = File.createTempFile("save-test", ".pdf", app.cacheDir)
        try {
            repeat(2) { attempt ->
                val source = File.createTempFile("save-source", ".pdf", app.cacheDir)
                if (attempt == 0) source.writeBytes(ByteArray(1024 * 1024)) else source.writeText("save-$attempt")
                withContext(Dispatchers.Main) {
                    controller.startSafCopy(app, source, Uri.fromFile(target), R.string.output_progress_export_pdf)
                    assertTrue(controller.state.value.busy)
                    if (attempt == 0) controller.cancel()
                }
                val result = withTimeout(5000L) { controller.state.first { !it.busy } }
                assertFalse(source.exists())
                val expected = if (attempt == 0) R.string.output_cancelled else R.string.output_saved
                assertEquals(app.getString(expected), result.status)
            }
            assertEquals("save-1", target.readText())
        } finally {
            target.delete()
        }
    }
}
