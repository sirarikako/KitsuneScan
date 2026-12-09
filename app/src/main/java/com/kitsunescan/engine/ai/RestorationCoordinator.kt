package com.kitsunescan.engine.ai

import android.graphics.Bitmap
import com.kitsunescan.core.data.DocumentRepository
import com.kitsunescan.core.data.EditDraftRow
import com.kitsunescan.core.data.MaskRow
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.data.RestorationRow
import com.kitsunescan.engine.renderer.PageRenderer
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

data class RestorationCandidate(
    val draft: EditDraftRow,
    val inputRevisionId: String,
    val row: RestorationRow,
    val before: Bitmap,
    val after: Bitmap,
    val retained: RetainedQualitySession? = null,
    val beforeLease: ComparisonBitmapLease? = null,
    val afterLease: ComparisonBitmapLease? = null
) {
    internal fun withAfter(bitmap: Bitmap, row: RestorationRow = this.row): RestorationCandidate =
        copy(row = row, after = bitmap, afterLease = retained?.let { ComparisonBitmapLease(bitmap) })

    internal fun retireBitmaps() {
        beforeLease?.retire()
        afterLease?.retire()
    }
}

/** Serializes engine collection; candidate confirmation is separate from processing. */
class RestorationCoordinator internal constructor(
    private val repository: DocumentRepository,
    private val renderer: PageRenderer
) {
    private val gate = Mutex()

    suspend fun process(
        draft: EditDraftRow,
        snapshot: RenderSnapshot,
        model: ModelReference,
        config: RestorationConfig,
        engine: RestorationEngine,
        retainForEditor: Boolean = false,
        onEvent: (RestorationEvent) -> Unit
    ): RestorationCandidate = gate.withLock {
        require(snapshot.page.id == draft.pageId && snapshot.revision.id == draft.workingRevisionId)
        val request = RestorationRequest(UUID.randomUUID().toString(), draft.pageId,
            snapshot.geometry.id, snapshot.page.sourceAssetId, model, config, UUID.randomUUID().toString())
        var result: RestorationResult? = null
        var terminal = false
        val retained = AtomicReference<RetainedQualitySession?>(null)
        var transferred = false
        try {
        try {
            val events = if (retainForEditor && engine is LocalRestorationAdapter)
                engine.processRetained(request) { session -> check(retained.compareAndSet(null, session)) }
            else engine.process(request)
            events.collect { event ->
                check(!terminal) { "Engine emitted after terminal event" }
                when (event) {
                    is RestorationEvent.Completed -> {
                        result = event.result
                        terminal = true
                    }
                    is RestorationEvent.Failed -> error(event.reason)
                    else -> onEvent(event)
                }
            }
        } finally {
            if (!engine.managesSessionLifecycle) {
                withContext(NonCancellable) { engine.release() }
            }
        }
        currentCoroutineContext().ensureActive()
        val output = checkNotNull(result) { "Engine did not complete" }
        require(output.jobId == request.jobId && output.geometryRevisionId == request.geometryRevisionId &&
            output.outputTargetId == request.outputTargetId && output.aligned)
        val actualBackend = output.execution?.actualBackend ?: config.backend
        val persistedConfigJson = output.execution?.configJson ?: config.serializedParameters
        val row = RestorationRow(UUID.randomUUID().toString(), snapshot.geometry.id, request.inputAssetId,
            checkNotNull(output.outputAssetId), model.id, model.version, model.sha256,
            persistedConfigJson, actualBackend, snapshot.geometry.width, snapshot.geometry.height, true,
            binaryReferenceAssetId = output.binaryReferenceAssetId, whiteBackground = output.whiteBackground)
        // Compare the unadjusted L1 against the edited result.
        val baseline = snapshot.copy(restoration = null, mask = null)
        val before = withContext(NonCancellable) {
            renderer.render(baseline.copy(adjustment = null), RenderSpec(maxEdge = 1024))
        }
        var after: Bitmap? = null
        try {
            currentCoroutineContext().ensureActive()
            val rendered = withContext(NonCancellable) {
                renderer.render(baseline.copy(restoration = row), RenderSpec(maxEdge = 1024))
            }
            after = rendered
            currentCoroutineContext().ensureActive()
            val session = retained.get()
            RestorationCandidate(draft, snapshot.revision.id, row, before, rendered, session,
                session?.let { ComparisonBitmapLease(before) }, session?.let { ComparisonBitmapLease(rendered) }).also { transferred = true }
        } catch (e: Throwable) {
            before.recycle()
            after?.recycle()
            throw e
        }
        } finally {
            if (!transferred) {
                retained.getAndSet(null)?.close()
                if (retainForEditor && engine is LocalRestorationAdapter) {
                    result?.let { output ->
                        withContext(NonCancellable) {
                            engine.discardCandidateAssets(output.outputAssetId, output.binaryReferenceAssetId)
                        }
                    }
                }
            }
        }
    }

    suspend fun apply(candidate: RestorationCandidate, mask: MaskRow? = null): EditDraftRow =
        repository.applyRestorationCandidate(candidate.draft, candidate.inputRevisionId, candidate.row, mask)
}
