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
        action: suspend (ScanData, EditDraftRow) -> Unit
    ) {
        val source = editor.data ?: return
        val active = editor.draft ?: return
        val scope = editor.scope
        if (editor.current.busy || editor.current.closed || editor.current.geometryPreparing || editor.current.candidate?.row?.id != candidateId) return
        previews.cancelPreview()
        editor.current = editor.current.copy(
            busy = true, error = false, message = null, exitFailed = false, brushExitPending = false,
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
                        exitFailed = !committed && latest.tool != null,
                        message = if (latest.tool == null) EditorMessage(failureText) else null,
                        errorNonce = latest.errorNonce + 1,
                        transactionResult = EditorTransactionResult.afterOperation(committed, failed = true)
                    )
                }
            } finally {
                if (scope === editor.scope) editor.current = editor.current.copy(busy = false)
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

    fun applyCandidate(
        candidate: RestorationCandidate,
        mask: MaskRow?,
        onApplied: (RenderSnapshot) -> Unit,
        clearCandidate: () -> Unit
    ) {
        operation(candidate.row.id) { source, active ->
            val saved = try {
                if (active != candidate.draft) throw EditConflictException()
                source.documents.applyRestorationCandidate(active, candidate.inputRevisionId, candidate.row, mask)
            } catch (e: EditConflictException) {
                // The candidate is tied to a draft that can no longer accept this result.
                // Never promote candidate previews on conflict; only clear candidate state.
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
            // Verify against the actual persisted target draft snapshot after Room accepts the write.
            // A snapshot read or cache promotion failure is visual-only and must never turn a COMMITTED
            // transaction into an uncommitted failure or re-submit the candidate.
            val persistedSnapshot = try {
                source.documents.renderSnapshot(saved.pageId, saved.workingRevisionId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            publish(active, saved, complete = {
                if (persistedSnapshot != null) {
                    runCatching { onApplied(persistedSnapshot) }
                }
                clearCandidate()
            })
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

    fun finish(save: Boolean, stopObservers: () -> Unit) = operation { source, active ->
        val snap = editor.current.snapshot
        val stable = previews.verifiedBitmap(editor.id, active.pageId, active.workingRevisionId)
            ?.takeIf { it === editor.current.bitmap }
        val dirty = active.workingRevisionId != active.baseRevisionId
        val outcome = if (save && dirty) {
            val committed = source.documents.commitDraft(active.pageId, active.token, active.generation)
            check(committed.id == active.workingRevisionId)
            val matchingStable = stable?.takeIf { snap?.revision?.id == active.workingRevisionId }
            EditorExitOutcome(
                pageId = active.pageId,
                saved = true,
                committedRevisionId = committed.id,
                committedGeneration = active.baseGeneration + 1,
                width = snap?.geometry?.width ?: 0,
                height = snap?.geometry?.height ?: 0,
                formalBitmap = matchingStable
            )
        } else {
            source.documents.discardDraft(active.pageId, active.token, active.generation)
            // Never return a discarded draft bitmap as a formal visual source.
            val matchingUnchanged = if (!dirty) stable?.takeIf { snap?.revision?.id == active.baseRevisionId } else null
            EditorExitOutcome(
                pageId = active.pageId,
                saved = false,
                committedRevisionId = active.baseRevisionId,
                committedGeneration = active.baseGeneration,
                width = if (!dirty) snap?.geometry?.width ?: 0 else 0,
                height = if (!dirty) snap?.geometry?.height ?: 0 else 0,
                formalBitmap = matchingUnchanged
            )
        }
        currentCoroutineContext().ensureActive()
        stopObservers()
        previews.clear()
        clear()
        editor.saveAutoChoice(editor.id, null)
        editor.current = EditorState(
            sessionId = editor.id,
            pageId = active.pageId,
            busy = false,
            closed = true,
            exitOutcome = outcome
        )
    }
}
