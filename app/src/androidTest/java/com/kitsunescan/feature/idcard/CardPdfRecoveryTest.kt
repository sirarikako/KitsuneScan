package com.kitsunescan.feature.idcard

import android.content.*
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.R
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CardPdfRecoveryTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = Files.createTempDirectory(app.cacheDir.toPath(), "card-recovery").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val provider = ProbeProvider()
    private val context = object : ContextWrapper(app) {
        override fun getCacheDir(): File = dir
        override fun getContentResolver(): ContentResolver = ContentResolver.wrap(provider)
    }

    @After fun cleanup() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private class ProbeProvider : ContentProvider() {
        var probe: () -> Cursor? = { null }
        var queries = 0
        var writes = 0
        var deletes = 0
        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/pdf"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
            queries++
            return probe()
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
            if (mode != "r") writes++
            throw java.io.FileNotFoundException("test")
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            deletes++
            return 0
        }
    }

    private fun temp() = File.createTempFile("s38-save-", ".pdf", dir)
    private fun restore(file: File) = CardPdfSave(context, scope, SavedStateHandle(mapOf("cardPdfPicker" to file.name)))

    @Test fun providerFailureOrUncertainSizeNeverTruncatesOrDeletesTheDestination() = runBlocking {
        fun size(value: Any?) = MatrixCursor(arrayOf(OpenableColumns.SIZE)).apply { addRow(arrayOf(value)) }
        val probes = listOf<() -> Cursor?>(
            { throw SecurityException("provider denied the metadata query") }, { null },
            { MatrixCursor(arrayOf(OpenableColumns.SIZE)) }, { size(null) }, { size(-1L) },
            { size("not a number") }, { size(1024L) }
        )
        for (probe in probes) {
            provider.probe = probe
            val file = temp()
            val save = withContext(Dispatchers.Main.immediate) {
                restore(file).also { it.result(Uri.parse("content://s38.test/output")) }
            }
            withTimeout(10_000) { while (withContext(Dispatchers.Main) { save.busy }) yield() }
            assertEquals(R.string.card_check_file, save.notice)
            assertFalse(file.exists())
        }
        assertEquals(probes.size, provider.queries)
        assertEquals(0, provider.writes)
        assertEquals(0, provider.deletes)
    }

    @Test fun recoveryPreservesActiveAndRestoredPickerFilesUntilRelease() {
        val expired = System.currentTimeMillis() - 25 * 60 * 60 * 1000L
        val active = CardPdfTemps.create(dir)
        try {
            val picker = temp()
            val inactive = temp()
            val foreign = File(dir, "s38-save-report.pdf").apply { writeText("unrelated") }
            val fresh = temp()
            for (file in listOf(active, picker, inactive, foreign)) assertTrue(file.setLastModified(expired))
            val save = runBlocking(Dispatchers.Main) { restore(picker) }
            assertTrue(save.busy)
            CardPdfTemps.recover(dir)
            assertFalse(inactive.exists())
            assertTrue(active.exists())
            assertTrue(picker.exists())
            assertTrue(fresh.exists())
            assertTrue(foreign.exists())
            runBlocking(Dispatchers.Main) { save.result(null) }
            assertFalse(picker.exists())
            assertFalse(save.busy)
        } finally { CardPdfTemps.release(active) }
        assertFalse(active.exists())
    }
}
