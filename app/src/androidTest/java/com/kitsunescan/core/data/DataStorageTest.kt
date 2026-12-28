package com.kitsunescan.core.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.engine.renderer.Adjustment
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
    private fun collector(protectedIds: Set<String> = emptySet()) =
        AssetGarbageCollector(db, store) { protectedIds }

    @Test fun sharedPdfSurvivesUntilLastPageAndUnpublishedOutputIsUntouched() = runBlocking {
        val doc = repo.createDocument("shared")
        val pdf = store.ingest("PDF") { bytes.inputStream() }
        val first = repo.appendPage(doc.id, pdf.id, 100, 200, 0)
        repo.appendPage(doc.id, pdf.id, 100, 200, 1)
        val candidate = store.ingest("RESTORATION") { bytes.inputStream() }
        repo.deletePages(doc.id, setOf(first.id))
        collector().drain()
        assertArrayEquals(bytes, store.openVerified(pdf.id).use { it.readBytes() })
        repo.deleteDocuments(setOf(doc.id))
        assertEquals("GC_PENDING", db.assets().get(pdf.id)?.state)
        collector(setOf(pdf.id)).drain()
        assertTrue(File(root, "assets/" + pdf.id).isFile)
        collector().drain()
        assertNull(db.assets().get(pdf.id))
        assertFalse(File(root, "assets/" + pdf.id).exists())
        assertEquals("READY", db.assets().get(candidate.id)?.state)
    }

    @Test fun legacySweepProtectsPendingImportsAndRetriesFailedUnlink() = runBlocking {
        val orphan = image()
        val doc = repo.createDocument("pending")
        val pending = store.ingestForDocument("IMAGE", doc.id, 300) { bytes.inputStream() }
        val unknown = File(root, "assets/" + UUID.randomUUID()).apply { writeBytes(bytes) }
        val gc = collector()
        gc.markAtStartup()
        val blocked = File(root, "assets/" + orphan.id)
        assertTrue(blocked.delete())
        assertTrue(blocked.mkdir())
        gc.drain()
        assertEquals("GC_PENDING", db.assets().get(orphan.id)?.state)
        assertTrue(blocked.delete())
        gc.drain()
        gc.drain()
        assertNull(db.assets().get(orphan.id))
        assertTrue(unknown.isFile)
        assertEquals("READY", db.assets().get(pending.id)?.state)
    }

    @Test fun sharedRestorationSurvivesDraftAndHistoryUntilFinalRevisionIsDeleted() = runBlocking {
        val page = page()
        val initial = repo.current(page.id)
        val output = store.ingest("RESTORATION") { bytes.inputStream() }
        val row = RestorationRow("result", initial.geometryId, page.sourceAssetId, output.id,
            "mock", "1", "hash", "{}", "mock", 100, 200, true)
        repo.addRestoration(row)
        val draft = repo.beginDraft(page.id)
        val first = repo.saveDraft(page.id, draft.token, draft.generation, initial.geometryId, row.id)
        val second = repo.saveDraft(page.id, draft.token, first.generation, initial.geometryId, row.id)
        val gc = collector()
        gc.markAtStartup()
        repo.deleteHistoricalRevision(page.id, first.workingRevisionId)
        gc.drain()
        assertEquals("READY", db.assets().get(output.id)?.state)
        repo.commitDraft(page.id, draft.token, second.generation)
        assertEquals("READY", db.assets().get(output.id)?.state)
        val reset = repo.beginDraft(page.id)
        val clean = repo.saveDraft(page.id, reset.token, reset.generation, initial.geometryId)
        repo.commitDraft(page.id, clean.token, clean.generation)
        assertEquals(1, db.documents().revisions(page.id).size)
        gc.drain()
        assertNull(db.assets().get(output.id))
        assertNull(db.documents().restoration(row.id))
        assertEquals("READY", db.assets().get(page.sourceAssetId)?.state)
    }

    @Test fun upgradeCompactsOnceAndSkipsDraftsAndResumableJobs() = runBlocking {
        val dao = db.documents()
        val marker = File(root, "done")
        val normal = page()
        val old = repo.current(normal.id)
        val change = repo.saveEditorChange(repo.beginDraft(normal.id), null,
            AdjustmentRow("brightness", normal.id, Adjustment(brightness = 30).json()))
        val saved = repo.commitDraft(normal.id, change.token, change.generation)
        val output = store.ingest("RESTORATION") { bytes.inputStream() }
        repo.addRestoration(RestorationRow("old", old.geometryId, normal.sourceAssetId, output.id,
            "mock", "1", "hash", "{}", "mock", 100, 200, true))
        dao.insertRevision(old.copy(restorationId = "old"))
        val editing = page()
        val draft = repo.beginDraft(editing.id)
        dao.insertRevision(repo.current(editing.id).copy(id = "retained"))
        val batch = page()
        val head = repo.current(batch.id)
        dao.insertRevision(head.copy(id = "previous"))
        db.jobs().insertJob(ProcessingJobRow("job", batch.documentId, "doc", "m", "model", "1",
            "hash", "mock", "{}", BatchJobStatus.PAUSED_INTERRUPTED, 2, 1, 0, 1, 1))
        db.jobs().insertItems(listOf(ProcessingJobItemRow("item", "job", batch.id, 0, 1, head.id,
            0, head.geometryId, BatchItemStatus.COMPLETED, updatedAt = 1)))

        repo.compactLegacyHistory(marker)
        assertTrue(marker.isFile)
        assertEquals(listOf(saved), dao.revisions(normal.id))
        assertEquals(30, Adjustment.parse(repo.renderSnapshot(normal.id).adjustment?.parametersJson).brightness)
        assertEquals("GC_PENDING", db.assets().get(output.id)?.state)
        collector().drain()
        assertNull(db.assets().get(output.id))
        assertEquals("READY", db.assets().get(normal.sourceAssetId)?.state)
        assertEquals(draft, dao.draft(editing.id))
        assertEquals(2, dao.revisions(editing.id).size)
        assertEquals(2, dao.revisions(batch.id).size)
        db.jobs().deleteJob("job")
        DocumentRepository(db).compactLegacyHistory(marker)
        assertEquals(2, dao.revisions(batch.id).size)
        // Simulate process death between the last commit and marker creation.
        assertTrue(marker.delete())
        repo.compactLegacyHistory(marker)
        assertEquals(listOf(head), dao.revisions(batch.id))
        assertEquals(listOf(saved), dao.revisions(normal.id))
    }

    @Test fun failedLegacyPageRollsBackAndRetriesWithoutBlockingOtherPages() = runBlocking {
        val marker = File(root, "done")
        val failed = page()
        val other = page()
        val dao = db.documents()
        dao.insertRevision(repo.current(failed.id).copy(id = "locked"))
        dao.insertRevision(repo.current(other.id).copy(id = "extra"))
        val sql = db.openHelper.writableDatabase
        sql.execSQL("""CREATE TRIGGER reject_delete AFTER DELETE ON edit_revisions
            WHEN OLD.id='locked' BEGIN SELECT RAISE(ABORT, 'test failure'); END""")
        repo.compactLegacyHistory(marker)
        assertFalse(marker.exists())
        assertNotNull(dao.revision("locked"))
        assertNull(dao.revision("extra"))
        sql.execSQL("DROP TRIGGER reject_delete")
        repo.compactLegacyHistory(marker)
        assertTrue(marker.isFile)
        assertNull(dao.revision("locked"))
    }

    @Test fun legacyUnusedResultIsReclaimedOnlyAfterInterruptedJobIsGone() = runBlocking {
        val page = page()
        val initial = repo.current(page.id)
        val output = store.ingest("RESTORATION") { bytes.inputStream() }
        val reference = store.ingest("BINARY_REFERENCE") { bytes.inputStream() }
        val row = RestorationRow("legacy", initial.geometryId, page.sourceAssetId, output.id,
            "mock", "1", "hash", "{}", "mock", 100, 200, true, binaryReferenceAssetId = reference.id)
        repo.addRestoration(row)
        db.jobs().insertJob(ProcessingJobRow("j", page.documentId, "doc", "m", "model", "1",
            "hash", "mock", "{}", BatchJobStatus.PAUSED_INTERRUPTED, 2, 1, 0, 1, 1))
        db.jobs().insertItems(listOf(ProcessingJobItemRow("i", "j", page.id, 0, 1, initial.id,
            0, initial.geometryId, BatchItemStatus.COMPLETED, outputRestorationId = row.id, updatedAt = 1)))
        val gc = collector()
        gc.markAtStartup()
        gc.drain()
        assertNotNull(db.documents().restoration(row.id))
        assertEquals("READY", db.assets().get(output.id)?.state)
        db.jobs().deleteJob("j")
        gc.markAtStartup()
        gc.drain()
        assertNull(db.documents().restoration(row.id))
        assertNull(db.assets().get(output.id))
        assertNull(db.assets().get(reference.id))
        assertEquals("READY", db.assets().get(page.sourceAssetId)?.state)
    }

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

    @Test fun coldStartUnlocksOnlyUnchangedDraftsOnTheirOriginalHead() = runBlocking {
        val clean = page()
        val original = repo.beginDraft(clean.id)
        val dirty = page()
        val active = repo.beginDraft(dirty.id)
        val saved = repo.saveEditorChange(active, null,
            AdjustmentRow("edited", dirty.id, Adjustment(brightness = 30).json()))
        val stale = repo.beginDraft(page().id)
        val dao = db.documents()
        assertEquals(1, dao.advanceHead(stale.pageId, stale.baseGeneration, stale.baseRevisionId))
        assertEquals(1, dao.releaseUnchangedDrafts())
        assertEquals(0, dao.releaseUnchangedDrafts())
        assertFalse(repo.hasActiveDraft(clean.id))
        assertEquals(original.baseRevisionId, repo.current(clean.id).id)
        assertEquals(saved, dao.draft(dirty.id))
        assertEquals(stale, dao.draft(stale.pageId))
        repo.setPhysicalSizes(clean.documentId, mapOf(clean.id to original.baseRevisionId),
            com.kitsunescan.engine.output.MmSize(100.0, 200.0), false)
        assertEquals(100.0, checkNotNull(repo.renderSnapshot(clean.id).geometry.physicalWidthMm), 0.0)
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
        assertEquals(listOf(committed), db.documents().revisions(page.id))
        assertEquals(initial.geometryId, repo.renderSnapshot(page.id).sourceGeometry?.id)
    }

    @Test fun saveAfterUndoKeepsEditableLayersAndDiscardOnlyDropsSessionWrites() = runBlocking {
        val page = page()
        val original = repo.current(page.id)
        val dao = db.documents()
        val draft = repo.beginDraft(page.id)
        val first = repo.saveEditorChange(draft, null, AdjustmentRow("a", page.id, Adjustment(brightness = 30, contrast = 15).json()))
        val second = repo.saveEditorChange(first, null, AdjustmentRow("b", page.id, Adjustment(brightness = 50).json()))
        val undone = repo.selectDraftRevision(second, first.workingRevisionId)
        assertEquals(3, dao.revisions(page.id).size)
        val reopened = DocumentRepository(db)
        assertEquals(undone, reopened.beginDraft(page.id))
        val saved = reopened.commitDraft(page.id, undone.token, undone.generation)
        assertEquals(listOf(saved), dao.revisions(page.id))
        assertNull(dao.adjustment("b"))
        assertEquals(original.geometryId, repo.renderSnapshot(page.id).sourceGeometry?.id)
        val value = Adjustment.parse(repo.renderSnapshot(page.id).adjustment?.parametersJson)
        assertEquals(30, value.brightness)
        assertEquals(15, value.contrast)
        // Simulate a retained version from before the upgrade.
        dao.insertRevision(original)
        val reset = repo.saveEditorChange(repo.beginDraft(page.id), null,
            AdjustmentRow("c", page.id, value.copy(brightness = 0).json()))
        val back = repo.selectDraftRevision(reset, saved.id)
        reopened.discardDraft(page.id, back.token, back.generation)
        assertEquals(setOf(original, saved), dao.revisions(page.id).toSet())
        assertNull(dao.adjustment("c"))
        assertEquals(saved, repo.current(page.id))
        val adjusted = repo.saveEditorChange(repo.beginDraft(page.id), null,
            AdjustmentRow("d", page.id, value.copy(brightness = 0).json()))
        repo.commitDraft(page.id, adjusted.token, adjusted.generation)
        assertEquals(1, dao.revisions(page.id).size)
        assertNull(dao.adjustment("a"))
        assertEquals(value.copy(brightness = 0), Adjustment.parse(
            repo.renderSnapshot(page.id).adjustment?.parametersJson))
    }

    @Test fun failedCompactionRollsBackHeadDraftAndLayerCleanup() = runBlocking {
        val page = page()
        val orig = repo.current(page.id)
        val edited = repo.saveEditorChange(repo.beginDraft(page.id), null,
            AdjustmentRow("edit", page.id, Adjustment(brightness = 20).json()))
        val finalDraft = repo.saveEditorChange(edited, null,
            AdjustmentRow("latest", page.id, Adjustment(brightness = 40).json()))
        val sql = db.openHelper.writableDatabase
        sql.execSQL("""CREATE TRIGGER fail_cleanup BEFORE DELETE ON adjustments
            BEGIN SELECT RAISE(ABORT, 'injected cleanup failure'); END""")
        try {
            assertTrue(runCatching {
                repo.commitDraft(page.id, finalDraft.token, finalDraft.generation)
            }.isFailure)
            assertEquals(orig, repo.current(page.id))
            assertEquals(finalDraft, db.documents().draft(page.id))
            assertEquals(3, db.documents().revisions(page.id).size)
            assertNotNull(db.documents().adjustment("edit"))
        } finally {
            sql.execSQL("DROP TRIGGER fail_cleanup")
        }
        repo.commitDraft(page.id, finalDraft.token, finalDraft.generation)
        assertEquals("latest", repo.current(page.id).adjustmentId)
        assertNull(db.documents().adjustment("edit"))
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
