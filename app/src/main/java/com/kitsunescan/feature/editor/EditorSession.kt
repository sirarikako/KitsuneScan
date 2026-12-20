package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import androidx.annotation.StringRes
import com.kitsunescan.R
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

internal enum class EditorOpening { DRAFT, PREVIEW }

/** Each occurrence has its own identity, including two consecutive identical failures. */
internal class EditorMessage(
    @StringRes val text: Int = R.string.editor_error,
    val reason: String? = null,
    val inSheet: Boolean = false
)

internal sealed interface EditorTool

internal data class ToolHistory<T>(
    val value: T,
    val past: List<T> = emptyList(),
    val future: List<T> = emptyList()
) {
    fun change(next: T) = if (next == value) this else ToolHistory(next, past + listOf(value))
    fun undo() = if (past.isEmpty()) this else ToolHistory(past.last(), past.dropLast(1), future + listOf(value))
    fun redo() = if (future.isEmpty()) this else ToolHistory(future.last(), past + listOf(value), future.dropLast(1))
}

internal enum class AdjustmentField { BRIGHTNESS, CONTRAST, SHARPEN }

// Reference identity distinguishes successive drags, including on the same field.
internal class SliderGesture(val field: AdjustmentField)
internal data class SliderChange(val gesture: SliderGesture, val value: Adjustment)
internal data class ParameterFrame(val value: Adjustment, val fast: Boolean)

internal data class ParameterEditSession(
    val draft: EditDraftRow,
    val initial: Adjustment,
    val history: ToolHistory<Adjustment> = ToolHistory(initial),
    val change: SliderChange? = null,
    val displayed: ParameterFrame = ParameterFrame(initial, fast = false)
) : EditorTool {
    val value get() = change?.value ?: history.value

    // Starting another drag seals the last effective value of its predecessor.
    fun begin(gesture: SliderGesture, amount: Int) = finish()
        .copy(change = SliderChange(gesture, value)).update(gesture, amount)

    fun update(gesture: SliderGesture, amount: Int): ParameterEditSession {
        if (change?.gesture !== gesture) return this
        val next = when (gesture.field) {
            AdjustmentField.BRIGHTNESS -> value.copy(brightness = amount)
            AdjustmentField.CONTRAST -> value.copy(contrast = amount)
            AdjustmentField.SHARPEN -> value.copy(sharpen = amount)
        }
        return copy(change = SliderChange(gesture, next))
    }

    fun end(gesture: SliderGesture) = if (change?.gesture === gesture) finish() else this
    fun finish(next: Adjustment = value) = copy(history = history.change(next), change = null)
    fun undo() = finish().let { it.copy(history = it.history.undo()) }
    fun redo() = finish().let { it.copy(history = it.history.redo()) }

    fun snapshot(base: RenderSnapshot) = if (value == initial) base else
        base.copy(adjustment = AdjustmentRow("preview", draft.pageId, value.json()))
}

internal data class BrushSession(
    val snapshot: RenderSnapshot,
    val draft: EditDraftRow,
    val candidateId: String?,
    val initialSliding: Boolean,
    val added: List<BrushStroke> = emptyList(),
    val undone: List<BrushStroke> = emptyList(),
    val key: Any = Any()
) : EditorTool

internal enum class EditorPreviewStage { SCREEN_OPEN, DRAFT_LOOKUP, DRAFT, SNAPSHOT, BITMAP, PARAMETERS, NATIVE, GEOMETRY, BRUSH_CHECK, BRUSH_LOW, BRUSH_HIGH, BRUSH_PATCH, CANDIDATE }

