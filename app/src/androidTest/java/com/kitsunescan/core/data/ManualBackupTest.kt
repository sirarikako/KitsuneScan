package com.kitsunescan.core.data

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.storage.AssetStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream

class ManualBackupTest {
    private fun fixture(test: suspend (Context, File, ScanDatabase) -> Unit) = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = UUID.randomUUID().toString()
        val names = mutableSetOf<String>()
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences((prefix + name).also { names.add(it) }, mode)
        }
        val root = File(app.cacheDir, prefix)
        val db = Room.inMemoryDatabaseBuilder(app, ScanDatabase::class.java).build()
        try {
            test(context, root, db)
        } finally {
            db.close()
            root.deleteRecursively()
            names.forEach { app.deleteSharedPreferences(it) }
        }
    }

    @Test fun settingsOnlyPreservesDocumentSizesAndRejectsTruncation() = fixture { context, root, db ->
        val ui = context.getSharedPreferences("scan_ui", 0)
        val output = context.getSharedPreferences("output_settings_v1", 0)
        ui.edit().putString("theme_mode", "DARK").putString("secret", "excluded").commit()
        output.edit().putString("size:local", "old").commit()
        val backup = ManualBackup(context, db, root)
        val bytes = ByteArrayOutputStream().also { backup.export(false, it) }.toByteArray()
        ZipInputStream(bytes.inputStream()).use { zip ->
            assertEquals("kitsunescan-v1.json", zip.nextEntry.name)
            assertEquals("settings.json", zip.nextEntry.name)
            val settings = zip.readBytes().decodeToString()
            assertFalse(settings.contains("secret"))
            assertFalse(settings.contains("size:local"))
            assertNull(zip.nextEntry)
        }
        output.edit().putString("size:local", "new").commit()
        ui.edit().clear().commit()
        assertTrue(runCatching { backup.prepare(bytes.copyOf(bytes.size / 2).inputStream()) }.isFailure)
        val pending = backup.prepare(bytes.inputStream())
        assertFalse(pending.full)
        assertFalse(ui.contains("theme_mode"))
        pending.install()
        assertEquals("DARK", ui.getString("theme_mode", null))
        assertEquals("new", output.getString("size:local", null))
    }

    @Test fun fullRestoreCopiesSharedPdfAndKeepsOriginal() = fixture { context, root, db ->
        val store = AssetStore(db, root)
        val repo = DocumentRepository(db)
        val doc = repo.createDocument("Two pages")
        val bytes = byteArrayOf(1, 2, 3, 4)
        val asset = store.ingest("PDF") { bytes.inputStream() }
        repeat(2) { repo.appendPage(doc.id, asset.id, 100, 200, it) }
        repo.finishDocument(doc.id)
        val backup = ManualBackup(context, db, root)
        val archive = ByteArrayOutputStream().also { backup.export(true, it) }.toByteArray()
        backup.prepare(archive.inputStream()).close()
        assertEquals(1, repo.observeDocuments().first().size)
        repeat(2) {
            val pending = backup.prepare(archive.inputStream())
            assertEquals(1, pending.count)
            assertEquals(2, pending.install().size)
        }
        val documents = repo.observeDocuments().first()
        assertEquals(3, documents.size)
        val sources = documents.map { document ->
            val pages = db.documents().pages(document.id)
            assertEquals(listOf(0, 1), pages.map { it.pdfPageIndex })
            pages.forEach { assertNotNull(db.documents().head(it.id)) }
            pages.map { it.sourceAssetId }.distinct().single()
        }
        assertEquals(3, sources.distinct().size)
        assertTrue(asset.id in sources)
        sources.forEach { id -> store.openVerified(id).use { assertArrayEquals(bytes, it.readBytes()) } }
    }
}
