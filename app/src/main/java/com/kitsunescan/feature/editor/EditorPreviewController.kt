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

internal class EditorPreviewController(private val editor: EditorSession) {
    private val editorPreviews = PreviewRequests()
    private var previewJob: Job? = null
    var stableBitmap: Bitmap? = null
        private set

    fun clear() {
        cancelPreview()
        stableBitmap = null
    }

    fun cancelPreview() {
        editorPreviews.invalidate()
        previewJob?.cancel()
        previewJob = null
    }

    suspend fun refresh() {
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
            val snapshot = source.documents.renderSnapshot(active.pageId, active.workingRevisionId)
            currentCoroutineContext().ensureActive()
            if (session != editor.id || active != editor.draft) return
            val previous = stableBitmap.takeIf {
                editor.current.snapshot?.geometry?.hasEquivalentCropGeometry(snapshot.geometry) == true
            }
            editor.current = editor.current.copy(snapshot = snapshot, bitmap = previous, transientPreview = false)

            editor.beforePreview(EditorPreviewStage.BITMAP)
            val rendered = try {
                source.renderer.render(snapshot, RenderSpec(maxEdge = 1440))
            } catch (failure: OutOfMemoryError) {
                throw IllegalStateException("Unable to allocate editor preview", failure)
            }
            if (session != editor.id || active != editor.draft || !currentCoroutineContext().isActive) {
                rendered.recycle()
                currentCoroutineContext().ensureActive()
                return
            }
            stableBitmap = rendered
            // Initial load and retry share this publication point. A failed preview
            // must leave the automatic sheet request (including false) pending.
            val ready = editor.current.copy(bitmap = rendered, previewFailed = false, error = false)
            val choice = ready.pendingAutoBinarization
            editor.current = if (choice == null) ready else ready.copy(
                workspace = ready.workspace.openPanel(EditorPanel.AI),
                pendingAutoBinarization = null,
                initialHandwritingHandledSession = session,
                autoBinarizationChoice = choice
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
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
        val session = editor.id
        editor.current = current.copy(busy = true)
        editor.scope.launch {
            try {
                refresh()
                if (editor.id == session && current.transactionResult == EditorTransactionResult.COMMITTED_PREVIEW_FAILED) {
                    editor.current = editor.current.copy(transactionResult = EditorTransactionResult.COMMITTED)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (editor.id == session) {
                    val latest = editor.current
                    editor.current = latest.copy(error = true, errorMessage = null, errorNonce = latest.errorNonce + 1)
                }
            } finally {
                if (editor.id == session) editor.current = editor.current.copy(busy = false)
            }
        }
    }

    /** Latest-only transient preview, never writes Room revisions. */
    fun previewAdjustment(value: Adjustment) {
        val source = editor.data ?: return
        val snapshot = editor.current.snapshot ?: return
        val identity = editor.previewIdentity() ?: return
        if (editor.current.busy || editor.current.closed || editor.current.candidate != null) return
        cancelPreview()
        if (Adjustment.parse(snapshot.adjustment?.parametersJson) == value) {
            editor.current = editor.current.copy(bitmap = stableBitmap, transientPreview = false)
            return
        }
        val request = editorPreviews.begin(identity)
        previewJob = editor.scope.launch {
            try {
                delay(80)
                val transient = snapshot.copy(adjustment = AdjustmentRow("preview", snapshot.page.id, value.json()))
                val bitmap = source.renderer.render(transient, RenderSpec(maxEdge = 720))
                if (editorPreviews.accepts(request, editor.previewIdentity()) && !editor.current.busy &&
                    currentCoroutineContext().isActive) {
                    editor.current = editor.current.copy(bitmap = bitmap, transientPreview = true)
                } else {
                    bitmap.recycle()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (editorPreviews.accepts(request, editor.previewIdentity())) {
                    editor.current = editor.current.copy(bitmap = stableBitmap, transientPreview = false)
                }
            }
        }
    }

}
