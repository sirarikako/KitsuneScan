package com.kitsunescan.engine.ai

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.room.withTransaction
import com.kitsunescan.core.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

enum class BatchStage { PREPARING, LOADING_MODEL, INFERRING, SAVING }

data class BatchLiveProgress(
    val jobId: String,
    val documentName: String,
    val currentItemId: String?,
    val currentPageNumber: Int,
    val currentIndex: Int,
    val totalItems: Int,
    val completedItems: Int,
    val failedItems: Int,
    val tileCompleted: Int = 0,
    val tileTotal: Int = 0,
    val stage: BatchStage = BatchStage.PREPARING
) {
    val processedItems get() = completedItems + failedItems

    // Counts and tile events must come from the same page. Saving follows the last tile.
    val overallFraction: Float get() {
        val page = when {
            stage == BatchStage.SAVING -> 1f
            stage == BatchStage.INFERRING && tileTotal > 0 -> (tileCompleted.toFloat() / tileTotal).coerceIn(0f, 1f)
            else -> 0f
        }
        return ((processedItems + page) / totalItems.coerceAtLeast(1)).coerceIn(0f, 1f)
    }
}

/** Room can publish the next count before the live page changes, or lag behind the last callback. */
internal fun ProcessingJobRow.overallProgress(live: BatchLiveProgress?, previous: Float): Float {
    val persisted = ((completedItems + failedItems).toFloat() / totalItems.coerceAtLeast(1)).coerceIn(0f, 1f)
    if (status != BatchJobStatus.RUNNING) return persisted
    val current = live?.takeIf { it.jobId == id }?.overallFraction ?: 0f
    return maxOf(persisted, current, previous)
}

/**
 * Durable multi-page batch restoration queue manager.
 *
 * Guarantees:
 * - Freezes model identity, configuration, and per-page committed head/geometry at job creation.
 * - Executes serially, reusing the engine's cached session across pages.
 * - Commits each page atomically upon completion so process death never loses finished pages.
 * - Skips pages with active edit drafts or modified geometry/head instead of overwriting user edits.
 * - Recovers interrupted jobs on startup without re-running already committed pages.
 */
