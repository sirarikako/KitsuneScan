package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import androidx.lifecycle.SavedStateHandle
import com.kitsunescan.core.data.*
import com.kitsunescan.engine.ai.*
import com.kitsunescan.engine.renderer.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class DraftExit { BLOCKED, CLOSE, CONFIRM, DISCARD }

internal enum class EditorMessage { ERROR, RECOVERED, CANCELLED }

internal sealed interface EditorTool

internal data class AdjustmentSession(val revision: String, val undo: List<String>, val redo: List<String>) : EditorTool

internal data class BrushSession(
    val snapshot: RenderSnapshot,
    val draft: EditDraftRow,
    val candidateId: String?,
    val initialSliding: Boolean,
    val added: List<BrushStroke> = emptyList(),
    val undone: List<BrushStroke> = emptyList(),
    val key: Any = Any()
) : EditorTool

internal enum class EditorPreviewStage { SNAPSHOT, BITMAP, GEOMETRY, BRUSH_LOW, BRUSH_HIGH, BRUSH_PATCH, CANDIDATE }

internal data class EditorState(
    val sessionId: String? = null,
    val pageId: String? = null,
    val busy: Boolean = true,
    val snapshot: RenderSnapshot? = null,
    val bitmap: Bitmap? = null,
    val transientPreview: Boolean = false,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val draft: EditDraftRow? = null,
    val previewFailed: Boolean = false,
    val recovered: Boolean = false,
    val error: Boolean = false,
    val errorMessage: String? = null,
    val errorNonce: Long = 0L,
    val closed: Boolean = false,
    val pageIds: List<String> = emptyList(),
    val workspace: EditorWorkspace = EditorWorkspace.main,
    val tool: EditorTool? = null,
    val geometryPreparing: Boolean = false,
    val cropReturn: CropReturn? = null,
    val transactionResult: EditorTransactionResult? = null,
    val defaultModel: ModelPackageRow? = null,
    val installedModelCount: Int = 0,
    val aiParams: LocalRestorationParameters = LocalRestorationParameters(),
    val run: RestorationRun? = null,
    val cancelledNonce: Long = 0L,
    val cancelledIsMock: Boolean = false,
    val candidateSession: CandidateSession? = null,
    val pendingAutoBinarization: Boolean? = null,
    val initialHandwritingHandledSession: String? = null,
    val autoBinarizationChoice: Boolean? = null
) {
    val previewIdentity get() = snapshot?.let {
        PreviewIdentity(sessionId, it.page.id, it.geometry.id, it.revision.id, candidate?.row?.id)
    }
    val draftPanel get() = when {
        previewFailed -> EditorPanel.MAIN
        workspace.mode == WorkspaceMode.ADJUST -> EditorPanel.ADJUST
        workspace.mode == WorkspaceMode.FILTER -> EditorPanel.FILTER
        else -> EditorPanel.MAIN
    }
    val candidate get() = candidateSession?.result
    val candidatePreviewUpdating get() = candidateSession?.preview == CandidatePreview.UPDATING
    val candidatePreviewFailed get() = candidateSession?.preview == CandidatePreview.FAILED
    val geometryEdit get() = tool as? GeometryEdit
    val brushSession get() = tool as? BrushSession
    val restorationRunning get() = workspace.overlay == WorkspaceOverlay.PROCESSING
    val canNavigateDraft get() = !busy && !geometryPreparing && !closed && workspace.target == WorkspaceObject.Draft && draft != null
    val handlesDraftBack get() = when (workspace.mode) {
        WorkspaceMode.EDIT, WorkspaceMode.ADJUST, WorkspaceMode.FILTER -> true
        else -> false
    }
    val toolsEnabled get() = canNavigateDraft && snapshot != null && !previewFailed

    init {
        require((workspace.mode == WorkspaceMode.GEOMETRY) == (tool is GeometryEdit))
        require((workspace.mode == WorkspaceMode.ADJUST) == (tool is AdjustmentSession))
        require((workspace.mode == WorkspaceMode.BRUSH) == (tool is BrushSession))
        require((workspace.target as? WorkspaceObject.Candidate)?.id == candidate?.row?.id)
        if (tool is BrushSession) {
            require(tool.candidateId == candidate?.row?.id && tool.draft == draft)
            require(tool.snapshot.revision.id == draft?.workingRevisionId)
        }
        require(!restorationRunning || busy)
        require(!geometryPreparing || workspace == EditorWorkspace.main)
        require(restorationRunning == (run != null))
        if (candidateSession != null) {
            require(draft == candidateSession.result.draft)
            require(snapshot?.revision?.id == candidateSession.result.inputRevisionId)
            require(snapshot.geometry.id == candidateSession.result.row.geometryId)
        }
    }

    val dirty: Boolean get() = draft?.let { it.baseRevisionId != it.workingRevisionId } == true
}


/** Main-thread owner. A page change cancels all children, including writes waiting for Room. */
internal class EditorSession(private val parent: CoroutineScope, private val savedState: SavedStateHandle) {
    private val store = MutableStateFlow(EditorState())
    val state = store.asStateFlow()
    var current: EditorState
        get() = store.value
        set(value) { store.value = value }
    val draft get() = current.draft
    var data: ScanData? = null
    val id get() = current.sessionId
    var scope = childScope()
        private set
    var brushPresentation: BrushPresentation? = null
    @Volatile var beforePreview: suspend (EditorPreviewStage) -> Unit = {}

    private val delivered = mutableMapOf<EditorMessage, Long>()

    // Event cursors survive recomposition/rotation, but never migrate to a different page.
    fun takeMessages(state: EditorState): List<EditorMessage> {
        if (state.sessionId != id || state.workspace != current.workspace || current.closed) return emptyList()
        return buildList {
            fun consume(type: EditorMessage, nonce: Long) {
                if (nonce > delivered.getOrDefault(type, 0L)) {
                    delivered[type] = nonce
                    add(type)
                }
            }
            consume(EditorMessage.ERROR, state.errorNonce)
            consume(EditorMessage.CANCELLED, state.cancelledNonce)
            if (state.recovered) consume(EditorMessage.RECOVERED, 1L)
        }
    }

    private fun childScope() = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))

    fun reset(next: EditorState) {
        scope.coroutineContext[Job]?.cancel()
        delivered.clear()
        current = next
        scope = childScope()
        brushPresentation = null
    }

    fun saveAutoChoice(session: String?, choice: Boolean?) {
        savedState["autoAiSession"] = session.takeIf { choice != null }
        savedState["autoBinarizationChoice"] = choice
    }
}
