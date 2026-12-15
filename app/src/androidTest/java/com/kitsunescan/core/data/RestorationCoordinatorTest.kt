package com.kitsunescan.core.data

import android.graphics.Bitmap
import android.graphics.Color
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.engine.ai.*
import com.kitsunescan.engine.renderer.*
import com.kitsunescan.feature.editor.CandidateSession
import com.kitsunescan.feature.importing.ImportCoordinator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RestorationCoordinatorTest {
    private lateinit var db:ScanDatabase
    private lateinit var root:File
    private lateinit var store:AssetStore
    private lateinit var repo:DocumentRepository
    private lateinit var coordinator:RestorationCoordinator
    private val model=ModelReference("test-mock","1","test")
    private val config=RestorationConfig("MOCK","{}")

    @Before fun setup(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        db=Room.inMemoryDatabaseBuilder(context,ScanDatabase::class.java).build()
        root=File(context.cacheDir,"ai-test-"+UUID.randomUUID())
        store=AssetStore(db,root);repo=DocumentRepository(db)
        coordinator=RestorationCoordinator(repo,PageRenderer(store))
    }
    @After fun cleanup(){db.close();root.deleteRecursively()}
    private fun png(color:Int,width:Int=80,height:Int=120):ByteArray {
        val bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return ByteArrayOutputStream().use{
            bitmap.compress(Bitmap.CompressFormat.PNG,100,it);bitmap.recycle();it.toByteArray()
        }
    }
    private suspend fun page():PageRow {
        val doc=repo.createDocument("restoration")
        ImportCoordinator(db,store,repo).import(doc.id,"IMAGE"){ByteArrayInputStream(png(Color.RED))}
        return repo.observePages(doc.id).first().single()
    }
    private inner class Engine(private val mode:String="success"):RestorationEngine {
        var releases=0
        val started=CompletableDeferred<Unit>()
        override fun process(request:RestorationRequest)=flow<RestorationEvent>{
            emit(RestorationEvent.Preparing)
            started.complete(Unit)
            if(mode=="wait")awaitCancellation()
            emit(RestorationEvent.LoadingModel)
            emit(RestorationEvent.Progress(1,2))
            if(mode=="failure"){emit(RestorationEvent.Failed("test failure"));return@flow}
            val output=store.ingest("RESTORATION"){ByteArrayInputStream(png(Color.WHITE,if(mode=="wrong-size")40 else 80,120))}
            emit(RestorationEvent.Progress(2,2))
            emit(RestorationEvent.Saving)
            emit(RestorationEvent.Completed(RestorationResult(request.jobId,
                if(mode=="stale")"wrong" else request.geometryRevisionId,
                request.outputTargetId,true,output.id)))
        }
        override suspend fun release(){releases++}
    }
    private fun recycle(c:RestorationCandidate){c.before.recycle();c.after.recycle()}

    @Test fun comparisonDoesNotApplyUntilConfirmed()=runBlocking {
        val page=page();val draft=repo.beginDraft(page.id);val snap=repo.renderSnapshot(page.id)
        val engine=Engine();val events=mutableListOf<RestorationEvent>()
        val candidate=coordinator.process(draft,snap,model,config,engine){events.add(it)}
        try{
            assertEquals(1,engine.releases)
            assertEquals(2,events.filterIsInstance<RestorationEvent.Progress>().size)
            assertEquals(Color.RED,candidate.before.getPixel(10,10))
            assertEquals(Color.WHITE,candidate.after.getPixel(10,10))
            assertEquals(draft,repo.beginDraft(page.id))
            assertNull(repo.renderSnapshot(page.id).restoration)
            val applied=coordinator.apply(candidate)
            assertEquals("MOCK",repo.renderSnapshot(page.id,applied.workingRevisionId).restoration?.actualBackend)
            assertNull(repo.renderSnapshot(page.id).restoration)
            val undone=repo.selectDraftRevision(applied,draft.baseRevisionId)
            assertNull(repo.renderSnapshot(page.id,undone.workingRevisionId).restoration)
        }finally{recycle(candidate)}
    }

    @Test fun singlePageApplyRollsBackEvenIfTheReplacementDraftCannotBeCreated() = runBlocking {
        val page = page()
        val head = repo.head(page.id)
        val draft = repo.saveEditorChange(repo.beginDraft(page.id), null,
            AdjustmentRow("before", page.id, Adjustment(brightness = 10).json()))
        val input = repo.renderSnapshot(page.id, draft.workingRevisionId)
        val candidate = coordinator.process(draft, input, model, config, Engine()) {}
        val mask = MaskRow("fresh", input.geometry.id, "[[0,0,0.5,0.5]]")
        val rows = db.documents()
        val revisions = rows.revisions(page.id)
        val sql = db.openHelper.writableDatabase
        try {
            // Fail after advancing the head and retiring the old token, not before the write.
            sql.execSQL("""CREATE TRIGGER fail_reopen BEFORE INSERT ON edit_drafts
                BEGIN SELECT RAISE(ABORT, 'cannot reopen'); END""")
            try {
                repo.commitRestorationAndContinue(draft, input.revision.id, candidate.row, mask)
                fail("Expected failure creating a new draft")
            } catch (_: android.database.sqlite.SQLiteConstraintException) {
                assertEquals(head, repo.head(page.id))
                assertEquals(draft, rows.draft(page.id))
                assertEquals(revisions, rows.revisions(page.id))
                assertNull(rows.restoration(candidate.row.id))
                assertNull(rows.mask(mask.id))
            } finally {
                sql.execSQL("DROP TRIGGER fail_reopen")
            }
            val clean = repo.commitRestorationAndContinue(draft, input.revision.id, candidate.row, mask)
            val saved = repo.renderSnapshot(page.id)
            assertEquals(candidate.row, saved.restoration)
            assertEquals(mask, saved.mask)
            assertNull(saved.adjustment)
            assertEquals(head.generation + 1, repo.head(page.id).generation)
            assertEquals(revisions.size + 1, rows.revisions(page.id).size)
            assertEquals(saved.revision.id, clean.baseRevisionId)
            assertEquals(clean.baseRevisionId, clean.workingRevisionId)
            assertNotEquals(draft.token, clean.token)
            assertTrue(repo.hasActiveDraft(page.id))
            assertTrue(repo.observeRecoverableDrafts().first().isEmpty())
            assertArrayEquals(png(Color.RED), store.openVerified(page.sourceAssetId).use { it.readBytes() })
            val reopened = DocumentRepository(db)
            assertEquals(clean, reopened.beginDraft(page.id))
            assertTrue(runCatching {
                reopened.discardDraft(page.id, draft.token, draft.generation)
            }.exceptionOrNull() is EditConflictException)
            assertEquals(clean, rows.draft(page.id))
        } finally { recycle(candidate) }
    }

    @Test fun replacingResultPreviewsCleanPixelsAndOnlyCommitsNewEdits() = runBlocking {
        val page = page()
        val original = repo.renderSnapshot(page.id)
        val first = coordinator.process(repo.beginDraft(page.id), original, model, config, Engine()) {}
        val masked = try {
            coordinator.apply(first, MaskRow("old", original.geometry.id, "[[0,0,1,1]]"))
        } finally { recycle(first) }
        val draft = repo.saveEditorChange(masked, null, AdjustmentRow("dark", page.id,
            Adjustment(brightness = -80, filter = PageFilter.GRAYSCALE).json()))
        val prior = repo.renderSnapshot(page.id, draft.workingRevisionId)
        val candidate = coordinator.process(draft, prior, model, config, Engine()) {}
        try {
            // Initial comparison, HD and brush replay must all start from the same clean result.
            assertEquals(Color.RED, candidate.before.getPixel(10, 10))
            assertEquals(Color.WHITE, candidate.after.getPixel(10, 10))
            val preview = CandidateSession(candidate).snapshot(prior)
            assertNull(preview.mask)
            assertNull(preview.adjustment)
            assertEquals(draft, repo.beginDraft(page.id))
            val fresh = MaskRow("new", original.geometry.id, "[[0,0,0.5,0.5]]")
            val applied = coordinator.apply(candidate, fresh)
            val result = repo.renderSnapshot(page.id, applied.workingRevisionId)
            assertEquals(candidate.row, result.restoration)
            assertEquals(fresh, result.mask)
            assertNull(result.adjustment)
            val pixels = PageRenderer(store).render(result, RenderSpec())
            try {
                assertEquals(Color.RED, pixels.getPixel(10, 10))
                assertEquals(Color.WHITE, pixels.getPixel(70, 10))
            } finally { pixels.recycle() }
            val undone = repo.selectDraftRevision(applied, prior.revision.id)
            assertEquals(prior, repo.renderSnapshot(page.id, undone.workingRevisionId))
            val redone = repo.selectDraftRevision(undone, result.revision.id)
            assertEquals(result, repo.renderSnapshot(page.id, redone.workingRevisionId))
        } finally { recycle(candidate) }
    }

    @Test fun lateResultCannotOverwriteChangedDraft()=runBlocking{
        val page=page();val draft=repo.beginDraft(page.id);val snap=repo.renderSnapshot(page.id)
        val candidate=coordinator.process(draft,snap,model,config,Engine()){}
        try{
            val newer=repo.saveEditorChange(draft,GeometryEdits.rotateRight(snap.geometry),null)
            try{coordinator.apply(candidate);fail("Expected edit conflict")}catch(_:EditConflictException){}
            assertEquals(newer,repo.beginDraft(page.id))
            assertNull(repo.renderSnapshot(page.id,newer.workingRevisionId).restoration)
        }finally{recycle(candidate)}
    }

    @Test fun deletedPageCannotBeResurrected()=runBlocking{
        val page=page();val draft=repo.beginDraft(page.id);val snap=repo.renderSnapshot(page.id)
        val candidate=coordinator.process(draft,snap,model,config,Engine()){}
        try{
            repo.deletePages(page.documentId,setOf(page.id))
            try{coordinator.apply(candidate);fail("Expected deleted page conflict")}catch(_:EditConflictException){}
            assertTrue(repo.observePages(page.documentId).first().isEmpty())
        }finally{recycle(candidate)}
    }

    @Test fun failureAndWrongResultDoNotChangeDraft()=runBlocking {
        val page=page();val draft=repo.beginDraft(page.id);val snap=repo.renderSnapshot(page.id)
        for(mode in listOf("failure","stale","wrong-size")){
            val engine=Engine(mode)
            try{coordinator.process(draft,snap,model,config,engine){};fail("Expected rejection")}
            catch(_:IllegalStateException){}catch(_:IllegalArgumentException){}
            assertEquals(1,engine.releases)
            assertEquals(draft,repo.beginDraft(page.id))
        }
    }

    @Test fun cancellationReleasesEngineAndLeavesDraftUnchanged()=runBlocking{
        val page=page();val draft=repo.beginDraft(page.id);val snap=repo.renderSnapshot(page.id)
        val engine=Engine("wait")
        val job=launch{coordinator.process(draft,snap,model,config,engine){}}
        engine.started.await();job.cancelAndJoin()
        assertEquals(1,engine.releases)
        assertEquals(draft,repo.beginDraft(page.id))
        assertNull(repo.renderSnapshot(page.id).restoration)
    }

    @Test fun candidateCannotBeAppliedTwice()=runBlocking{
        val page=page();val draft=repo.beginDraft(page.id);val snap=repo.renderSnapshot(page.id)
        val candidate=coordinator.process(draft,snap,model,config,Engine()){}
        try{
            val applied=coordinator.apply(candidate)
            try{coordinator.apply(candidate);fail("Expected stale token/generation rejection")}catch(_:EditConflictException){}
            assertEquals(applied,repo.beginDraft(page.id))
        }finally{recycle(candidate)}
    }
}