internal data class EditorState(
    val sessionId: String? = null,
    val pageId: String? = null,
    val busy: Boolean = true,
    val opening: EditorOpening? = null,
    val openingBackRequested: Boolean = false,
    val snapshot: RenderSnapshot? = null,
    val bitmap: Bitmap? = null,
    val transientPreview: Boolean = false,
    val parameterPreviewFailed: Boolean = false,
    val parameterExitPending: Boolean = false,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val historyGeneration: Long = 0L,
    val draft: EditDraftRow? = null,
    val previewFailed: Boolean = false,
    val error: Boolean = false,
    val message: EditorMessage? = null,
    val errorNonce: Long = 0L,
    val closed: Boolean = false,
    val closedEntryRevisionId: String? = null,
    val pageIds: List<String> = emptyList(),
    val workspace: EditorWorkspace = EditorWorkspace.main,
    val tool: EditorTool? = null,
    val exitFailed: Boolean = false,
    val brushExitPending: Boolean = false,
    val geometryPreparing: Boolean = false,
    val cropReturn: CropReturn? = null,
    val transactionResult: EditorTransactionResult? = null,
    val defaultModel: ModelPackageRow? = null,
    val installedModelCount: Int = 0,
    val aiParams: LocalRestorationParameters = LocalRestorationParameters(),
    val run: RestorationRun? = null,
    val candidateSession: CandidateSession? = null,
    val pendingImportChoice: ProcessingChoice? = null,
    val initialHandwritingHandledSession: String? = null,
    val importChoice: ProcessingChoice? = null,
    val finishingDraft: Boolean = false
) {
    val parameters get() = tool as? ParameterEditSession
    val renderInput get() = snapshot?.let { parameters?.snapshot(it) ?: it }
    val previewIdentity get() = snapshot?.let {
        PreviewIdentity(sessionId, it.page.id, it.geometry.id, it.revision.id, candidate?.row?.id, parameters?.value, candidateSession?.revision)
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
    val canNavigateDraft get() = !busy && !openingBackRequested && !geometryPreparing && !closed && workspace.target == WorkspaceObject.Draft && draft != null
    val handlesDraftBack get() = when (workspace.mode) {
        WorkspaceMode.EDIT, WorkspaceMode.ADJUST, WorkspaceMode.FILTER -> true
        else -> false
    }
    val toolsEnabled get() = canNavigateDraft && snapshot != null && !previewFailed

    // Room keeps the imported geometry even when the original version is pruned. Identity
    // pixels alone are not sufficient: later physical calibration must be reversible too.
    val canRestoreOriginal: Boolean get() {
        if (workspace != EditorWorkspace.main || !toolsEnabled || bitmap == null) return false
        val s = snapshot ?: return false
        val original = s.sourceGeometry ?: return false
        if (s.revision.id != draft?.workingRevisionId) return false
        val g = s.geometry
        return s.restoration != null || s.mask != null ||
            Adjustment.parse(s.adjustment?.parametersJson) != Adjustment() ||
            !g.hasEquivalentCropGeometry(original) || g.physicalWidthMm != original.physicalWidthMm ||
            g.physicalHeightMm != original.physicalHeightMm || g.physicalSource != original.physicalSource ||
            g.physicalMappingJson != original.physicalMappingJson
    }

    init {
        require((workspace.mode == WorkspaceMode.GEOMETRY) == (tool is GeometryEdit))
        require((workspace.mode == WorkspaceMode.ADJUST || workspace.mode == WorkspaceMode.FILTER) == (tool is ParameterEditSession))
        if (tool is ParameterEditSession) {
            require(tool.draft == draft && snapshot?.revision?.id == tool.draft.workingRevisionId)
        }
        require((workspace.mode == WorkspaceMode.BRUSH) == (tool is BrushSession))
        require((workspace.target as? WorkspaceObject.Candidate)?.id == candidate?.row?.id)
        if (tool is BrushSession) {
            require(tool.candidateId == candidate?.row?.id && tool.draft == draft)
            require(tool.snapshot.revision.id == draft.workingRevisionId)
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

    // Looking up a pending notice does not consume it. Only its actual host acknowledges it.
    private var displayed: EditorMessage? = null

    fun pendingMessage(state: EditorState): EditorMessage? = state.message?.takeIf {
        state.sessionId == id && state.workspace == current.workspace && !current.closed &&
            it === current.message && it !== displayed
    }

    fun messageShown(message: EditorMessage) {
        if (current.message === message) displayed = message
    }

    private fun childScope() = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))

    fun reset(next: EditorState) {
        scope.coroutineContext[Job]?.cancel()
        displayed = null
        current = next
        scope = childScope()
        brushPresentation = null
    }

    fun saveAutoChoice(session: String?, choice: ProcessingChoice?) {
        savedState["autoAiSession"] = session.takeIf { choice != null }
        savedState["importChoice"] = choice
    }
}
