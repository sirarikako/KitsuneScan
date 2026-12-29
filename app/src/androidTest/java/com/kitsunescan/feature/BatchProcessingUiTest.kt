package com.kitsunescan.feature

import android.app.NotificationManager
import androidx.lifecycle.Lifecycle
import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.BackEventCompat
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.R
import com.kitsunescan.core.data.BatchJobStatus
import com.kitsunescan.core.data.LocalAiPreferences
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.ai.BatchStage
import com.kitsunescan.engine.output.MmSize
import com.kitsunescan.feature.batch.prepareTrackedBatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/**
 * End-to-end API 36 Compose UI tests for Phase 03-4:
 * S04 -> S11 Batch Sheet -> real mediaProcessing foreground service -> S12 progress -> completion,
 * and S01 -> S34 interrupted batch task recovery -> resume -> completion.
 */
@RunWith(AndroidJUnit4::class)
class BatchProcessingUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private var documentId: String? = null
    private val jobIds = mutableListOf<String>()

    @org.junit.Before
    fun allowBatchNotifications() {
        inst.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test
    fun independentHeartbeatReportsProcessState() {
        val trace = com.kitsunescan.engine.ai.BatchTrace.start(context, "CPU")
        try {
            ui.waitUntil(5_000) {
                com.kitsunescan.engine.ai.BatchTrace.report()?.contains(" tick ") == true
            }
            val tick = checkNotNull(com.kitsunescan.engine.ai.BatchTrace.report())
                .lineSequence().first { " tick " in it }
            assertTrue(tick, Regex("imp=[0-9]+ rss=[0-9?]+ anonSwap=[0-9?]+ " +
                "bgRestricted=(true|false) batteryExempt=(true|false) probeMs=[0-9]+").containsMatchIn(tick))
        } finally {
            trace.finish()
        }
    }

    private fun data() = runBlocking { ScanData.get(context) }

    private fun seedDocument(pageCount: Int): Pair<String, List<String>> = runBlocking {
        val data = data()
        val doc = data.documents.createDocument("BatchUI-" + UUID.randomUUID())
        documentId = doc.id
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
        for (model in data.models.listModels()) {
            data.models.deleteModel(model.id)
        }
        data.models.importModel("strnet2-256.onnx") {
            inst.context.assets.open("generated/strnet2-256.onnx")
        }
    }

    private fun awaitTag(tag: String, timeoutMs: Long = 30_000) {
        try {
            ui.waitUntil(timeoutMs) {
                ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("Timed out waiting for tag $tag\n" + ui.onRoot().printToString(), e)
        }
    }

    private fun awaitEnabled(tag: String, timeoutMs: Long = 45_000) {
        try {
            ui.waitUntil(timeoutMs) {
                ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("Timed out waiting for enabled $tag\n" + ui.onRoot().printToString(), e)
        }
    }

    private fun click(tag: String, timeoutMs: Long = 45_000) {
        awaitEnabled(tag, timeoutMs)
        val node = ui.onNodeWithTag(tag)
        if (tag == "batch-ai-start" || tag.startsWith("quality-")) node.performScrollTo()
        node.performClick()
    }

    private fun checkFooter(vararg actions: String) {
        val bar = ui.onNodeWithTag("batch-footer").fetchSemanticsNode().boundsInRoot
        val list = ui.onNodeWithTag("batch-items-list").fetchSemanticsNode().boundsInRoot
        val gap = with(ui.density) { 4.dp.roundToPx().toFloat() }
        val buttons = actions.map { ui.onNodeWithTag(it).fetchSemanticsNode() }
        assertTrue(list.bottom <= bar.top + 1f)
        buttons.forEach {
            assertTrue(it.boundsInRoot.height >= with(ui.density) { 48.dp.toPx() } - 1f)
        }
        val tallest = buttons.maxBy { it.boundsInRoot.height }.boundsInRoot
        assertEquals(gap, tallest.top - bar.top, 1f)
        assertEquals(gap, bar.bottom - tallest.bottom, 1f)
    }

    @After
    fun cleanup() = runBlocking {
        val data = data()
        for (job in data.batch.observeJobs().first()) {
            data.batch.cancelJob(job.id)
            data.batch.dismissJob(job.id)
        }
        for (id in jobIds) {
            runCatching { data.batch.dismissJob(id) }
        }
        documentId?.let { id -> runCatching { data.documents.deleteDocuments(setOf(id)) } }
        for (model in data.models.listModels()) {
            data.models.deleteModel(model.id)
        }
        data.aiPreferences.resetDefaults()
    }

    @Test fun directHomeFromDetailsCommitsPagesAndClearsResultOnlyOnReturn() {
        importSyntheticModel()
        val (doc, pages) = seedDocument(8)
        val source = data()
        val job = runBlocking { source.batch.createJob(doc) }
        jobIds.add(job.id)
        click("batch-status-banner")
        awaitTag("batch-background")
        val scenario = ui.activityRule.scenario
        val manager = context.getSystemService(NotificationManager::class.java)
        fun resultVisible() = manager.activeNotifications.any { it.tag == job.id }
        scenario.onActivity { source.batch.startInForeground(it, job.id) }
        try {
            // Leave S12 mounted, without clicking its background button. No Compose polling
            // or foreground resume is allowed to drive the service to completion.
            scenario.moveToState(Lifecycle.State.CREATED)
            runBlocking {
                withTimeout(60_000) {
                    val finished = source.batch.observeJob(job.id).first {
                        it != null && it.status != BatchJobStatus.QUEUED && it.status != BatchJobStatus.RUNNING
                    }
                    assertEquals(BatchJobStatus.COMPLETED, finished?.status)
                    assertEquals(pages.size, finished?.completedItems)
                    for (page in pages) assertNotNull(source.documents.renderSnapshot(page).restoration)
                    withTimeout(10_000) { while (!resultVisible()) delay(100) }
                }
            }
        } finally {
            scenario.moveToState(Lifecycle.State.RESUMED)
        }
        awaitEnabled("batch-close")
        ui.waitUntil(10_000) { !resultVisible() }
        val trace = checkNotNull(com.kitsunescan.engine.ai.BatchTrace.report())
        assertTrue(trace.contains(" p8 "))
        assertTrue(trace.contains(" end "))
        assertTrue(!trace.contains(job.id) && !trace.contains(job.documentName))
        assertTrue(pages.none { trace.contains(it) })
    }

    @Test
    fun documentDetailBatchRunsForegroundServiceAndCommitsAllPages() {
        importSyntheticModel()
        val (docId, pages) = seedDocument(2)

        click("document-$docId")
        click("document-ai")
        awaitTag("batch-ai-local-card")
        ui.onNodeWithTag("batch-auto-apply-row").assertDoesNotExist()
        ui.onNodeWithTag("batch-auto-apply-checkbox", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithTag("batch-ai-start").assertIsEnabled()
        if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") == "true") {
            ui.onNodeWithTag("batch-ai-start").performScrollTo().assertIsDisplayed()
            capture("s11-batch")
        }
        ui.onNodeWithTag("quality-preset-REMOVE_HANDWRITING").assertDoesNotExist()
        ui.onNodeWithTag("quality-advanced").assertDoesNotExist()
        ui.onNodeWithTag("paper-mode").performScrollTo().performClick()
        ui.onNodeWithTag("paper-NONE").performClick()
        ui.onNodeWithTag("paper-mode").assertTextContains(context.getString(com.kitsunescan.R.string.paper_none))
        ui.onNodeWithTag("paper-edges").performScrollTo().performClick()
        ui.onNodeWithTag("paper-edges").assertIsOff()
        ui.onNodeWithTag("paper-ink").assertIsOff()
        assertEquals(com.kitsunescan.engine.ai.QualityPreset.BALANCED, LocalAiPreferences(context).current.preset)
        assertEquals(false, LocalAiPreferences(context).current.binarizationEnabled)
        click("batch-ai-start")

        // Real BatchRestorationService (mediaProcessing FGS) executes both pages and completes S12.
        awaitEnabled("batch-close", timeoutMs = 60_000)
        ui.onNodeWithTag("batch-item-${pages[0]}").assertExists()
        ui.onNodeWithTag("batch-item-${pages[1]}").assertExists()
        checkFooter("batch-close")
        click("batch-close")

        awaitEnabled("document-ai")
        runBlocking {
            val d = data()
            for (pageId in pages) {
                val snap = d.documents.renderSnapshot(pageId)
                assertNotNull(snap.restoration)
                assertEquals("CPU", snap.restoration!!.actualBackend)
                val effective = org.json.JSONObject(snap.restoration!!.configJson).getJSONObject("effectiveConfig")
                assertEquals("BALANCED", effective.getString("preset"))
                assertEquals(false, effective.getBoolean("binarizationEnabled"))
                assertEquals(null, snap.restoration!!.binaryReferenceAssetId)
                assertEquals(null, snap.restoration!!.whiteBackground)
            }
        }
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") != "true") return
        ui.awaitScreenshotFrames(name)
        val image = checkNotNull(inst.uiAutomation.takeScreenshot())
        try {
            val file = File(context.cacheDir, "comparison-screenshots/$name.png")
            file.parentFile?.mkdirs()
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            image.recycle()
        }
    }

    @Test
    fun runningSelectionFollowsLastPageAndReopensAtItsActualId() = runBlocking {
        importSyntheticModel()
        val (doc, pages) = seedDocument(40)
        val selected = pages.filterIndexed { index, _ -> index % 2 == 1 }
        val source = data()
        // Conflict rows exercise skipped pages and dynamic error heights without 20 inferences.
        selected.drop(1).dropLast(1).forEach { source.documents.beginDraft(it) }
        val job = source.batch.createJob(doc, selected.toSet())
        jobIds.add(job.id)
        val items = source.batch.getItems(job.id)
        assertEquals(selected, items.map { it.pageId })
        val gates = listOf(items.first(), items.last()).associate { it.id to CountDownLatch(1) }
        val waiting = AtomicReference<String?>()
        val runner = launch(Dispatchers.IO) {
            source.batch.runJob(job.id) { tick ->
                if (tick.stage == BatchStage.PREPARING) tick.currentItemId?.let { id ->
                    gates[id]?.let { gate ->
                        waiting.set(id)
                        check(gate.await(60, TimeUnit.SECONDS))
                    }
                }
            }
        }
        val last = "batch-item-${selected.last()}"
        fun awaitLast() {
            ui.waitUntil(15_000) { ui.onNodeWithTag(last).isDisplayed() }
            ui.waitForIdle()
            ui.onNodeWithTag(last).assertIsDisplayed()
            val listBottom = ui.onNodeWithTag("batch-items-list").fetchSemanticsNode().boundsInRoot.bottom
            val rowBottom = ui.onNodeWithTag(last).fetchSemanticsNode().boundsInRoot.bottom
            assertEquals(with(ui.density) { 8.dp.toPx() }, listBottom - rowBottom, 1f)
        }
        fun awaitBanner(index: Int) {
            val count = ui.activity.resources.getQuantityString(R.plurals.batch_banner_pages, selected.size, index, selected.size)
            ui.waitUntil(10_000) {
                ui.onAllNodes(hasTestTag("batch-banner-value") and hasText(count), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("batch-banner-value", useUnmergedTree = true).assertTextEquals(count)
        }
        try {
            ui.waitUntil(30_000) { waiting.get() == items.first().id }
            awaitBanner(1) // Document page 2, before any page has completed.
            click("batch-status-banner")
            awaitTag("batch-item-${selected.first()}")
            ui.onNodeWithTag(last).assertIsNotDisplayed()
            gates.getValue(items.first().id).countDown()
            ui.waitUntil(60_000) { waiting.get() == items.last().id }
            awaitLast()
            checkFooter("batch-background", "batch-cancel")
            capture("s12-follow")
            click("batch-background")
            awaitTag("batch-status-banner")
            // One success and 18 skips: item 20 (document page 40) is still in PREPARING.
            awaitBanner(20)
            capture("s01-batch-running")
            click("batch-status-banner")
            awaitLast()
        } finally {
            gates.values.forEach { it.countDown() }
            runner.join()
        }
        awaitEnabled("batch-retry")
        checkFooter("batch-close", "batch-retry")
        assertEquals(BatchJobStatus.PARTIAL_FAILED, source.batch.getJob(job.id)?.status)
        assertEquals(2, source.batch.getJob(job.id)?.completedItems)
        click("batch-back")
        awaitResult(R.string.batch_banner_partial)
        capture("s01-batch-partial")
        click("batch-banner-dismiss")
        ui.onNodeWithTag("batch-status-banner").assertDoesNotExist()
        // Hiding a result must not delete it or remove the retry route.
        assertEquals(BatchJobStatus.PARTIAL_FAILED, source.batch.getJob(job.id)?.status)
        click("recover-drafts")
        awaitTag("batch-recover-open-${job.id}")
    }

    private fun awaitResult(label: Int) {
        awaitEnabled("batch-banner-dismiss")
        ui.onNodeWithTag("batch-banner-value", useUnmergedTree = true)
            .assertTextEquals(context.getString(label))
    }

    @Test fun ownerReopensProgressWhileOtherDocumentExplainsConflictUntilEnd() = runBlocking {
        importSyntheticModel()
        val (owner, pages) = seedDocument(1)
        val source = data()
        try {
            val (other, otherPages) = seedDocument(1)
            val job = source.batch.createJob(owner)
            awaitTag("batch-status-banner")
            click("document-$owner")
            click("document-ai")
            awaitTag("batch-item-${pages.single()}")
            click("batch-background")
            click("document-back")
            click("document-$other")
            awaitTag("page-${otherPages.single()}")
            val ai = ui.onNodeWithTag("document-ai")
            ai.assertIsNotEnabled().performTouchInput { click(center) }
            val explanation = context.getString(R.string.batch_other_document)
            ui.waitUntil(10_000) { ui.onAllNodesWithText(explanation).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("batch-ai-start").assertDoesNotExist()
            assertEquals(1, source.batch.observeJobs().first().count { it.status == BatchJobStatus.QUEUED })
            capture("s04-batch-conflict")
            source.batch.cancelJob(job.id)
            awaitResult(R.string.batch_status_cancelled)
            awaitEnabled("document-ai")
            ui.waitUntil(10_000) { ui.onAllNodesWithText(explanation).fetchSemanticsNodes().isEmpty() }
            click("document-ai")
            awaitEnabled("batch-ai-start")
        } finally {
            source.batch.observeJobs().first().filter { it.documentId == owner }.forEach {
                source.batch.cancelJob(it.id)
                source.batch.dismissJob(it.id)
            }
            source.documents.deleteDocuments(setOf(owner))
        }
        Unit
    }

    @Test fun terminalBannerIsRetainedUntilAcknowledgedAndNewerWorkWins() = runBlocking {
        importSyntheticModel()
        val (doc, pages) = seedDocument(1)
        val source = data()
        val first = source.batch.createJob(doc)
        awaitTag("batch-status-banner")
        source.batch.runJob(first.id)
        awaitResult(R.string.batch_status_completed)
        click("batch-status-banner")
        awaitEnabled("batch-close")
        val dispatcher = ui.activity.onBackPressedDispatcher
        val arrow = ui.onNodeWithTag("batch-back")
        val origin = arrow.fetchSemanticsNode().positionInRoot.x
        for (edge in listOf(BackEventCompat.EDGE_LEFT, BackEventCompat.EDGE_RIGHT)) {
            val left = edge == BackEventCompat.EDGE_LEFT
            ui.runOnIdle {
                dispatcher.dispatchOnBackStarted(BackEventCompat(if (left) 0f else 900f, 120f, 0f, edge))
            }
            ui.runOnIdle {
                dispatcher.dispatchOnBackProgressed(BackEventCompat(if (left) 200f else 700f, 120f, 0.5f, edge))
            }
            val x = arrow.fetchSemanticsNode().positionInRoot.x
            assertTrue(if (left) x > origin else x < origin)
            ui.onNodeWithTag("batch-status-banner").assertExists()
            if (left) {
                ui.runOnIdle { dispatcher.dispatchOnBackCancelled() }
                assertEquals(origin, arrow.fetchSemanticsNode().positionInRoot.x, 1f)
                ui.onNodeWithTag("batch-close").assertIsDisplayed()
            } else {
                ui.runOnIdle { dispatcher.onBackPressed() }
            }
        }
        arrow.assertDoesNotExist()
        awaitResult(R.string.batch_status_completed)
        ui.activityRule.scenario.recreate()
        awaitResult(R.string.batch_status_completed)

        val second = source.batch.createJob(doc)
        ui.waitUntil(15_000) {
            ui.onAllNodesWithTag("batch-banner-dismiss").fetchSemanticsNodes().isEmpty()
        }
        awaitTag("batch-status-banner")
        source.batch.cancelJob(second.id)
        awaitResult(R.string.batch_status_cancelled)
        click("batch-status-banner")
        click("batch-close")
        awaitTag("document-$doc")
        ui.onNodeWithTag("batch-status-banner").assertDoesNotExist()
        assertEquals(BatchJobStatus.COMPLETED, source.batch.getJob(first.id)?.status)
        assertEquals(BatchJobStatus.CANCELLED, source.batch.getJob(second.id)?.status)

        val draft = source.documents.beginDraft(pages.single())
        val failed = source.batch.createJob(doc)
        awaitTag("batch-status-banner")
        source.batch.runJob(failed.id)
        awaitResult(R.string.batch_status_failed)
        click("batch-banner-dismiss")
        ui.onNodeWithTag("batch-status-banner").assertDoesNotExist()
        assertEquals(BatchJobStatus.FAILED, source.batch.getJob(failed.id)?.status)
        source.documents.discardDraft(draft.pageId, draft.token, draft.generation)
    }

    @Test fun resumeAndRetryTrackResultsWithoutObservingAnActiveSnapshot() = runBlocking {
        importSyntheticModel()
        val (doc, pages) = seedDocument(1)
        val source = data()
        val jobs = source.batch
        val attempt = jobs.createJob(doc)
        jobs.recoverInterruptedJobs()
        val pending = source.documents.beginDraft(pages.single())
        var tracked: String? = null
        // No jobs collector feeds this marker. Even a conflict on the first page must be retained.
        assertTrue(prepareTrackedBatch(attempt.id, jobs::prepareResume) { tracked = it })
        assertEquals(attempt.id, tracked)
        jobs.runJob(attempt.id)
        assertEquals(BatchJobStatus.FAILED, jobs.getJob(checkNotNull(tracked))?.status)
        source.documents.discardDraft(pending.pageId, pending.token, pending.generation)
        tracked = null // previous result was dismissed
        assertTrue(prepareTrackedBatch(attempt.id, jobs::prepareRetryFailed) { tracked = it })
        assertEquals(attempt.id, tracked)
        jobs.runJob(attempt.id)
        assertEquals(BatchJobStatus.COMPLETED, jobs.getJob(checkNotNull(tracked))?.status)
        tracked = "other-result"
        assertTrue(!prepareTrackedBatch(attempt.id, jobs::prepareRetryFailed) { tracked = it })
        assertEquals("other-result", tracked)
    }

    @Test fun recoveryLabelsFollowTheVisibleDocument() = runBlocking {
        importSyntheticModel()
        val (draftDoc, pages) = seedDocument(1)
        val source = data()
        try {
            val (jobDoc, _) = seedDocument(1)
            source.documents.savePhysicalSize(source.documents.beginDraft(pages.single()), MmSize(80.0, 80.0))
            source.batch.createJob(jobDoc)
            source.batch.recoverInterruptedJobs()

            fun awaitLabel(tag: String, label: Int, count: Int) {
                val match = hasTestTag(tag) and hasText(ui.activity.getString(label, count))
                ui.waitUntil(15_000) { ui.onAllNodes(match).fetchSemanticsNodes().isNotEmpty() }
            }
            awaitLabel("recover-drafts", R.string.recover_center_count, 2)
            click("document-$jobDoc")
            awaitLabel("detail-recover", R.string.recover_center_count, 1)
            click("document-back")
            click("document-$draftDoc")
            awaitLabel("detail-recover", R.string.recover_drafts_count, 1)
        } finally {
            source.documents.deleteDocuments(setOf(draftDoc))
        }
    }

    @Test fun resumeFromProgressRetainsImmediateConflictFailure() = runBlocking {
        importSyntheticModel()
        val (doc, pages) = seedDocument(1)
        val source = data()
        val job = source.batch.createJob(doc)
        source.batch.recoverInterruptedJobs()
        val draft = source.documents.beginDraft(pages.single())
        click("recover-drafts")
        awaitTag("recover-job-${job.id}")
        ui.onNodeWithTag("recover-job-${job.id}").performSemanticsAction(
            androidx.compose.ui.semantics.SemanticsActions.OnClick
        )
        click("batch-resume")
        awaitEnabled("batch-retry")
        click("batch-back")
        awaitResult(R.string.batch_status_failed)
        click("batch-banner-dismiss")
        ui.onNodeWithTag("batch-status-banner").assertDoesNotExist()
        source.documents.discardDraft(draft.pageId, draft.token, draft.generation)
    }

    @Test
    fun homeRecoveryCenterResumesInterruptedBatchJob() {
        importSyntheticModel()
        val (docId, pages) = seedDocument(2)
        val jobId = runBlocking {
            val d = data()
            val job = d.batch.createJob(docId)
            d.batch.recoverInterruptedJobs()
            assertEquals(BatchJobStatus.PAUSED_INTERRUPTED, d.batch.getJob(job.id)?.status)
            job.id
        }
        jobIds.add(jobId)

        // S01 Home shows unified S34 recovery button for the interrupted batch job.
        click("recover-drafts")
        click("batch-recover-resume-$jobId")

        // Opens S12 and runs via real BatchRestorationService until Completed.
        awaitEnabled("batch-close", timeoutMs = 60_000)
        click("batch-back")
        awaitResult(R.string.batch_status_completed)
        click("batch-status-banner")
        click("batch-close")
        ui.onNodeWithTag("batch-status-banner").assertDoesNotExist()

        runBlocking {
            val d = data()
            assertEquals(BatchJobStatus.COMPLETED, d.batch.getJob(jobId)?.status)
            for (pageId in pages) {
                assertEquals("CPU", d.documents.renderSnapshot(pageId).restoration?.actualBackend)
            }
        }
    }

    @Test
    fun partialFailedJobReentersFromRecoveryCenterAndRetriesFailedPageOnly() {
        importSyntheticModel()
        val (docId, pages) = seedDocument(2)
        val (jobId, page1RevBeforeRetry) = runBlocking {
            val d = data()
            // Put an uncommitted draft on page 2 so batch ends in PARTIAL_FAILED while in background.
            val draft = d.documents.beginDraft(pages[1])
            val job = d.batch.createJob(docId)
            d.batch.runJob(job.id)
            assertEquals(BatchJobStatus.PARTIAL_FAILED, d.batch.getJob(job.id)?.status)
            d.documents.discardDraft(pages[1], draft.token, draft.generation)
            job.id to d.documents.renderSnapshot(pages[0]).revision.id
        }
        jobIds.add(jobId)

        // S01 Home surfaces PARTIAL_FAILED job in S34 -> View/Retry opens S12 -> Retry failed runs page 2 only.
        click("recover-drafts")
        click("batch-recover-open-$jobId")
        click("batch-retry")
        ui.waitUntil(60_000) {
            ui.onAllNodesWithTag("batch-retry").fetchSemanticsNodes().isEmpty() &&
                ui.onAllNodesWithTag("batch-close").fetchSemanticsNodes().isNotEmpty()
        }
        click("batch-back")
        awaitResult(R.string.batch_status_completed)
        click("batch-status-banner")
        click("batch-close")

        runBlocking {
            val d = data()
            val finished = checkNotNull(d.batch.getJob(jobId))
            assertEquals(BatchJobStatus.COMPLETED, finished.status)
            assertEquals(2, finished.completedItems)
            assertEquals(0, finished.failedItems)
            assertEquals(page1RevBeforeRetry, d.documents.renderSnapshot(pages[0]).revision.id)
            assertEquals("CPU", d.documents.renderSnapshot(pages[1]).restoration?.actualBackend)
        }
    }
}
