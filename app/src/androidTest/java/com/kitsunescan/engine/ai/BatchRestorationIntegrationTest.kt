package com.kitsunescan.engine.ai

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.data.*
import com.kitsunescan.engine.renderer.Adjustment
import com.kitsunescan.engine.renderer.GeometryEdits
import com.kitsunescan.engine.renderer.PageFilter
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * API 36 integration tests for BatchRestorationManager with real Room v4 persistence
 * and real synthetic ONNX CPU inference via LocalRestorationAdapter.
 */
@RunWith(AndroidJUnit4::class)
class BatchRestorationIntegrationTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private val docIds = mutableListOf<String>()
    private val jobIds = mutableListOf<String>()

    private fun data() = runBlocking { ScanData.get(context) }

    private fun seedDocument(pageCount: Int): Pair<String, List<String>> = runBlocking {
        val data = data()
        val doc = data.documents.createDocument("Batch-" + UUID.randomUUID())
        docIds.add(doc.id)
        val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        val bytes = ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            bitmap.recycle()
            it.toByteArray()
        }
        repeat(pageCount) {
            data.importer.import(doc.id, "IMAGE") { ByteArrayInputStream(bytes) }
        }
        doc.id to data.documents.observePages(doc.id).first().map { it.id }
    }

    private fun importSyntheticModel() = runBlocking {
        val data = data()
        for (existing in data.models.listModels()) {
            data.models.deleteModel(existing.id)
        }
        data.models.importModel("strnet2-256.onnx") {
            inst.context.assets.open("generated/strnet2-256.onnx")
        }
    }

    @After
    fun cleanup() = runBlocking {
        val data = data()
        for (jobId in jobIds) {
            data.batch.cancelJob(jobId)
            data.batch.dismissJob(jobId)
        }
        if (docIds.isNotEmpty()) {
            runCatching { data.documents.deleteDocuments(docIds.toSet()) }
        }
        for (model in data.models.listModels()) {
            data.models.deleteModel(model.id)
        }
        data.aiPreferences.resetDefaults()
    }

    @Test
    fun multiPageBatchCommitsAtomicallySkipsDraftAndRetriesOnlyFailedPage() = runBlocking {
        importSyntheticModel()
        val (docId, pages) = seedDocument(3)
        val data = data()

        data.aiPreferences.setBinarizationEnabled(true)
        val previous = pages.associateWith { pageId ->
            val edit = data.documents.saveEditorChange(data.documents.beginDraft(pageId), null,
                AdjustmentRow(UUID.randomUUID().toString(), pageId,
                    Adjustment(contrast = 15, filter = PageFilter.BLACK_WHITE).json()))
            data.documents.commitDraft(pageId, edit.token, edit.generation)
        }
        // Create an uncommitted edit draft on page 2 to verify conflict protection.
        val draft = data.documents.beginDraft(pages[1])
        val snap2 = data.documents.renderSnapshot(pages[1], draft.workingRevisionId)
        val dirtyDraft = data.documents.saveEditorChange(draft, GeometryEdits.rotateRight(snap2.geometry), null)

        val job = data.batch.createJob(docId)
        jobIds.add(job.id)
        val progress = mutableListOf<BatchLiveProgress>()
        data.batch.runJob(job.id) { progress.add(it) }
        assertTrue(progress.zipWithNext().all { (a, b) -> a.overallFraction <= b.overallFraction })
        assertEquals(1f, progress.last().overallFraction, 0f)

        val afterFirstRun = checkNotNull(data.batch.getJob(job.id))
        assertEquals(BatchJobStatus.PARTIAL_FAILED, afterFirstRun.status)
        assertEquals(2, afterFirstRun.completedItems)
        assertEquals(1, afterFirstRun.failedItems)

        val items = data.batch.getItems(job.id)
        assertEquals(BatchItemStatus.COMPLETED, items[0].status)
        assertEquals("CPU", items[0].actualBackend)
        assertEquals(BatchItemStatus.SKIPPED_CONFLICT, items[1].status)
        assertEquals(BatchItemStatus.COMPLETED, items[2].status)

        val revPage1BeforeRetry = data.documents.renderSnapshot(pages[0]).revision.id
        val revPage3BeforeRetry = data.documents.renderSnapshot(pages[2]).revision.id
        assertNull(data.documents.renderSnapshot(pages[1]).restoration)
        assertEquals(previous.getValue(pages[1]), data.documents.renderSnapshot(pages[1]).revision)
        for (pageId in listOf(pages[0], pages[2])) {
            assertNull(data.documents.renderSnapshot(pageId).adjustment)
            val row = checkNotNull(data.documents.renderSnapshot(pageId).restoration)
            assertEquals(255, row.whiteBackground)
            data.assets.openVerified(checkNotNull(row.binaryReferenceAssetId)).use {
                com.kitsunescan.restoration.BinaryReference.read(it, row.width, row.height)
            }
        }

        // Discard draft on page 2 and retry failed items only.
        data.documents.discardDraft(pages[1], dirtyDraft.token, dirtyDraft.generation)
        assertTrue(data.batch.prepareRetryFailed(job.id))
        progress.clear()
        data.batch.runJob(job.id) { progress.add(it) }
        assertEquals(2f / 3, progress.first().overallFraction, 0f)
        assertEquals(1f, progress.last().overallFraction, 0f)

        val afterRetry = checkNotNull(data.batch.getJob(job.id))
        assertEquals(BatchJobStatus.COMPLETED, afterRetry.status)
        assertEquals(3, afterRetry.completedItems)
        assertEquals(0, afterRetry.failedItems)

        // Pages 1 and 3 must NOT have been re-inferred or overwritten.
        assertEquals(revPage1BeforeRetry, data.documents.renderSnapshot(pages[0]).revision.id)
        assertEquals(revPage3BeforeRetry, data.documents.renderSnapshot(pages[2]).revision.id)
        assertEquals("CPU", data.documents.renderSnapshot(pages[1]).restoration?.actualBackend)
        assertNull(data.documents.renderSnapshot(pages[1]).adjustment)
        for ((pageId, old) in previous) {
            val dao = data.database.documents()
            assertNull(dao.revision(old.id))
            assertNull(dao.adjustment(checkNotNull(old.adjustmentId)))
            assertEquals(listOf(data.documents.current(pageId)), dao.revisions(pageId))
        }
    }

    @Test fun autoResolvesEachPageWithFrozenSettingsAndOnlyStoresChangedRgb() = runBlocking {
        importSyntheticModel()
        val (docId, pages) = seedDocument(1)
        val data = data()
        val raw = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        raw.eraseColor(Color.LTGRAY)
        val bytes = ByteArrayOutputStream().apply { raw.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
        raw.recycle()
        val added = data.importer.import(docId, "IMAGE") { ByteArrayInputStream(bytes) }.single()
        data.aiPreferences.resetDefaults()
        val job = data.batch.createJob(docId)
        jobIds.add(job.id)
        data.aiPreferences.setBinarizationEnabled(true)
        data.batch.runJob(job.id)
        assertEquals(BatchJobStatus.COMPLETED, data.batch.getJob(job.id)?.status)
        for ((page, mode) in listOf(pages.single() to "NONE", added to "COLOR_ENHANCEMENT")) {
            val snapshot = data.documents.renderSnapshot(page)
            val row = checkNotNull(snapshot.restoration)
            val effective = org.json.JSONObject(row.configJson).getJSONObject("effectiveConfig")
            assertEquals("AUTO", effective.getString("requestedPaperMode"))
            assertEquals(mode, effective.getString("actualPaperMode"))
            assertEquals(page == added, row.rgbReferenceAssetId != null)
            assertNull(row.binaryReferenceAssetId)
            assertTrue(data.renderer.hasReadableBrushReference(snapshot))
        }
    }

    @Test
    fun rgbBatchPersistsNullReferencesAndRendersEachPage() = runBlocking {
        importSyntheticModel()
        val (docId, pages) = seedDocument(2)
        val data = data()
        val params = LocalRestorationParameters(backend = LocalBackendChoice.CPU, threads = 2,
            binarizationEnabled = false).withPreset(QualityPreset.BALANCED,
            QualityPresetConfig.factory(QualityPreset.BALANCED))
        val job = data.batch.createJob(docId, parameters = params)
        jobIds.add(job.id)
        assertEquals(params, LocalRestorationParameters.parse(RestorationConfig(job.backend, job.serializedParameters)))
        data.batch.runJob(job.id)
        assertEquals(BatchJobStatus.COMPLETED, checkNotNull(data.batch.getJob(job.id)).status)
        for (page in pages) {
            val snapshot = data.documents.renderSnapshot(page)
            val row = checkNotNull(snapshot.restoration)
            assertNull(row.binaryReferenceAssetId)
            assertNull(row.whiteBackground)
            assertFalse(org.json.JSONObject(row.configJson).getJSONObject("effectiveConfig").getBoolean("binarizationEnabled"))
            val rendered = data.renderer.render(snapshot, com.kitsunescan.engine.renderer.RenderSpec(maxEdge = null))
            try {
                assertEquals(snapshot.geometry.width, rendered.width)
                assertEquals(snapshot.geometry.height, rendered.height)
            } finally { rendered.recycle() }
        }
    }

    @Test
    fun batchFreezesPresetAndRunsOneShotAcrossPages() = runBlocking {
        importSyntheticModel()
        val (docId, pages) = seedDocument(2)
        val data = data()
        val preset = QualityPreset.REMOVE_HANDWRITING
        val config = QualityPresetConfig.factory(preset).copy(
            scaleMode = QualityScaleMode.AUTO, mirror = com.kitsunescan.restoration.MirrorEnhancement.HORIZONTAL_FLIP)
        val params = LocalRestorationParameters(backend = LocalBackendChoice.CPU, threads = 2).withPreset(preset, config)
        val job = data.batch.createJob(docId, parameters = params)
        jobIds.add(job.id)
        assertEquals(params, LocalRestorationParameters.parse(RestorationConfig(job.backend, job.serializedParameters)))
        data.aiPreferences.updatePreset(QualityPreset.BALANCED) { it.copy(offset = 19) }
        data.batch.runJob(job.id)
        assertEquals(BatchJobStatus.COMPLETED, checkNotNull(data.batch.getJob(job.id)).status)
        for ((index, page) in pages.withIndex()) {
            val snapshot = data.documents.renderSnapshot(page)
            val row = checkNotNull(snapshot.restoration)
            val json = org.json.JSONObject(row.configJson)
            val effective = json.getJSONObject("effectiveConfig")
            assertEquals(preset.name, effective.getString("preset"))
            assertEquals(2.5, effective.getDouble("scale"), 0.0)
            assertEquals(10, effective.getJSONObject("composition").getInt("residualMaxNeighborDistance"))
            assertEquals(snapshot.geometry.width, row.width)
            assertEquals(snapshot.geometry.height, row.height)
            assertEquals(255, row.whiteBackground)
            val execution = json.getJSONObject("execution")
            assertEquals(execution.getInt("tileCount") * 2, execution.getInt("modelRunCount"))
            if (index > 0) assertTrue(execution.getBoolean("sessionHit"))
            data.assets.openVerified(checkNotNull(row.binaryReferenceAssetId)).use {
                com.kitsunescan.restoration.BinaryReference.read(it, row.width, row.height)
            }
        }
        data.aiPreferences.resetDefaults()
    }

    @Test
    fun startupRecoveryResumesUnfinishedPagesWithoutReInferringCompletedPage() = runBlocking {
        importSyntheticModel()
        val (docId, pages) = seedDocument(2)
        val data = data()

        // Complete page 1 in a single-page batch first, then create a 2-page job and simulate crash mid-way.
        val page1Job = data.batch.createJob(docId, setOf(pages[0]))
        jobIds.add(page1Job.id)
        data.batch.runJob(page1Job.id)
        val committedRev1 = data.documents.renderSnapshot(pages[0]).revision.id
        val committedRest1 = checkNotNull(data.documents.renderSnapshot(pages[0]).restoration).id
        data.batch.dismissJob(page1Job.id)
        jobIds.remove(page1Job.id)

        // Now create a fresh 2-page job and simulate process kill right after page 1 finished and page 2 started.
        val interruptedJob = data.batch.createJob(docId)
        jobIds.add(interruptedJob.id)
        val db = ScanDatabase.open(context)
        try {
            val items = db.jobs().items(interruptedJob.id)
            val now = System.currentTimeMillis()
            db.jobs().updateItem(items[0].id, BatchItemStatus.COMPLETED, committedRest1, "CPU", null, now)
            db.jobs().updateItem(items[1].id, BatchItemStatus.RUNNING, null, null, null, now)
            db.jobs().updateJob(interruptedJob.id, BatchJobStatus.RUNNING, 1, 0, now, null)
        } finally {
            db.close()
        }

        // Startup recovery transitions RUNNING job -> PAUSED_INTERRUPTED and resets RUNNING item -> PENDING.
        data.batch.recoverInterruptedJobs()
        val recovered = checkNotNull(data.batch.getJob(interruptedJob.id))
        assertEquals(BatchJobStatus.PAUSED_INTERRUPTED, recovered.status)
        assertEquals(1, recovered.completedItems)
        val recoveredItems = data.batch.getItems(interruptedJob.id)
        assertEquals(BatchItemStatus.COMPLETED, recoveredItems[0].status)
        assertEquals(BatchItemStatus.PENDING, recoveredItems[1].status)

        // Resume only processes page 2; page 1 revision stays untouched.
        assertTrue(data.batch.prepareResume(interruptedJob.id))
        data.batch.runJob(interruptedJob.id)
        val finished = checkNotNull(data.batch.getJob(interruptedJob.id))
        assertEquals(BatchJobStatus.COMPLETED, finished.status)
        assertEquals(2, finished.completedItems)
        assertEquals(committedRev1, data.documents.renderSnapshot(pages[0]).revision.id)
        assertEquals("CPU", data.documents.renderSnapshot(pages[1]).restoration?.actualBackend)
    }

    @Test
    fun cancellingOnSecondPageKeepsFirstRevisionAndOriginals() = runBlocking {
        importSyntheticModel()
        val (docId, pages) = seedDocument(2)
        val data = data()
        val before = pages.map { data.documents.renderSnapshot(it) }
        val originals = before.map { snapshot ->
            data.assets.openVerified(snapshot.page.sourceAssetId).use { it.readBytes() }
        }
        val job = data.batch.createJob(docId)
        jobIds.add(job.id)

        // Cancel the runner (not the test) as soon as page 2 starts, without racing inference.
        launch {
            data.batch.runJob(job.id) { progress ->
                if (progress.currentIndex == 2 && progress.stage == BatchStage.PREPARING) {
                    launch(start = CoroutineStart.UNDISPATCHED) { data.batch.cancelJob(job.id) }
                }
            }
        }.join()

        val cancelled = checkNotNull(data.batch.getJob(job.id))
        assertEquals(BatchJobStatus.CANCELLED, cancelled.status)
        assertEquals(1, cancelled.completedItems)
        val items = data.batch.getItems(job.id)
        assertEquals(listOf(BatchItemStatus.COMPLETED, BatchItemStatus.CANCELLED), items.map { it.status })
        val after = pages.map { data.documents.renderSnapshot(it) }
        assertNotEquals(before[0].revision.id, after[0].revision.id)
        assertEquals(items[0].outputRestorationId, checkNotNull(after[0].restoration).id)
        assertEquals(before[1].revision, after[1].revision)
        for ((index, snapshot) in after.withIndex()) {
            assertEquals(before[index].page.sourceAssetId, snapshot.page.sourceAssetId)
            data.assets.openVerified(snapshot.page.sourceAssetId).use {
                assertArrayEquals(originals[index], it.readBytes())
            }
        }
    }

    @Test
    fun cancelInterruptedJobPreservesCompletedAndRejectsResumeWhenFrozenModelDeleted() = runBlocking {
        val model = importSyntheticModel()
        val (docId, pages) = seedDocument(2)
        val data = data()

        val job = data.batch.createJob(docId)
        jobIds.add(job.id)
        // Simulate interrupted after 0 pages, delete frozen model -> prepareResume must fail explicitly.
        data.batch.recoverInterruptedJobs()
        data.models.deleteModel(model.id)

        assertFalse(data.batch.prepareResume(job.id))
        val failedJob = checkNotNull(data.batch.getJob(job.id))
        assertEquals(BatchJobStatus.FAILED, failedJob.status)
        assertNotNull(failedJob.errorMessage)

        // Re-import model, create another job, recover to PAUSED_INTERRUPTED, then cancel remaining.
        importSyntheticModel()
        val job2 = data.batch.createJob(docId)
        jobIds.add(job2.id)
        data.batch.recoverInterruptedJobs()
        assertEquals(BatchJobStatus.PAUSED_INTERRUPTED, data.batch.getJob(job2.id)?.status)
        data.batch.cancelJob(job2.id)
        val cancelled = checkNotNull(data.batch.getJob(job2.id))
        assertEquals(BatchJobStatus.CANCELLED, cancelled.status)
        assertTrue(data.batch.getItems(job2.id).all { it.status == BatchItemStatus.CANCELLED })
        assertNull(data.documents.renderSnapshot(pages[0]).restoration)
    }

    @Test
    fun deletingPendingPagesFromInterruptedJobSyncsTotalsAndRemovesEmptyJob() = runBlocking {
        importSyntheticModel()
        val (docId, pages) = seedDocument(3)
        val data = data()

        val job = data.batch.createJob(docId)
        jobIds.add(job.id)
        data.batch.recoverInterruptedJobs()
        assertEquals(3, data.batch.getJob(job.id)?.totalItems)

        // Delete 1 pending page from the paused job -> totalItems must sync to 2.
        data.documents.deletePages(docId, setOf(pages[2]))
        val afterDelete = checkNotNull(data.batch.getJob(job.id))
        assertEquals(2, afterDelete.totalItems)
        assertEquals(2, data.batch.getItems(job.id).size)
        assertEquals(BatchJobStatus.PAUSED_INTERRUPTED, afterDelete.status)

        // Resume and complete remaining 2 pages -> reaches 2/2 COMPLETED.
        assertTrue(data.batch.prepareResume(job.id))
        data.batch.runJob(job.id)
        val completed = checkNotNull(data.batch.getJob(job.id))
        assertEquals(BatchJobStatus.COMPLETED, completed.status)
        assertEquals(2, completed.totalItems)
        assertEquals(2, completed.completedItems)

        // Create another paused job on a single remaining page, delete that page -> empty job is deleted.
        val job2 = data.batch.createJob(docId, setOf(pages[1]))
        jobIds.add(job2.id)
        data.batch.recoverInterruptedJobs()
        data.documents.deletePages(docId, setOf(pages[1]))
        assertNull(data.batch.getJob(job2.id))
    }

    @Test
    fun nonUserCancellationAndStuckQueuedStateRecoverAsPausedInterrupted() = runBlocking {
        importSyntheticModel()
        val (docId, _) = seedDocument(2)
        val data = data()

        // 1. Stuck QUEUED job (e.g., foreground service launch failure) transitions cleanly to PAUSED_INTERRUPTED.
        val queuedJob = data.batch.createJob(docId)
        jobIds.add(queuedJob.id)
        data.batch.ensureJobNotStuckActive(queuedJob.id, "FGS launch failed")
        val pausedFromQueued = checkNotNull(data.batch.getJob(queuedJob.id))
        assertEquals(BatchJobStatus.PAUSED_INTERRUPTED, pausedFromQueued.status)
        assertEquals("FGS launch failed", pausedFromQueued.errorMessage)
        // Must not block creating/resuming subsequent jobs.
        assertTrue(data.batch.prepareResume(queuedJob.id))

        // 2. Non-user scope cancellation (simulating Service.onDestroy) yields PAUSED_INTERRUPTED, not CANCELLED.
        val runner = launch(Dispatchers.Default) {
            data.batch.runJob(queuedJob.id)
        }
        // Wait briefly for job to start running, then cancel the scope directly without calling cancelJob().
        var waited = 0
        while (waited < 50 && data.batch.getJob(queuedJob.id)?.status != BatchJobStatus.RUNNING) {
            delay(20)
            waited++
        }
        runner.cancel()
        runner.join()
        val afterDestroy = checkNotNull(data.batch.getJob(queuedJob.id))
        assertTrue(
            "Expected PAUSED_INTERRUPTED or COMPLETED (if fast), got ${afterDestroy.status}",
            afterDestroy.status == BatchJobStatus.PAUSED_INTERRUPTED || afterDestroy.status == BatchJobStatus.COMPLETED
        )
    }
}
