package com.kitsunescan.core.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.storage.AssetStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DataStorageTest {
    private lateinit var db: ScanDatabase
    private lateinit var root: File
    private lateinit var store: AssetStore
    private lateinit var repo: DocumentRepository
    private val bytes = "test bytes (storage protocol, not a decoded image)".toByteArray()

    @Before fun setup() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, ScanDatabase::class.java).build()
        root = File(context.cacheDir, "storage-test-" + UUID.randomUUID())
        store = AssetStore(db, root)
        repo = DocumentRepository(db)
    }

    @After fun cleanup() { db.close(); root.deleteRecursively() }

    private suspend fun image() = store.ingest("IMAGE") { ByteArrayInputStream(bytes) }
    private suspend fun page(): PageRow {
        val document = repo.createDocument("Test")
        return repo.appendPage(document.id, image().id, 100, 200)
    }

    @Test fun sourceIsPersistedAndVerified() = runBlocking {
        val asset = image()
        assertEquals("READY", asset.state)
        assertArrayEquals(bytes, store.openVerified(asset.id).use { it.readBytes() })
    }

    @Test fun recoverPreparedStageAndPublishedFile() = runBlocking {
        store.recover()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        for (directory in listOf("staging", "assets")) {
            val id = UUID.randomUUID().toString()
            db.assets().insert(AssetRow(id, "IMAGE", "WRITING", createdAt = 1))
            File(root, "$directory/$id").writeBytes(bytes)
            assertEquals(1, db.assets().prepare(id, bytes.size.toLong(), hash))
            store.recover()
            assertEquals("READY", db.assets().get(id)?.state)
            assertArrayEquals(bytes, store.openVerified(id).use { it.readBytes() })
        }
    }

    @Test fun interruptedWritingAndMissingReadyAreNotPromoted() = runBlocking {
        val asset = image()
        File(root, "assets/" + asset.id).delete()
        val id = UUID.randomUUID().toString()
        db.assets().insert(AssetRow(id, "IMAGE", "WRITING", createdAt = 1))
        val stage = File(root, "staging/$id")
        stage.writeBytes(bytes)
        store.recover()
        assertEquals("BROKEN", db.assets().get(id)?.state)
        assertEquals("BROKEN", db.assets().get(asset.id)?.state)
        assertFalse(stage.exists())
    }

    @Test fun sameLengthCorruptionIsDetectedOnRead() = runBlocking {
        val asset = image()
        File(root, "assets/" + asset.id).writeBytes(ByteArray(bytes.size))
        try { store.openVerified(asset.id).close(); fail("expected checksum rejection") }
        catch (_: IllegalStateException) { }
        assertEquals("BROKEN", db.assets().get(asset.id)?.state)
    }

    @Test fun draftPersistsWithoutChangingHeadAndCommitsAtomically() = runBlocking {
        val page = page()
        val initial = repo.current(page.id)
        val draft = repo.beginDraft(page.id)
        val geometry = GeometryRow(UUID.randomUUID().toString(), page.id, 50, 100, "{}")
        repo.addGeometry(geometry)
        val saved = repo.saveDraft(page.id, draft.token, draft.generation, geometry.id)
        assertEquals(initial, repo.current(page.id))
        assertEquals(saved, DocumentRepository(db).beginDraft(page.id))
        val committed = repo.commitDraft(page.id, saved.token, saved.generation)
        assertEquals(geometry.id, committed.geometryId)
        assertEquals(committed, repo.current(page.id))
        assertNull(db.documents().draft(page.id))
        repo.selectRevision(page.id, initial.id, repo.head(page.id).generation)
        assertEquals(initial, repo.current(page.id))
    }

    @Test fun staleAutosaveCannotOverwriteNewDraft() = runBlocking {
        val page = page()
        val initial = repo.current(page.id)
        val draft = repo.beginDraft(page.id)
        repo.discardDraft(page.id, draft.token, draft.generation)
        val next = repo.beginDraft(page.id)
        try {
            repo.saveDraft(page.id, draft.token, 0, initial.geometryId)
            fail("expected conflict")
        } catch (_: EditConflictException) { }
        assertEquals(next, repo.beginDraft(page.id))
    }

    @Test fun crossGeometryRestorationCannotBecomeCurrent() = runBlocking {
        val page = page()
        val initial = repo.current(page.id)
        val output = store.ingest("RESTORATION") { ByteArrayInputStream(bytes) }
        val result = RestorationRow("r", initial.geometryId, page.sourceAssetId, output.id,
            "mock", "1", "hash", "{}", "mock", 100, 200, true)
        repo.addRestoration(result)
        repo.addGeometry(GeometryRow("new-geometry", page.id, 50, 100, "{}"))
        val draft = repo.beginDraft(page.id)
        try {
            repo.saveDraft(page.id, draft.token, draft.generation, "new-geometry", result.id)
            fail("expected geometry rejection")
        } catch (_: IllegalArgumentException) { }
        assertEquals(initial, repo.current(page.id))
        assertEquals(draft, repo.beginDraft(page.id))
    }

    @Test fun dragReorderCommitsWholeOrderAndRejectsStaleInput() = runBlocking {
        val doc = repo.createDocument("Reorder")
        val pages = (0..3).map { repo.appendPage(doc.id, image().id, 100, 200) }
        val ids = pages.map { it.id }
        repo.reorderPages(doc.id, ids[0], ids[3], ids)
        val moved = listOf(ids[1], ids[2], ids[3], ids[0])
        assertEquals(moved, db.documents().pages(doc.id).map { it.id })
        try {
            repo.reorderPages(doc.id, ids[0], ids[1], ids)
            fail("expected stale order rejection")
        } catch (_: IllegalArgumentException) { }
        assertEquals(moved, db.documents().pages(doc.id).map { it.id })
        repo.reorderPages(doc.id, ids[0], ids[1], moved)
        assertEquals(ids, db.documents().pages(doc.id).map { it.id })
        assertEquals(listOf(0,1,2,3), db.documents().pages(doc.id).map { it.position })
    }

    @Test fun multiDocumentExportUsesCommittedRevisionsInRequestedOrder() = runBlocking {
        val a = repo.createDocument("A")
        val b = repo.createDocument("B")
        val first = repo.appendPage(a.id, image().id, 100, 200)
        val second = repo.appendPage(a.id, image().id, 100, 200)
        val third = repo.appendPage(b.id, image().id, 100, 200)
        val committed = repo.current(first.id)
        repo.beginDraft(first.id)
        val result = repo.outputDocumentSnapshots(listOf(b.id, a.id))
        assertEquals(listOf(third.id, first.id, second.id), result.map { it.page.id })
        assertEquals(committed.id, result[1].revision.id)
    }
}
