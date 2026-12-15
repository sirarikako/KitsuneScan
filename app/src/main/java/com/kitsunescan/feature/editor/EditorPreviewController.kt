package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import com.kitsunescan.core.data.*
import com.kitsunescan.engine.ai.*
import com.kitsunescan.engine.renderer.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal class EditorPreviewController(private val editor: EditorSession) {
    val cache = WorkspacePreviewCache()
    private val renderer get() = checkNotNull(editor.data).renderer
    private val editorPreviews = PreviewRequests()
    private var previewJob: Job? = null
    var stableBitmap: Bitmap? = null
        private set

    fun clear() {
        cache.clear()
        cancelPreview()
        stableBitmap = null
    }

    fun cancelPreview() {
        editorPreviews.invalidate()
        previewJob?.cancel()
        previewJob = null
    }

    /** Validate the exact revision for publication, even when two revisions share pixel inputs. */
    private suspend fun pixels(
        input: RenderSnapshot,
        spec: RenderSpec,
        candidate: CandidateSession? = null,
        sourceOnly: Boolean = false,
        render: suspend () -> Bitmap = { renderer.render(input, spec) }
    ): Bitmap {
        val session = checkNotNull(editor.id)
        val key = PreviewPixels.of(session, input, spec, sourceOnly, candidate)
        return cache.borrow(key, valid = {
            val state = editor.current
            state.sessionId == session && state.pageId == input.page.id &&
                state.draft?.workingRevisionId == input.revision.id && !state.closed &&
                (candidate == null || candidate === state.candidateSession)
        }, render = render)
    }

    suspend fun native(snapshot: RenderSnapshot): Bitmap {
        editor.beforePreview(EditorPreviewStage.NATIVE)
        return pixels(snapshot, RenderSpec())
    }

    suspend fun source(snapshot: RenderSnapshot, maxEdge: Int): Bitmap {
        editor.beforePreview(EditorPreviewStage.GEOMETRY)
        return pixels(snapshot, RenderSpec(maxEdge), sourceOnly = true) {
            renderer.renderSourcePreview(snapshot, maxEdge)
        }
    }

    @Volatile var beforeFilterRender: suspend (PageFilter) -> Unit = {}

    suspend fun filter(snapshot: RenderSnapshot, filter: PageFilter): Bitmap {
        val adjustment = Adjustment.parse(snapshot.adjustment?.parametersJson).copy(filter = filter)
        val input = snapshot.copy(adjustment = AdjustmentRow("filter-preview", snapshot.page.id, adjustment.json()))
        val spec = RenderSpec(160)
        return pixels(input, spec) {
            beforeFilterRender(filter)
            currentCoroutineContext().ensureActive()
            renderer.render(input, spec)
        }
    }

    private fun RenderSnapshot.original() = copy(restoration = null, mask = null, adjustment = null)

    suspend fun comparison(snapshot: RenderSnapshot, candidate: RestorationCandidate): Pair<Bitmap, Bitmap> {
        val session = checkNotNull(editor.current.candidateSession)
        check(session.result === candidate)
        val original = native(snapshot.original())
        return original to pixels(session.snapshot(snapshot), RenderSpec(), session)
    }

    suspend fun brushImages(brush: BrushSession, maxEdge: Int?): BrushImages {
        editor.beforePreview(if (maxEdge == null) EditorPreviewStage.BRUSH_HIGH else EditorPreviewStage.BRUSH_LOW)
        if (editor.current.brushSession?.key !== brush.key) throw CancellationException("Brush closed")
        val snapshot = brush.snapshot
        val candidate = editor.current.candidateSession
        val spec = RenderSpec(maxEdge)
        // L3 is the computation base. Only an unadjusted L4 can stand in for that base.
        val base = pixels(snapshot.copy(adjustment = null), spec, candidate)
        val original = pixels(snapshot.original(), spec)
        val preview = renderer.brushInputs(snapshot, base, original)
        val result = if (preview.adjustment == Adjustment()) base else pixels(snapshot, spec, candidate) {
            renderer.brushPreviewPatch(preview, emptyList(), android.graphics.Rect(0, 0, base.width, base.height))
        }
        currentCoroutineContext().ensureActive()
        if (editor.current.brushSession?.key !== brush.key || editor.current.candidateSession !== candidate) {
            throw CancellationException("Brush changed")
        }
        // Only a reduced overview uses the ink-preserving thumbnail. A native input stays packed
        // until the lens requests its visible pixels, even on a small page that already fits.
        val reference = preview.reference
        val input = if (reference is BrushReference.Packed && maxEdge != null &&
            (base.width != reference.data.width || base.height != reference.data.height)) {
            BrushReference.Raster(renderer.renderBinaryPreview(reference.data, maxEdge))
        } else reference
        return BrushImages(preview, original, result, input)
    }

    @Volatile var renderOverview: suspend (suspend () -> Bitmap) -> Bitmap = { render -> render() }

    suspend fun refresh(entryPreview: EditorEntryPreview? = null) {
        val source = checkNotNull(editor.data)
        val active = checkNotNull(editor.draft)
        val session = editor.id
        try {
            val documentId = editor.current.snapshot?.page?.documentId ?: source.documents.pageDocumentId(active.pageId)
            val pages = source.documents.observePages(documentId).first().map { it.id }
            currentCoroutineContext().ensureActive()
            if (session != editor.id || active != editor.draft) return
            editor.current = editor.current.copy(pageIds = pages)

            editor.beforePreview(EditorPreviewStage.SNAPSHOT)
            currentCoroutineContext().ensureActive()
            val snapshot = source.documents.renderSnapshot(active.pageId, active.workingRevisionId)
            currentCoroutineContext().ensureActive()
            if (session != editor.id || active != editor.draft) return
            if (entryPreview?.visible?.matches(snapshot) == false) entryPreview.clear()
            val previous = editor.current.bitmap.takeIf {
                editor.current.snapshot?.geometry?.hasEquivalentCropGeometry(snapshot.geometry) == true
            }
            editor.current = editor.current.copy(snapshot = snapshot, bitmap = previous, transientPreview = false)

            editor.beforePreview(EditorPreviewStage.BITMAP)
            currentCoroutineContext().ensureActive()
            val rendered = try {
                val spec = RenderSpec(maxEdge = 1440)
                pixels(snapshot, spec) { renderOverview { renderer.render(snapshot, spec) } }
            } catch (failure: OutOfMemoryError) {
                throw IllegalStateException("Unable to allocate editor preview", failure)
            }
            // An automatic sheet may follow the initial preview. Let the exit
            // decision finish before publishing either the image or the sheet.
            if (editor.current.openingBackRequested) editor.state.first { !it.openingBackRequested }
            if (session != editor.id || active != editor.draft || !currentCoroutineContext().isActive) {
                currentCoroutineContext().ensureActive()
                return
            }
            stableBitmap = rendered
            // Initial load and retry share this publication point. A failed preview
            // must leave the automatic sheet request (including NONE) pending.
            val ready = editor.current.copy(bitmap = rendered, previewFailed = false, error = false)
            val choice = ready.pendingImportChoice
            editor.current = if (choice == null) ready else ready.copy(
                workspace = ready.workspace.openPanel(EditorPanel.AI),
                pendingImportChoice = null,
                initialHandwritingHandledSession = session,
                importChoice = choice
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (session == editor.id && active == editor.draft) {
                stableBitmap = null
                val current = editor.current
                editor.current = current.copy(
                    snapshot = current.snapshot?.takeIf { it.revision.id == active.workingRevisionId },
                    bitmap = null,
                    transientPreview = false,
                    previewFailed = true
                )
            }
            throw e
        }
    }

    internal fun retryWorkspacePreview() {
        val current = editor.current
        if (current.busy || current.closed || !current.previewFailed || current.draft == null) return
        val scope = editor.scope
        editor.current = current.copy(busy = true)
        scope.launch {
            try {
                refresh()
                if (editor.scope === scope && current.transactionResult == EditorTransactionResult.COMMITTED_PREVIEW_FAILED) {
                    editor.current = editor.current.copy(transactionResult = EditorTransactionResult.COMMITTED)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (editor.scope === scope) {
                    val latest = editor.current
                    editor.current = latest.copy(error = true, message = EditorMessage(), errorNonce = latest.errorNonce + 1)
                }
            } finally {
                if (editor.scope === scope) editor.current = editor.current.copy(busy = false)
            }
        }
    }

    fun previewAdjustment(tool: ParameterEditSession, onReady: (() -> Unit)? = null) {
        val identity = editor.current.previewIdentity ?: return
        cancelPreview()
        if (tool.value == tool.initial) {
            editor.current = editor.current.copy(bitmap = stableBitmap, transientPreview = false,
                tool = tool.copy(displayed = ParameterFrame(tool.initial, fast = false)), parameterPreviewFailed = false)
            return
        }
        val input = checkNotNull(editor.current.renderInput)
        val fast = tool.change != null
        val request = editorPreviews.begin(identity)
        editor.current = editor.current.copy(transientPreview = fast, parameterPreviewFailed = false)
        previewJob = editor.scope.launch {
            suspend fun render(): Bitmap {
                if (fast) delay(8)
                editor.beforePreview(EditorPreviewStage.PARAMETERS)
                return pixels(input, RenderSpec(maxEdge = if (fast) 720 else 1440))
            }

            val bitmap = try {
                // Only an explicit retry from the exit dialog waits for an overview.
                if (onReady == null) render() else withTimeoutOrNull(15_000) { render() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: Exception) {
                null
            }
            currentCoroutineContext().ensureActive()
            val latest = editor.current
            if (!editorPreviews.accepts(request, latest.previewIdentity)) return@launch
            if (bitmap == null) {
                if (!fast) editor.current = latest.copy(parameterPreviewFailed = true,
                    exitFailed = latest.parameterExitPending, parameterExitPending = false)
                return@launch
            }
            // Publish the raster and its actual quality/content together. A cancelled
            // request must never label the retained frame as the new target.
            editor.current = latest.copy(bitmap = bitmap,
                tool = tool.copy(displayed = ParameterFrame(tool.value, fast)))
            onReady?.invoke()
        }
    }
}
