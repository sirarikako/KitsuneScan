package com.kitsunescan.feature.editor

import com.kitsunescan.R
import com.kitsunescan.core.data.*
import com.kitsunescan.engine.ai.*
import com.kitsunescan.engine.output.MmSize
import com.kitsunescan.engine.renderer.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.UUID

internal class EditorTransactionController(
    private val editor: EditorSession,
    private val previews: EditorPreviewController
) {
    private val undo = ArrayDeque<String>()
    private val redo = ArrayDeque<String>()
    @Volatile var beforeWrite: suspend () -> Unit = {}

    @Volatile var afterHistoryDelete: suspend () -> Unit = {}

    fun clear() {
        undo.clear()
        redo.clear()
    }

    fun restore(active: EditDraftRow) {
        clear()
        if (active.workingRevisionId != active.baseRevisionId) undo.addLast(active.baseRevisionId)
        editor.current = editor.current.copy(draft = active, canUndo = undo.isNotEmpty(),
            message = if (undo.isNotEmpty()) EditorMessage(R.string.editor_recovered) else null)
    }

    private fun operation(
        candidateId: String? = null,
        @androidx.annotation.StringRes failureText: Int = R.string.editor_error,
        interruptedPreview: Boolean = false,
        finishingDraft: Boolean = false,
        action: suspend (ScanData, EditDraftRow) -> Unit
    ) {
        val source = editor.data ?: return
        val active = editor.draft ?: return
        val scope = editor.scope
        if (editor.current.busy || editor.current.closed || editor.current.geometryPreparing || editor.current.candidate?.row?.id != candidateId) return
        previews.cancelPreview()
        editor.current = editor.current.copy(
            busy = true, finishingDraft = finishingDraft, error = false, message = null, exitFailed = false, brushExitPending = false,
            transientPreview = false, parameterPreviewFailed = false, transactionResult = null
        )
        scope.launch {
            try {
                beforeWrite()
                currentCoroutineContext().ensureActive()
                if (editor.draft != active) throw EditConflictException()
                action(source, active)
                if (scope === editor.scope) editor.current = editor.current.copy(
                    transactionResult = editor.current.transactionResult
                        ?: EditorTransactionResult.afterOperation(editor.draft != active, failed = false)
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (scope === editor.scope) {
                    val latest = editor.current
                    // Adopting a concurrent draft after a conflict is not a successful local write.
                    val committed = latest.transactionResult == EditorTransactionResult.COMMITTED
                    editor.current = latest.copy(
                        error = true,
                        previewFailed = latest.previewFailed || interruptedPreview,
                        exitFailed = !committed && latest.tool != null,
                        message = if (latest.tool == null) EditorMessage(failureText) else null,
                        errorNonce = latest.errorNonce + 1,
                        transactionResult = EditorTransactionResult.afterOperation(committed, failed = true)
                    )
                }
            } finally {
                if (scope === editor.scope) editor.current = editor.current.copy(busy = false, finishingDraft = false)
            }
        }
    }

    /** Room has accepted this write. History and tool completion precede any fallible preview work. */
    private suspend fun publish(
        active: EditDraftRow,
        next: EditDraftRow,
        history: () -> Unit = { undo.addLast(active.workingRevisionId); redo.clear() },
        complete: () -> Unit = {}
    ) {
        currentCoroutineContext().ensureActive()
        if (editor.draft != active) throw EditConflictException()
        if (active == next) return
        history()
        complete()
        editor.current = editor.current.copy(draft = next, canUndo = undo.isNotEmpty(), canRedo = redo.isNotEmpty(),
            transactionResult = EditorTransactionResult.COMMITTED)
        previews.refresh()
    }

    fun geometry(transform: (GeometryRow) -> GeometryRow) = operation { source, active ->
        val original = checkNotNull(editor.current.snapshot).geometry
        val changed = transform(original)
        if (!changed.hasEquivalentCropGeometry(original)) {
            publish(active, source.documents.saveEditorChange(active, changed, null))
        }
    }

    fun applyGeometry(edit: GeometryEdit, changed: GeometryRow) = operation { source, active ->
        val next = source.documents.saveEditorChange(active, changed, null)
        try {
            publish(active, next)
        } finally {
            currentCoroutineContext().ensureActive()
            val cropReturn = next.takeIf {
                editor.current.bitmap != null && editor.current.snapshot?.revision?.id == it.workingRevisionId
            }?.let {
                CropReturn(edit.snapshot.revision.id, it.workingRevisionId,
                    cropReturnAnchor(edit.snapshot.geometry, changed, edit.entryAnchor), CropReturnKind.APPLY)
            }
            editor.current = editor.current.copy(workspace = EditorWorkspace.main, tool = null, cropReturn = cropReturn)
        }
    }

    fun applyBrush(session: BrushSession, strokes: List<BrushStroke>, close: () -> Unit) = operation { source, active ->
        if (active != session.draft) throw EditConflictException()
        val row = checkNotNull(session.snapshot.restoration)
        // Preserve legacy coordinates verbatim, including their original precision.
        val mask = BrushStrokes.mask(row.geometryId, strokes, legacyRegionsJson = session.snapshot.mask?.regionsJson)
        publish(active, source.documents.saveMaskChange(active, mask, expectedRestorationId = row.id), complete = close)
    }

    fun adjustment(value: Adjustment, tool: ParameterEditSession? = null) = operation { source, active ->
        if (tool != null && (tool.draft != active || editor.current.tool !== tool)) throw EditConflictException()
        if (Adjustment.parse(checkNotNull(editor.current.snapshot).adjustment?.parametersJson) != value) {
            val next = source.documents.saveEditorChange(
                active,
                null,
                AdjustmentRow(UUID.randomUUID().toString(), active.pageId, value.json())
            )
            publish(active, next, complete = {
                editor.current = editor.current.copy(workspace = EditorWorkspace.main, tool = null, snapshot = editor.current.renderInput)
            })
        }
    }

    fun applyCandidate(candidate: RestorationCandidate, mask: MaskRow?, stopObservers: () -> Unit, clearCandidate: () -> Unit) {
        operation(candidate.row.id) { source, active ->
            try {
                if (active != candidate.draft) throw EditConflictException()
                source.documents.commitRestoration(active, candidate.inputRevisionId, candidate.row, mask)
            } catch (e: EditConflictException) {
                // The candidate is tied to a draft that can no longer accept this result.
                currentCoroutineContext().ensureActive()
                clearCandidate()
                try {
                    val persisted = source.documents.beginDraft(active.pageId)
                    currentCoroutineContext().ensureActive()
                    if (persisted != active) {
                        clear()
                        editor.current = editor.current.copy(draft = persisted, canUndo = false, canRedo = false)
                        previews.refresh()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (readFailure: Exception) {
                    e.addSuppressed(readFailure)
                }
                throw e
            }
            currentCoroutineContext().ensureActive()
            clearCandidate()
            closeSession(active, stopObservers, applied = true)
        }
    }

    suspend fun loadRevisionHistory(): List<PageRevisionEntry> {
        val source = editor.data ?: return emptyList()
        val snapshot = editor.current.snapshot ?: return emptyList()
        return source.documents.pageRevisionHistory(
            pageId = snapshot.page.id,
            currentRevisionId = snapshot.revision.id,
            currentGeometryId = snapshot.geometry.id
        )
    }

    fun switchToRevision(revisionId: String) = operation { source, active ->
        if (active.workingRevisionId != revisionId) {
            publish(active, source.documents.selectDraftRevision(active, revisionId))
        }
    }

    fun deleteHistoricalRevision(revisionId: String, generation: Long) {
        val current = editor.current
        if (current.workspace.mode != WorkspaceMode.HISTORY || current.historyGeneration != generation) return
        operation(failureText = R.string.history_delete_failed) { source, active ->
            source.documents.deleteHistoricalRevision(active.pageId, revisionId, expectedDraft = active)
            afterHistoryDelete()
            currentCoroutineContext().ensureActive()
            // Leaving S14 does not end this session. Publish both stacks before unlocking writes.
            undo.removeAll { it == revisionId }
            redo.removeAll { it == revisionId }
            editor.current = editor.current.copy(
                canUndo = undo.isNotEmpty(),
                canRedo = redo.isNotEmpty(),
                historyGeneration = generation + 1,
                transactionResult = EditorTransactionResult.COMMITTED
            )
        }
    }

    fun restoreOriginal() {
        val state = editor.current
        if (!state.canRestoreOriginal) return
        val original = checkNotNull(state.snapshot?.sourceGeometry)
        operation { source, active ->
            // Same optimistic draft write and preview/undo publication as the other S05 edits;
            // omitting L2–L4 references clears them only in the newly created revision.
            publish(active, source.documents.saveDraft(active.pageId, active.token, active.generation, original.id))
        }
    }

    fun physicalSize(size: MmSize?) = operation { source, active ->
        publish(active, source.documents.savePhysicalSize(active, size))
    }

    fun undo() = move(undo, redo)
    fun redo() = move(redo, undo)

    private fun move(from: ArrayDeque<String>, to: ArrayDeque<String>) = operation { source, active ->
        val revision = from.lastOrNull() ?: return@operation
        publish(active, source.documents.selectDraftRevision(active, revision), history = {
            from.removeLast()
            to.addLast(active.workingRevisionId)
        })
    }

    fun finish(save: Boolean, stopObservers: () -> Unit, interruptedPreview: Boolean = false) =
        operation(interruptedPreview = interruptedPreview, finishingDraft = true) { source, active ->
            if (save && active.workingRevisionId != active.baseRevisionId) source.documents.commitDraft(active.pageId, active.token, active.generation)
            else source.documents.discardDraft(active.pageId, active.token, active.generation)
            currentCoroutineContext().ensureActive()
            closeSession(active, stopObservers, interruptedPreview)
        }

    private fun closeSession(
        active: EditDraftRow,
        stopObservers: () -> Unit,
        interruptedPreview: Boolean = false,
        applied: Boolean = false
    ) {
        stopObservers()
        previews.clear()
        clear()
        editor.saveAutoChoice(editor.id, null)
        val latest = editor.current
        editor.current = EditorState(
            sessionId = editor.id,
            pageId = active.pageId,
            busy = false,
            snapshot = latest.snapshot.takeUnless { applied },
            bitmap = latest.bitmap.takeUnless { applied },
            previewFailed = latest.previewFailed,
            closed = true,
            closedEntryRevisionId = active.workingRevisionId.takeIf { interruptedPreview },
            pageIds = latest.pageIds
        )
    }
}
