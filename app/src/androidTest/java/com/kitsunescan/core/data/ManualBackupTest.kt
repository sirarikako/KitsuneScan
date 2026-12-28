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

    @Test fun interruptedRestoreReopensRoomAndReclaimsOnlyReservedFiles() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "restore-" + UUID.randomUUID()
        val root = File(context.cacheDir, name)
        val ids = List(3) { UUID.randomUUID().toString() }
        val moved = File(root, "assets/" + ids[0])
        val blocked = File(root, "assets/" + ids[1])
        val unknown = File(root, "assets/" + UUID.randomUUID())
        fun open() = Room.databaseBuilder(context, ScanDatabase::class.java, name).build()
        try {
            val first = open()
            try {
                val backup = ManualBackup(context, first, root)
                backup.reserveDestinations(ids)
                moved.writeBytes(byteArrayOf(1))
                check(blocked.mkdir())
                // Third file was never moved. An unrelated unregistered file must survive.
                unknown.writeBytes(byteArrayOf(2))
                val gc = AssetGarbageCollector(first, AssetStore(first, root)) { emptySet() }
                gc.drain()
                assertTrue(moved.isFile)
                assertEquals("RESTORE_PENDING", first.assets().get(ids[0])?.state)
            } finally {
                first.close()
            }
            val db = open()
            try {
                val gc = AssetGarbageCollector(db, AssetStore(db, root)) { emptySet() }
                gc.markAtStartup()
                gc.drain()
                assertFalse(moved.exists())
                assertNull(db.assets().get(ids[0]))
                assertNull(db.assets().get(ids[2]))
                assertEquals("GC_PENDING", db.assets().get(ids[1])?.state)
                check(blocked.delete())
                gc.markAtStartup()
                gc.drain()
                assertNull(db.assets().get(ids[1]))
                assertArrayEquals(byteArrayOf(2), unknown.readBytes())
            } finally {
                db.close()
            }
        } finally {
            context.deleteDatabase(name)
            root.deleteRecursively()
        }
        Unit
    }

    @Test fun restoreReservationRejectsExistingFilesAndRollsBackAcrossChunks() = fixture { context, root, db ->
        val backup = ManualBackup(context, db, root)
        val unknown = File(root, "assets/" + UUID.randomUUID())
        check(unknown.parentFile!!.mkdirs())
        unknown.writeBytes(byteArrayOf(3))
        assertTrue(runCatching { backup.reserveDestinations(listOf(unknown.name)) }.isFailure)
        val ids = List(500) { UUID.randomUUID().toString() }
        assertTrue(runCatching { backup.reserveDestinations(ids + ids.first()) }.isFailure)
        assertNull(db.assets().get(ids.first()))
        assertNull(db.assets().get(unknown.name))
        assertArrayEquals(byteArrayOf(3), unknown.readBytes())
    }

    @Test fun settingsOnlyPreservesDocumentSizesAndRejectsTruncation() = fixture { context, root, db ->
        val ui = context.getSharedPreferences("scan_ui", 0)
        val lighting = """{"STRENGTH":63}"""
        ui.edit().putString("card_lighting_v1", lighting).commit()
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
        assertEquals(lighting, ui.getString("card_lighting_v1", null))
        assertEquals("new", output.getString("size:local", null))
    }

    @Test fun restoreDropsEmptyEditorLocksAndPreservesChangedDrafts() = fixture { context, root, db ->
        val repo = DocumentRepository(db)
        val doc = repo.createDocument("drafts")
        val asset = AssetStore(db, root).ingest("PDF") { byteArrayOf(1, 2).inputStream() }
        val clean = repo.beginDraft(repo.appendPage(doc.id, asset.id, 100, 200, 0).id)
        val dirty = repo.beginDraft(repo.appendPage(doc.id, asset.id, 100, 200, 1).id)
        repo.savePhysicalSize(dirty, com.kitsunescan.engine.output.MmSize(80.0, 160.0))
        repo.finishDocument(doc.id)
        val backup = ManualBackup(context, db, root)
        val bytes = ByteArrayOutputStream().also { backup.export(true, it) }.toByteArray()
        backup.prepare(bytes.inputStream()).install()
        val restored = repo.observeDocuments().first().single { it.id != doc.id }
        val pages = repo.pages(restored.id)
        assertFalse(repo.hasActiveDraft(pages.first().id))
        assertTrue(repo.hasActiveDraft(pages.last().id))
        assertEquals(clean, db.documents().draft(clean.pageId))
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
        val gc = AssetGarbageCollector(db, store) { emptySet() }
        gc.markAtStartup()
        gc.drain()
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

    @Test fun replaceRollsBackOnInsertFailureAndRejectsStaleConfirmation() = fixture { context, root, db ->
        val store = AssetStore(db, root)
        val repo = DocumentRepository(db)
        val output = context.getSharedPreferences("output_settings_v1", 0)
        val original = repo.createDocument("Saved")
        val source = store.ingest("IMAGE") { byteArrayOf(1, 2).inputStream() }
        val page = repo.appendPage(original.id, source.id, 40, 60)
        repo.finishDocument(original.id)
        val size = """{"w":90,"h":120}"""
        output.edit().putString("size:${original.id}", size).commit()
        val backup = ManualBackup(context, db, root, repo)
        val bytes = ByteArrayOutputStream().also { backup.export(true, it) }.toByteArray()
        val stale = backup.prepare(bytes.inputStream())
        val extra = repo.createDocument("Not in backup")
        repo.finishDocument(extra.id)
        output.edit().putString("size:${extra.id}", size).commit()
        assertTrue(runCatching { stale.install(RestoreMode.REPLACE) }.exceptionOrNull() is EditConflictException)

        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER fail_restore BEFORE INSERT ON pages BEGIN SELECT RAISE(ABORT,'test'); END")
        val failed = backup.prepare(bytes.inputStream())
        assertTrue(runCatching { failed.install(RestoreMode.REPLACE) }.isFailure)
        assertNotNull(db.documents().head(page.id))
        assertNotNull(db.documents().document(extra.id))
        assertTrue(output.contains("size:${extra.id}"))
        sql.execSQL("DROP TRIGGER fail_restore")
        val gc = AssetGarbageCollector(db, store) { emptySet() }
        gc.drain()
        assertEquals(listOf(source.id), File(root, "assets").list()?.toList())
        assertEquals("READY", db.assets().get(source.id)?.state)

        val pending = backup.prepare(bytes.inputStream())
        assertEquals(2, pending.localCount)
        pending.install(RestoreMode.REPLACE)
        gc.markAtStartup()
        gc.drain()
        assertNull(db.assets().get(source.id))
        assertFalse(File(root, "assets/" + source.id).exists())
        val restored = db.documents().savedForRestore().single()
        val replacement = db.documents().pages(restored.id).single().sourceAssetId
        assertArrayEquals(byteArrayOf(1, 2), store.openVerified(replacement).use { it.readBytes() })
        assertEquals("Saved", restored.name)
        assertNull(db.documents().head(page.id))
        assertFalse(output.contains("size:${original.id}"))
        assertFalse(output.contains("size:${extra.id}"))
        assertEquals(size, output.getString("size:${restored.id}", null))
        assertNotNull(db.documents().head(db.documents().pages(restored.id).single().id))
    }
}