class BatchRestorationManager internal constructor(
    private val db: ScanDatabase,
    private val documents: DocumentRepository,
    private val models: ModelRepository,
    private val aiPreferences: LocalAiPreferences,
    private val engine: RestorationEngine
) {
    private val dao = db.jobs()
    private val runMutex = Mutex()
    private val controlLock = Any()

    private var activeExecutionJob: Job? = null
    private var runningJobId: String? = null
    private var cancelRequestedJobId: String? = null
    private var timeoutRequestedJobId: String? = null

    private val _liveProgress = MutableStateFlow<BatchLiveProgress?>(null)
    val liveProgress: StateFlow<BatchLiveProgress?> = _liveProgress.asStateFlow()

    fun observeJobs(): Flow<List<ProcessingJobRow>> = dao.observeJobs()
    fun observeJob(jobId: String): Flow<ProcessingJobRow?> = dao.observeJob(jobId)
    fun observeItems(jobId: String): Flow<List<ProcessingJobItemRow>> = dao.observeItems(jobId)
    fun observeActiveOrInterruptedJobs(): Flow<List<ProcessingJobRow>> = dao.observeActiveOrInterruptedJobs()

    suspend fun getJob(jobId: String): ProcessingJobRow? = dao.getJob(jobId)
    suspend fun getItems(jobId: String): List<ProcessingJobItemRow> = dao.items(jobId)

    /**
     * Startup recovery: any job left in RUNNING or QUEUED state after process death is transitioned
     * to PAUSED_INTERRUPTED (with in-flight RUNNING items reset to PENDING) so the user can resume
     * unfinished pages or cancel remaining pages without re-inferring already completed pages.
     */
    suspend fun recoverInterruptedJobs() = db.withTransaction {
        val now = System.currentTimeMillis()
        for (job in dao.activeJobs()) {
            dao.resetRunningItemsToPending(job.id, now)
            val items = dao.items(job.id)
            val completed = items.count { it.status == BatchItemStatus.COMPLETED }
            val failed = items.count { it.status == BatchItemStatus.FAILED || it.status == BatchItemStatus.SKIPPED_CONFLICT }
            val pending = items.count { it.status == BatchItemStatus.PENDING }
            val recoveredStatus = when {
                pending > 0 -> BatchJobStatus.PAUSED_INTERRUPTED
                failed > 0 && completed > 0 -> BatchJobStatus.PARTIAL_FAILED
                failed > 0 -> BatchJobStatus.FAILED
                else -> BatchJobStatus.COMPLETED
            }
            dao.updateJob(job.id, recoveredStatus, completed, failed, now, job.errorMessage)
        }
    }

    /**
     * Create a durable multi-page batch job freezing the current default model, AI parameters,
     * and each target page's committed head/geometry revision.
     */
    suspend fun createJob(
        documentId: String,
        selectedPageIds: Set<String>? = null,
        parameters: LocalRestorationParameters = aiPreferences.current
    ): ProcessingJobRow {
        val model = models.defaultModel()
            ?: throw IllegalStateException("No local AI model installed")
        val config = parameters.toRestorationConfig()
        val now = System.currentTimeMillis()
        val jobId = UUID.randomUUID().toString()
        return db.withTransaction {
            if (dao.activeJobs().isNotEmpty()) {
                throw IllegalStateException("A batch restoration job is already running")
            }
            val doc = checkNotNull(documents.document(documentId)) { "Document not found" }
            val allPages = documents.pages(documentId)
            val targetPages = if (selectedPageIds.isNullOrEmpty()) {
                allPages
            } else {
                allPages.filter { it.id in selectedPageIds }
            }
            require(targetPages.isNotEmpty()) { "No pages selected for batch restoration" }
            val items = targetPages.mapIndexed { index, page ->
                val head = documents.head(page.id)
                val snapshot = documents.renderSnapshot(page.id, head.revisionId)
                // Active drafts remain skipped by the existing execution conflict check.
                if (!documents.hasActiveDraft(page.id)) {
                    parameters.resolveQuality(snapshot.geometry.width, snapshot.geometry.height)
                }
                ProcessingJobItemRow(
                    id = UUID.randomUUID().toString(),
                    jobId = jobId,
                    pageId = page.id,
                    position = index,
                    pageNumber = page.position + 1,
                    expectedHeadRevisionId = head.revisionId,
                    expectedHeadGeneration = head.generation,
                    expectedGeometryId = snapshot.geometry.id,
                    status = BatchItemStatus.PENDING,
                    updatedAt = now
                )
            }
            val job = ProcessingJobRow(
                id = jobId,
                documentId = doc.id,
                documentName = doc.name,
                modelId = model.id,
                modelName = model.displayName,
                modelVersion = model.version,
                modelSha256 = model.sha256,
                backend = config.backend,
                serializedParameters = config.serializedParameters,
                status = BatchJobStatus.QUEUED,
                totalItems = items.size,
                completedItems = 0,
                failedItems = 0,
                createdAt = now,
                updatedAt = now
            )
            dao.insertJob(job)
            dao.insertItems(items)
            job
        }
    }

    /** Launch the mediaProcessing foreground service for a queued or resumed job. */
    fun startInForeground(context: Context, jobId: String) {
        val appContext = context.applicationContext
        val intent = Intent(appContext, BatchRestorationService::class.java).apply {
            action = BatchRestorationService.ACTION_RUN_JOB
            putExtra(BatchRestorationService.EXTRA_JOB_ID, jobId)
        }
        ContextCompat.startForegroundService(appContext, intent)
    }

    /**
     * Launch the foreground service safely. If Android refuses or fails to start the foreground service,
     * immediately transition the job out of QUEUED/RUNNING into a recoverable state so it never blocks
     * future batch jobs and preserves any completed pages.
     */
    suspend fun launchJobInForeground(context: Context, jobId: String): Result<Unit> {
        return try {
            startInForeground(context, jobId)
            Result.success(Unit)
        } catch (error: Exception) {
            markJobInterruptedInDb(jobId, error.message ?: error.javaClass.simpleName)
            Result.failure(error)
        }
    }

    /**
     * Safety net invoked by [BatchRestorationService] if execution exits unexpectedly while the job
     * is still marked QUEUED or RUNNING in Room.
     */
    suspend fun ensureJobNotStuckActive(jobId: String, reason: String? = null) {
        val current = dao.getJob(jobId) ?: return
        if (current.status == BatchJobStatus.RUNNING || current.status == BatchJobStatus.QUEUED) {
            markJobInterruptedInDb(jobId, reason ?: current.errorMessage)
        }
    }

    /**
     * Prepare an interrupted job to resume ONLY its unfinished (PENDING) pages without re-inferring
     * already completed pages. Validates the frozen model identity before queueing.
     */
    suspend fun prepareResume(jobId: String): Boolean = db.withTransaction {
        if (dao.activeJobs().any { it.id != jobId }) return@withTransaction false
        val job = dao.getJob(jobId) ?: return@withTransaction false
        if (job.status != BatchJobStatus.PAUSED_INTERRUPTED && job.status != BatchJobStatus.QUEUED) {
            return@withTransaction false
        }
        val installed = models.modelById(job.modelId)
        if (installed == null || installed.version != job.modelVersion || installed.sha256 != job.modelSha256) {
            dao.updateJob(
                jobId = job.id,
                status = BatchJobStatus.FAILED,
                completedItems = job.completedItems,
                failedItems = job.failedItems,
                updatedAt = System.currentTimeMillis(),
                errorMessage = "Frozen model is missing or changed; please start a new batch job."
            )
            return@withTransaction false
        }
        val now = System.currentTimeMillis()
        dao.resetRunningItemsToPending(jobId, now)
        val items = dao.items(jobId)
        val pending = items.count { it.status == BatchItemStatus.PENDING }
        if (pending == 0) return@withTransaction false
        val completed = items.count { it.status == BatchItemStatus.COMPLETED }
        val failed = items.count { it.status == BatchItemStatus.FAILED || it.status == BatchItemStatus.SKIPPED_CONFLICT }
        dao.updateJob(jobId, BatchJobStatus.QUEUED, completed, failed, now, null)
        true
    }

    /**
     * Reset FAILED or SKIPPED_CONFLICT items (never COMPLETED items) back to PENDING against
     * their current committed head so the user can retry failed pages.
     */
    suspend fun prepareRetryFailed(jobId: String): Boolean = db.withTransaction {
        if (dao.activeJobs().any { it.id != jobId }) return@withTransaction false
        val job = dao.getJob(jobId) ?: return@withTransaction false
        if (job.status != BatchJobStatus.PARTIAL_FAILED && job.status != BatchJobStatus.FAILED) {
            return@withTransaction false
        }
        val installed = models.modelById(job.modelId)
        if (installed == null || installed.version != job.modelVersion || installed.sha256 != job.modelSha256) {
            dao.updateJob(
                jobId = job.id,
                status = BatchJobStatus.FAILED,
                completedItems = job.completedItems,
                failedItems = job.failedItems,
                updatedAt = System.currentTimeMillis(),
                errorMessage = "Frozen model is missing or changed; please start a new batch job."
            )
            return@withTransaction false
        }
        val now = System.currentTimeMillis()
        val items = dao.items(jobId)
        var resetCount = 0
        for (item in items) {
            if (item.status == BatchItemStatus.FAILED || item.status == BatchItemStatus.SKIPPED_CONFLICT) {
                val head = runCatching { documents.head(item.pageId) }.getOrNull() ?: continue
                val snapshot = runCatching { documents.renderSnapshot(item.pageId, head.revisionId) }.getOrNull() ?: continue
                dao.resetItemForRetry(item.id, head.revisionId, head.generation, snapshot.geometry.id, now)
                resetCount++
            }
        }
        if (resetCount == 0) return@withTransaction false
        val updatedItems = dao.items(jobId)
        val completed = updatedItems.count { it.status == BatchItemStatus.COMPLETED }
        val failed = updatedItems.count { it.status == BatchItemStatus.FAILED || it.status == BatchItemStatus.SKIPPED_CONFLICT }
        dao.updateJob(jobId, BatchJobStatus.QUEUED, completed, failed, now, null)
        true
    }

    /** Cancel an active, queued, or interrupted batch job while preserving all already-completed pages. */
    suspend fun cancelJob(jobId: String) {
        val toCancel: Job? = synchronized(controlLock) {
            cancelRequestedJobId = jobId
            if (runningJobId == jobId) activeExecutionJob else null
        }
        if (toCancel != null) {
            toCancel.cancel()
        } else {
            markJobCancelledInDb(jobId)
        }
    }

    /** Called by BatchRestorationService.onTimeout to pause cleanly instead of crashing or losing finished pages. */
    fun interruptJobForTimeout(jobId: String?) {
        val toInterrupt: Job? = synchronized(controlLock) {
            val target = jobId ?: runningJobId ?: return@synchronized null
            timeoutRequestedJobId = target
            if (runningJobId == target) activeExecutionJob else null
        }
        toInterrupt?.cancel()
    }

    suspend fun dismissJob(jobId: String) {
        val job = dao.getJob(jobId) ?: return
        if (job.status == BatchJobStatus.RUNNING || job.status == BatchJobStatus.QUEUED) return
        dao.deleteJob(jobId)
    }

    /**
     * Execute a queued or resumed job serially. Can be driven by [BatchRestorationService] or directly
     * in deterministic instrumentation tests.
     */
    suspend fun runJob(
        jobId: String,
        onProgress: ((BatchLiveProgress) -> Unit)? = null
    ) = runMutex.withLock {
        val initialJob = dao.getJob(jobId) ?: return@withLock
        if (initialJob.status != BatchJobStatus.QUEUED &&
            initialJob.status != BatchJobStatus.RUNNING &&
            initialJob.status != BatchJobStatus.PAUSED_INTERRUPTED
        ) {
            return@withLock
        }

        val currentJob = currentCoroutineContext().job
        synchronized(controlLock) {
            runningJobId = jobId
            activeExecutionJob = currentJob
            if (cancelRequestedJobId == jobId) {
                // Cancelled before execution started.
                currentJob.cancel()
            }
        }

        (engine as? LocalRestorationAdapter)?.beginBatch()
        try {
            currentCoroutineContext().ensureActive()
            val installedModel = models.modelById(initialJob.modelId)
            if (installedModel == null ||
                installedModel.version != initialJob.modelVersion ||
                installedModel.sha256 != initialJob.modelSha256
            ) {
                val now = System.currentTimeMillis()
                dao.updateJob(
                    jobId = jobId,
                    status = BatchJobStatus.FAILED,
                    completedItems = initialJob.completedItems,
                    failedItems = initialJob.failedItems,
                    updatedAt = now,
                    errorMessage = "Frozen model is missing or changed; please start a new batch job."
                )
                return@withLock
            }

            val modelRef = ModelReference(initialJob.modelId, initialJob.modelVersion, initialJob.modelSha256)
            val config = RestorationConfig(initialJob.backend, initialJob.serializedParameters)

            var items = dao.items(jobId)
            var completedCount = items.count { it.status == BatchItemStatus.COMPLETED }
            var failedCount = items.count { it.status == BatchItemStatus.FAILED || it.status == BatchItemStatus.SKIPPED_CONFLICT }

            dao.updateJob(jobId, BatchJobStatus.RUNNING, completedCount, failedCount, System.currentTimeMillis(), null)

            for (item in items) {
                if (item.status != BatchItemStatus.PENDING) continue
                checkNotInterrupted(jobId)

                val itemIndex = item.position + 1
                fun publishProgress(stage: BatchStage, tileDone: Int = 0, tileTotal: Int = 0) {
                    val live = BatchLiveProgress(
                        jobId = jobId,
                        documentName = initialJob.documentName,
                        currentItemId = item.id,
                        currentPageNumber = item.pageNumber,
                        currentIndex = itemIndex,
                        totalItems = initialJob.totalItems,
                        completedItems = completedCount,
                        failedItems = failedCount,
                        tileCompleted = tileDone,
                        tileTotal = tileTotal,
                        stage = stage
                    )
                    _liveProgress.value = live
                    onProgress?.invoke(live)
                }

                BatchTrace.active?.stage("db-next")
                dao.updateItem(item.id, BatchItemStatus.RUNNING, null, null, null, System.currentTimeMillis())
                publishProgress(BatchStage.PREPARING)

                // Verify page still exists, has no active draft, and still matches frozen head/geometry.
                val conflictReason = verifyCommittedItemUnchanged(item)
                if (conflictReason != null) {
                    failedCount++
                    val now = System.currentTimeMillis()
                    db.withTransaction {
                        dao.updateItem(item.id, BatchItemStatus.SKIPPED_CONFLICT, null, null, conflictReason, now)
                        dao.updateJob(jobId, BatchJobStatus.RUNNING, completedCount, failedCount, now, null)
                    }
                    continue
                }

                val snapshot = runCatching {
                    documents.renderSnapshot(item.pageId, item.expectedHeadRevisionId)
                }.getOrNull()
                if (snapshot == null || snapshot.geometry.id != item.expectedGeometryId) {
                    failedCount++
                    val now = System.currentTimeMillis()
                    db.withTransaction {
                        dao.updateItem(
                            item.id,
                            BatchItemStatus.SKIPPED_CONFLICT,
                            null,
                            null,
                            "Page geometry or revision changed before processing",
                            now
                        )
                        dao.updateJob(jobId, BatchJobStatus.RUNNING, completedCount, failedCount, now, null)
                    }
                    continue
                }

                val request = RestorationRequest(
                    jobId = UUID.randomUUID().toString(),
                    pageId = item.pageId,
                    geometryRevisionId = snapshot.geometry.id,
                    inputAssetId = snapshot.page.sourceAssetId,
                    model = modelRef,
                    config = config,
                    outputTargetId = UUID.randomUUID().toString()
                )

                var result: RestorationResult? = null
                try {
                    var failureReason: String? = null
                    try {
                        engine.process(request).collect { event ->
                            when (event) {
                                RestorationEvent.Preparing -> publishProgress(BatchStage.PREPARING)
                                RestorationEvent.LoadingModel -> publishProgress(BatchStage.LOADING_MODEL)
                                is RestorationEvent.Progress -> publishProgress(BatchStage.INFERRING, event.completed, event.total)
                                RestorationEvent.Saving -> publishProgress(BatchStage.SAVING)
                                is RestorationEvent.Completed -> result = event.result
                                is RestorationEvent.Failed -> failureReason = event.reason
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        failureReason = error.message ?: error.javaClass.simpleName
                    }

                    checkNotInterrupted(jobId)

                    val output = result
                    if (failureReason != null || output == null || !output.aligned || output.outputAssetId == null ||
                        output.jobId != request.jobId || output.outputTargetId != request.outputTargetId ||
                        output.geometryRevisionId != request.geometryRevisionId
                    ) {
                        failedCount++
                        val now = System.currentTimeMillis()
                        db.withTransaction {
                            dao.updateItem(
                                item.id,
                                BatchItemStatus.FAILED,
                                null,
                                null,
                                failureReason ?: "Restoration did not complete",
                                now
                            )
                            dao.updateJob(jobId, BatchJobStatus.RUNNING, completedCount, failedCount, now, null)
                        }
                        continue
                    }

                    val actualBackend = output.execution?.actualBackend ?: config.backend
                    BatchTrace.active?.stage("db-commit")
                    val persistedConfigJson = output.execution?.configJson ?: config.serializedParameters
                    val restorationRow = RestorationRow(
                        id = UUID.randomUUID().toString(),
                        geometryId = snapshot.geometry.id,
                        inputAssetId = request.inputAssetId,
                        outputAssetId = output.outputAssetId,
                        modelId = modelRef.id,
                        modelVersion = modelRef.version,
                        modelSha256 = modelRef.sha256,
                        configJson = persistedConfigJson,
                        actualBackend = actualBackend,
                        width = snapshot.geometry.width,
                        height = snapshot.geometry.height,
                        aligned = true,
                        binaryReferenceAssetId = output.binaryReferenceAssetId,
                        whiteBackground = output.whiteBackground,
                        rgbReferenceAssetId = output.rgbReferenceAssetId
                    )

                    try {
                        val now = System.currentTimeMillis()
                        db.withTransaction {
                            // Release this item's input pin before compaction. Both writes roll back together.
                            dao.updateItem(
                                itemId = item.id,
                                status = BatchItemStatus.COMPLETED,
                                outputRestorationId = restorationRow.id,
                                actualBackend = restorationRow.actualBackend,
                                errorMessage = null,
                                updatedAt = now
                            )
                            documents.commitBatchRestoration(
                                pageId = item.pageId,
                                expectedHeadRevisionId = item.expectedHeadRevisionId,
                                expectedHeadGeneration = item.expectedHeadGeneration,
                                row = restorationRow
                            )
                            completedCount++
                            dao.updateJob(jobId, BatchJobStatus.RUNNING, completedCount, failedCount, now, null)
                        }
                    } catch (_: EditConflictException) {
                        failedCount++
                        val now = System.currentTimeMillis()
                        db.withTransaction {
                            dao.updateItem(
                                item.id,
                                BatchItemStatus.SKIPPED_CONFLICT,
                                null,
                                null,
                                "Page was edited during batch processing; skipped to preserve edits",
                                now
                            )
                            dao.updateJob(jobId, BatchJobStatus.RUNNING, completedCount, failedCount, now, null)
                        }
                    } catch (error: Exception) {
                        failedCount++
                        val now = System.currentTimeMillis()
                        db.withTransaction {
                            dao.updateItem(
                                item.id,
                                BatchItemStatus.FAILED,
                                null,
                                null,
                                error.message ?: error.javaClass.simpleName,
                                now
                            )
                            dao.updateJob(jobId, BatchJobStatus.RUNNING, completedCount, failedCount, now, null)
                        }
                    }
                } finally {
                    BatchTrace.active?.stage("cleanup")
                    // On cancellation or conflict dispose only assets still unbound in Room.
                    if (engine is LocalRestorationAdapter) result?.let {
                        engine.discardCandidateAssets(it.outputAssetId, it.binaryReferenceAssetId ?: it.rgbReferenceAssetId)
                    }
                }
            }

            // Recompute final status cleanly from persisted rows.
            items = dao.items(jobId)
            val finalCompleted = items.count { it.status == BatchItemStatus.COMPLETED }
            val finalFailed = items.count { it.status == BatchItemStatus.FAILED || it.status == BatchItemStatus.SKIPPED_CONFLICT }
            val finalStatus = when {
                finalFailed == 0 -> BatchJobStatus.COMPLETED
                finalCompleted > 0 -> BatchJobStatus.PARTIAL_FAILED
                else -> BatchJobStatus.FAILED
            }
            dao.updateJob(jobId, finalStatus, finalCompleted, finalFailed, System.currentTimeMillis(), null)
        } catch (cancelled: CancellationException) {
            // Only explicit user cancel transitions to CANCELLED; timeout, service destroy, or scope cancellation
            // transitions to PAUSED_INTERRUPTED so unfinished pages remain resumable from S34.
            val isUserCancel = synchronized(controlLock) { cancelRequestedJobId == jobId }
            withContext(NonCancellable) {
                if (isUserCancel) {
                    markJobCancelledInDb(jobId)
                } else {
                    markJobInterruptedInDb(jobId)
                }
            }
            throw cancelled
        } catch (error: Exception) {
            withContext(NonCancellable) {
                markJobInterruptedInDb(jobId, error.message ?: error.javaClass.simpleName)
            }
            throw error
        } finally {
            _liveProgress.value = null
            synchronized(controlLock) {
                if (runningJobId == jobId) {
                    runningJobId = null
                    activeExecutionJob = null
                }
                if (cancelRequestedJobId == jobId) cancelRequestedJobId = null
                if (timeoutRequestedJobId == jobId) timeoutRequestedJobId = null
            }
            withContext(NonCancellable) {
                (engine as? LocalRestorationAdapter)?.endBatch()
                Unit
            }
        }
    }

    private suspend fun checkNotInterrupted(jobId: String) {
        currentCoroutineContext().ensureActive()
        val interrupted = synchronized(controlLock) {
            cancelRequestedJobId == jobId || timeoutRequestedJobId == jobId
        }
        if (interrupted) throw CancellationException("Batch job interrupted")
    }

    private suspend fun verifyCommittedItemUnchanged(item: ProcessingJobItemRow): String? {
        if (documents.hasActiveDraft(item.pageId)) {
            return "Page has an uncommitted edit draft"
        }
        val head = runCatching { documents.head(item.pageId) }.getOrNull()
            ?: return "Page was removed"
        if (head.revisionId != item.expectedHeadRevisionId || head.generation != item.expectedHeadGeneration) {
            return "Page version changed after job started"
        }
        return null
    }

    private suspend fun markJobCancelledInDb(jobId: String) = db.withTransaction {
        val job = dao.getJob(jobId) ?: return@withTransaction
        val now = System.currentTimeMillis()
        dao.cancelRemainingItems(jobId, now)
        val items = dao.items(jobId)
        val completed = items.count { it.status == BatchItemStatus.COMPLETED }
        val failed = items.count { it.status == BatchItemStatus.FAILED || it.status == BatchItemStatus.SKIPPED_CONFLICT }
        dao.updateJob(jobId, BatchJobStatus.CANCELLED, completed, failed, now, job.errorMessage)
    }

    private suspend fun markJobInterruptedInDb(jobId: String, errorMessage: String? = null) = db.withTransaction {
        val job = dao.getJob(jobId) ?: return@withTransaction
        val now = System.currentTimeMillis()
        dao.resetRunningItemsToPending(jobId, now)
        val items = dao.items(jobId)
        val completed = items.count { it.status == BatchItemStatus.COMPLETED }
        val failed = items.count { it.status == BatchItemStatus.FAILED || it.status == BatchItemStatus.SKIPPED_CONFLICT }
        val pending = items.count { it.status == BatchItemStatus.PENDING }
        val status = if (pending > 0) BatchJobStatus.PAUSED_INTERRUPTED else {
            if (failed > 0 && completed > 0) BatchJobStatus.PARTIAL_FAILED
            else if (failed > 0) BatchJobStatus.FAILED
            else BatchJobStatus.COMPLETED
        }
        dao.updateJob(jobId, status, completed, failed, now, errorMessage ?: job.errorMessage)
    }
}
