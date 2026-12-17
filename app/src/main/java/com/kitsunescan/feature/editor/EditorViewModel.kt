package com.kitsunescan.feature.editor

import android.app.Application
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.geometry.Rect
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.kitsunescan.core.data.*
import com.kitsunescan.engine.ai.*
import com.kitsunescan.engine.output.MmSize
import com.kitsunescan.engine.renderer.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class EditorViewModel(app: Application, private val savedState: SavedStateHandle) : AndroidViewModel(app) {
    private val editor = EditorSession(viewModelScope, savedState)
    internal val state = editor.state
    internal val brushPresentation get() = editor.brushPresentation
    internal var beforePreview by editor::beforePreview
    internal var pageTurnClock: EditorPageTurnClock = EditorPageTurnClock
    internal var onPageDraw: ((EditorPageDraw) -> Unit)? = null
    internal var onEntryDraw: ((EditorEntryDraw) -> Unit)? = null
    private val previews = EditorPreviewController(editor)

    init {
        app.registerComponentCallbacks(previews.cache)
        viewModelScope.coroutineContext[Job]?.invokeOnCompletion { app.unregisterComponentCallbacks(previews.cache) }
    }

    internal var renderOverview by previews::renderOverview

    private val transactions = EditorTransactionController(editor, previews)
    private val restoration = EditorRestorationController(app, editor, previews, transactions)
    internal var beforeWrite by transactions::beforeWrite
    internal var afterHistoryDelete by transactions::afterHistoryDelete
    internal var beforeFilterRender by previews::beforeFilterRender
    private var openingJob: Job? = null
    private var deliveredClose: String? = null
    private var geometryJob: Job? = null
    private var brushOpenJob: Job? = null
    private val geometryPreviews = PreviewRequests()

    internal fun pendingMessage(state: EditorState) = editor.pendingMessage(state)
    internal fun messageShown(message: EditorMessage) = editor.messageShown(message)
    internal var beforeRestoration by restoration::beforeRestoration

    fun setPanel(panel: EditorPanel) {
        val current = editor.current
        val leavingHistory = panel == EditorPanel.MAIN && current.workspace.mode == WorkspaceMode.HISTORY
        if (current.closed || (current.busy && !leavingHistory) || current.geometryPreparing || current.tool != null ||
            current.candidate != null || panel == EditorPanel.GEOMETRY) return
        if (panel != EditorPanel.MAIN && (!current.toolsEnabled || current.workspace != EditorWorkspace.main)) return
        brushOpenJob?.cancel()
        val tool = if (panel == EditorPanel.ADJUST || panel == EditorPanel.FILTER) {
            ParameterEditSession(checkNotNull(current.draft), Adjustment.parse(current.snapshot?.adjustment?.parametersJson))
        } else null
        if (panel != EditorPanel.AI) editor.saveAutoChoice(editor.id, null)
        editor.current = current.copy(workspace = current.workspace.openPanel(panel), tool = tool,
            message = current.message?.takeUnless { it.inSheet },
            importChoice = current.importChoice.takeIf { panel == EditorPanel.AI })
    }

    internal fun requestExit(session: String): DraftExit {
        val current = editor.current
        return when {
            session != current.sessionId || current.busy || current.closed || current.openingBackRequested || current.geometryPreparing ||
                (current.workspace != EditorWorkspace.main && !current.previewFailed) -> DraftExit.BLOCKED
            current.draft == null -> DraftExit.CLOSE
            current.dirty -> DraftExit.CONFIRM
            else -> DraftExit.DISCARD
        }
    }

    internal fun requestOpeningBack(session: String): Boolean {
        val current = editor.current
        if (current.sessionId != session) return false
        if (current.openingBackRequested) return true
        if (current.opening == null || current.closed) return false
        editor.current = current.copy(openingBackRequested = true)
        if (current.opening == EditorOpening.PREVIEW && !current.dirty) finishOpeningExit(session, save = false)
        return true
    }

    internal fun cancelOpeningExit(session: String) {
        val current = editor.current
        if (current.sessionId == session && current.openingBackRequested && current.opening != EditorOpening.DRAFT) {
            editor.current = current.copy(openingBackRequested = false)
        }
    }

    internal fun finishOpeningExit(session: String, save: Boolean) {
        val current = editor.current
        if (current.sessionId != session || !current.openingBackRequested || current.opening == EditorOpening.DRAFT) return
        // Draft acquisition has finished. Stop only the read/render job, then
        // run the existing token-checked closing transaction in the live scope.
        editor.current = current.copy(opening = null)
        openingJob?.cancel()
        editor.current = current.copy(opening = null, openingBackRequested = false, busy = false)
        if (current.draft == null) closeWithoutDraft(session)
        else transactions.finish(save, restoration::stopObservers, interruptedPreview = current.bitmap == null)
    }

    internal fun closeWithoutDraft(session: String) {
        val current = editor.current
        if (requestExit(session) != DraftExit.CLOSE) return
        restoration.stopObservers()
        previews.clear()
        editor.saveAutoChoice(session, null)
        editor.current = current.copy(closed = true)
    }

    internal fun takeClose(session: String, pageId: String): Boolean {
        val current = editor.current
        if (current.sessionId != session || current.pageId != pageId || !current.closed || deliveredClose == session) return false
        deliveredClose = session
        return true
    }

    /** Full-screen tools own their own back handlers. Top and system back share this draft path. */
    internal fun handleDraftBack(): Boolean {
        val current = editor.current
        when {
            current.geometryPreparing -> cancelGeometryPreparation()
            current.restorationRunning -> cancelRestoration()
            current.workspace != EditorWorkspace.main && !current.previewFailed -> finishPanel()
            else -> return false
        }
        return true
    }

    internal fun finishPanel() {
        val state = editor.current
        if (state.busy || state.parameterExitPending || state.exitFailed) return
        val current = state.parameters ?: return setPanel(EditorPanel.MAIN)
        val tool = current.finish()
        if (tool.value == tool.initial) return discardParameters()
        if (state.parameterPreviewFailed) {
            editor.current = state.copy(exitFailed = true)
            return
        }
        // StateFlow retains its old instance for equal values. Use the published
        // tool for the transaction's reference check even on immediate return.
        if (current.change != null) editor.current = state.copy(tool = tool)
        transactions.adjustment(tool.value, checkNotNull(editor.current.parameters))
    }

    internal fun retryParameterExit() {
        val state = editor.current
        val tool = state.parameters ?: return
        if (state.busy || !state.exitFailed || state.parameterExitPending) return
        editor.current = state.copy(exitFailed = false, parameterExitPending = state.parameterPreviewFailed)
        if (!state.parameterPreviewFailed) return finishPanel()
        previews.previewAdjustment(tool) {
            editor.current = editor.current.copy(parameterExitPending = false)
            finishPanel()
        }
    }

    internal fun discardParameters() {
        if (editor.current.busy || editor.current.parameters == null) return
        previews.cancelPreview()
        editor.current = editor.current.copy(bitmap = previews.stableBitmap, transientPreview = false,
            workspace = EditorWorkspace.main, tool = null, exitFailed = false, parameterPreviewFailed = false,
            parameterExitPending = false,
            transactionResult = EditorTransactionResult.UNCHANGED)
    }

    internal fun continueEditing() {
        val state = editor.current
        if (state.busy) return
        editor.current = state.copy(exitFailed = false, brushExitPending = false, parameterExitPending = false)
        val tool = state.parameters ?: return
        if (state.exitFailed && !state.parameterPreviewFailed &&
            tool.displayed != ParameterFrame(tool.value, fast = false)) {
            previews.previewAdjustment(tool)
        }
    }

    fun geometry(transform: (GeometryRow) -> GeometryRow) {
        if (editor.current.workspace == EditorWorkspace.main) transactions.geometry(transform)
    }

    internal fun applyWorkspaceGeometry(edit: GeometryEdit, changed: GeometryRow) {
        if (editor.current.geometryEdit !== edit) return
        if (changed.hasEquivalentCropGeometry(edit.snapshot.geometry)) closeGeometry()
        else transactions.applyGeometry(edit, changed)
    }

    suspend fun renderNative(snapshot: RenderSnapshot) = previews.native(snapshot)

    internal fun openGeometry(anchor: CanvasAnchor) {
        val current = editor.current
        val snapshot = current.snapshot ?: return
        if (current.bitmap == null) return
        val identity = editor.current.previewIdentity ?: return
        if (current.busy || current.closed || current.draft == null || current.geometryPreparing || current.workspace != EditorWorkspace.main) return
        brushOpenJob?.cancel()
        val request = geometryPreviews.begin(identity)
        editor.current = current.copy(geometryPreparing = true)
        geometryJob = editor.scope.launch {
            try {
                val start = SystemClock.elapsedRealtime()
                val maxEdge = minOf(2560, maxOf(snapshot.sourceWidth, snapshot.sourceHeight))
                val bitmap = previews.source(snapshot, maxEdge)
                currentCoroutineContext().ensureActive()
                if (!geometryPreviews.accepts(request, editor.current.previewIdentity)) return@launch
                val latest = editor.current
                val geometry = GeometrySession(snapshot.geometry, snapshot.sourceWidth, snapshot.sourceHeight, snapshot.sourceGeometry)
                editor.current = latest.copy(
                    workspace = latest.workspace.openPanel(EditorPanel.GEOMETRY),
                    geometryPreparing = false, tool = GeometryEdit(snapshot, bitmap, geometry, anchor)
                )
                Log.d("GeometryScreen", "S06 preview prepared: ${bitmap.width}×${bitmap.height}, ${SystemClock.elapsedRealtime() - start}ms")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("GeometryScreen", "Unable to prepare geometry preview", e)
                if (geometryPreviews.accepts(request, editor.current.previewIdentity)) {
                    val latest = editor.current
                    editor.current = latest.copy(error = true, message = EditorMessage(), errorNonce = latest.errorNonce + 1)
                }
            } finally {
                if (geometryPreviews.accepts(request, editor.current.previewIdentity)) {
                    editor.current = editor.current.copy(geometryPreparing = false)
                }
            }
        }
    }

    internal fun cancelGeometryPreparation() {
        geometryPreviews.invalidate()
        geometryJob?.cancel()
        geometryJob = null
        editor.current = editor.current.copy(geometryPreparing = false)
    }

    internal fun closeGeometry() {
        val current = editor.current
        if (current.busy) return
        val edit = current.geometryEdit ?: return
        val revision = edit.snapshot.revision.id
        editor.current = current.copy(workspace = EditorWorkspace.main, tool = null, exitFailed = false, transactionResult = EditorTransactionResult.UNCHANGED,
            cropReturn = CropReturn(revision, revision, edit.entryAnchor, CropReturnKind.CANCEL))
    }

    internal fun consumeCropReturn(value: CropReturn) {
        if (editor.current.cropReturn == value) editor.current = editor.current.copy(cropReturn = null)
    }

    suspend fun renderFilter(snapshot: RenderSnapshot, filter: PageFilter) = previews.filter(snapshot, filter)

    internal suspend fun hasReadableBrushReference(snapshot: RenderSnapshot): Boolean {
        editor.beforePreview(EditorPreviewStage.BRUSH_CHECK)
        return editor.data?.renderer?.hasReadableBrushReference(snapshot) == true
    }

    internal fun openWorkspaceBrush(sliding: Boolean = false, stillAllowed: () -> Boolean = { true }) {
        val requested = editor.current.previewIdentity ?: return
        val current = editor.current
        val snapshot = current.snapshot ?: return
        val input = current.candidate?.let { snapshot.copy(restoration = it.row) } ?: snapshot
        if (!stillAllowed() || current.busy || current.closed || current.geometryPreparing ||
            current.candidatePreviewUpdating || current.candidatePreviewFailed ||
            current.workspace.openBrush().mode != WorkspaceMode.BRUSH ||
            current.brushSession != null || current.previewFailed) return
        when (input.brushCapability()) {
            BrushAccess.AVAILABLE -> return openBrush(sliding)
            BrushAccess.CHECKING -> Unit
            else -> return
        }
        if (brushOpenJob?.isActive == true) return
        brushOpenJob = editor.scope.launch {
            if (hasReadableBrushReference(input) && editor.current.previewIdentity == requested && stillAllowed() &&
                editor.current.workspace == current.workspace) openBrush(sliding)
        }
    }

    private fun openBrush(sliding: Boolean) {
        val current = editor.current
        val snap = current.snapshot ?: return
        val active = editor.draft ?: return
        val candidate = current.candidate
        if (current.busy || current.closed || current.geometryPreparing || current.candidatePreviewUpdating || current.candidatePreviewFailed) return
        val input = current.candidateSession?.snapshot(snap) ?: snap
        if (!input.hasAlignedBrushResult()) return
        val workspace = current.workspace.openBrush()
        if (workspace.mode != WorkspaceMode.BRUSH || current.brushSession != null) return
        editor.saveAutoChoice(editor.id, null)
        editor.current = current.copy(
            workspace = workspace,
            tool = BrushSession(input, active, candidate?.row?.id, sliding),
            importChoice = null
        )
    }

    internal fun addBrushStroke(stroke: BrushStroke) {
        val current = editor.current
        if (current.busy || current.brushExitPending || current.exitFailed) return
        val session = current.brushSession ?: return
        editor.current = current.copy(tool = session.copy(added = session.added + stroke, undone = emptyList()))
    }

    internal fun undoBrushStroke() {
        val current = editor.current
        if (current.busy || current.brushExitPending || current.exitFailed) return
        val session = current.brushSession ?: return
        val stroke = session.added.lastOrNull() ?: return
        editor.current = current.copy(tool = session.copy(
            added = session.added.dropLast(1), undone = session.undone + stroke
        ))
    }

    internal fun redoBrushStroke() {
        val current = editor.current
        if (current.busy || current.brushExitPending || current.exitFailed) return
        val session = current.brushSession ?: return
        val stroke = session.undone.lastOrNull() ?: return
        editor.current = current.copy(tool = session.copy(
            added = session.added + stroke, undone = session.undone.dropLast(1)
        ))
    }

    internal fun requestBrushExit(key: Any) {
        val state = editor.current
        if (state.busy || state.brushSession?.key !== key) return
        if (state.brushSession?.added.isNullOrEmpty()) return closeBrush()
        if (state.brushExitPending) return
        if (editor.brushPresentation?.let(::applyBrush) == true) return
        editor.current = state.copy(brushExitPending = true, exitFailed = false, transactionResult = null)
    }

    internal fun failBrushExit() {
        if (editor.current.brushExitPending) editor.current = editor.current.copy(brushExitPending = false, exitFailed = true)
    }

    internal fun closeBrush() {
        if (!editor.current.busy) closeBrush(applied = false)
    }

    private fun closeBrush(applied: Boolean) {
        val current = editor.current
        editor.brushPresentation = null
        editor.current = current.copy(workspace = current.workspace.closeBrush(applied), tool = null, brushExitPending = false, exitFailed = false,
            transactionResult = if (applied) current.transactionResult else EditorTransactionResult.UNCHANGED)
    }

    internal fun attachBrushPresentation(presentation: BrushPresentation) {
        if (editor.current.brushSession?.key === presentation.sessionKey) editor.brushPresentation = presentation
    }

    internal fun detachBrushPresentation(presentation: BrushPresentation) {
        if (editor.brushPresentation === presentation) editor.brushPresentation = null
    }

    internal fun canApplyBrush(presentation: BrushPresentation): Boolean {
        val current = editor.current
        val session = current.brushSession ?: return false
        return editor.brushPresentation === presentation && session.key === presentation.sessionKey &&
            current.workspace.mode == WorkspaceMode.BRUSH && !current.busy && !current.closed &&
            !current.previewFailed && !current.candidatePreviewUpdating && !current.candidatePreviewFailed &&
            current.snapshot?.revision?.id == session.snapshot.revision.id && current.draft == session.draft &&
            current.candidate?.row?.id == session.candidateId && session.added.isNotEmpty() &&
            presentation.showsCompletedStrokes(session.added)
    }

    internal fun applyBrush(presentation: BrushPresentation): Boolean {
        if (!canApplyBrush(presentation)) return false
        val current = editor.current
        val session = checkNotNull(current.brushSession)
        val strokes = BrushStrokes.parse(session.snapshot.mask?.strokesJson) + session.added
        if (session.candidateId != null) {
            return restoration.refreshCandidatePreview(checkNotNull(current.candidateSession).history.change(strokes))
        }
        transactions.applyBrush(session, strokes) { closeBrush(applied = true) }
        return true
    }

    internal suspend fun brushImages(session: BrushSession, maxEdge: Int?) = previews.brushImages(session, maxEdge)

    internal suspend fun renderBrushPatch(
        preview: PageRenderer.BrushPreview,
        strokes: List<BrushStroke>,
        area: android.graphics.Rect
    ) = checkNotNull(editor.data).renderer.brushPreviewPatch(preview, strokes, area)

    suspend fun renderComparison(snapshot: RenderSnapshot, candidate: RestorationCandidate) =
        previews.comparison(snapshot, candidate)

    internal fun open(
        id: String,
        session: String,
        initialImportChoice: ProcessingChoice? = null,
        initialPageIds: List<String> = emptyList(),
        entryPreview: EditorEntryPreview? = null
    ) {
        if (editor.id == session && editor.current.pageId == id) return
        startOpen(id, session, initialImportChoice, initialPageIds, entryPreview)
    }

    internal fun retryPageTurnOpen(id: String, session: String, initialPageIds: List<String>) {
        val current = editor.current
        if (current.pageId != id || current.sessionId != session || current.busy || current.closed ||
            current.draft != null || !current.error) return
        startOpen(id, session, null, initialPageIds, null)
    }

    private fun startOpen(
        id: String,
        session: String,
        initialImportChoice: ProcessingChoice?,
        initialPageIds: List<String>,
        entryPreview: EditorEntryPreview?
    ) {
        val previousPageIds = editor.current.pageIds
        brushOpenJob?.cancel()
        cancelGeometryPreparation()
        restoration.releaseCandidate(editor.current)
        restoration.stopObservers()
        previews.clear()
        transactions.clear()
        val restoredChoice = savedState.get<ProcessingChoice>("importChoice")
            .takeIf { savedState.get<String>("autoAiSession") == session }
        val automaticChoice = restoredChoice ?: initialImportChoice
        editor.saveAutoChoice(session, automaticChoice)
        val knownPageIds = initialPageIds.takeIf { id in it }
            ?: previousPageIds.takeIf { id in it }.orEmpty()
        editor.reset(
            EditorState(
                sessionId = session,
                pageId = id,
                opening = EditorOpening.DRAFT,
                pageIds = knownPageIds,
                pendingImportChoice = automaticChoice
            )
        )
        val scope = editor.scope
        openingJob = scope.launch {
            try {
                val entry = entryPreview?.candidate?.takeIf {
                    entryPreview.session == session && it.page.id == id && automaticChoice == null
                }?.let { it.page to it.head }
                if (entry == null) {
                    entryPreview?.clear()
                    editor.beforePreview(EditorPreviewStage.DRAFT)
                    currentCoroutineContext().ensureActive()
                }
                val source = ScanData.get(getApplication())
                currentCoroutineContext().ensureActive()
                editor.data = source
                editor.current = editor.current.copy(aiParams = source.aiPreferences.current)
                restoration.startAiObservers(source)
                val working = if (entry != null) {
                    editor.beforePreview(EditorPreviewStage.DRAFT_LOOKUP)
                    currentCoroutineContext().ensureActive()
                    val (draft, matches) = source.documents.beginDraftFromThumbnail(entry.first, entry.second)
                    currentCoroutineContext().ensureActive()
                    if (editor.scope !== scope) return@launch
                    entryPreview.verify(matches)
                    draft
                } else source.documents.beginDraft(id)
                currentCoroutineContext().ensureActive()
                if (editor.scope !== scope) return@launch
                transactions.restore(working)
                if (entry != null) {
                    // Preserve the verified handoff while the draft is still initializing.
                    editor.beforePreview(EditorPreviewStage.DRAFT)
                    currentCoroutineContext().ensureActive()
                }
                editor.current = editor.current.copy(opening = EditorOpening.PREVIEW)
                if (editor.current.openingBackRequested) {
                    if (!editor.current.dirty) {
                        finishOpeningExit(session, save = false)
                        return@launch
                    }
                    state.first { !it.openingBackRequested }
                }
                previews.refresh(entryPreview)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                entryPreview?.clear()
                if (editor.scope === scope) {
                    val current = editor.current
                    editor.current = current.copy(error = true, message = EditorMessage(), errorNonce = current.errorNonce + 1)
                }
            } finally {
                if (editor.scope === scope && editor.current.opening != null) {
                    val current = editor.current
                    editor.current = current.copy(opening = null, busy = false)
                    if (current.openingBackRequested && !current.dirty) {
                        finishOpeningExit(session, save = false)
                    }
                }
            }
        }
    }

    internal fun clearClosedSession(session: String) {
        val current = editor.current
        if (current.sessionId == session && current.closed) {
            editor.current = EditorState(
                sessionId = current.sessionId,
                pageId = current.pageId,
                busy = false,
                closed = true
            )
        }
    }

    internal fun retryWorkspacePreview() = previews.retryWorkspacePreview()
    private fun updateParameters(change: (ParameterEditSession) -> ParameterEditSession) {
        val state = editor.current
        val tool = state.parameters ?: return
        if (state.busy || state.exitFailed || state.parameterExitPending) return
        val next = change(tool)
        if (next == tool) return
        editor.current = state.copy(tool = next)
        previews.previewAdjustment(next)
    }

    internal fun retryParameterPreview() {
        val state = editor.current
        if (!state.busy && !state.exitFailed && state.parameterPreviewFailed) {
            state.parameters?.let { previews.previewAdjustment(it) }
        }
    }

    internal fun beginSlider(field: AdjustmentField, amount: Int): SliderGesture {
        val gesture = SliderGesture(field)
        if (editor.current.workspace.mode == WorkspaceMode.ADJUST) {
            updateParameters { it.begin(gesture, amount) }
        }
        return gesture
    }

    internal fun updateSlider(gesture: SliderGesture, amount: Int) =
        updateParameters { it.update(gesture, amount) }

    internal fun finishSlider(gesture: SliderGesture) =
        updateParameters { it.end(gesture) }

    fun adjustment(value: Adjustment) {
        when (editor.current.workspace.mode) {
            WorkspaceMode.ADJUST -> updateParameters { it.finish().finish(value.copy(filter = it.initial.filter)) }
            WorkspaceMode.FILTER -> updateParameters { it.finish(it.initial.copy(filter = value.filter)) }
            WorkspaceMode.EDIT -> if (editor.current.workspace == EditorWorkspace.main && editor.current.snapshot != null)
                transactions.adjustment(value)
            else -> Unit
        }
    }

    val mockAvailable get() = restoration.mockAvailable
    fun setSheetChoice(choice: ProcessingChoice) = restoration.setSheetChoice(choice)
    fun startLocalAi(overrideParameters: LocalRestorationParameters? = null) = restoration.startLocalAi(overrideParameters)
    fun startMock(fail: Boolean = false) = restoration.startMock(fail)

    override fun onCleared() {
        brushOpenJob?.cancel()
        cancelGeometryPreparation()
        restoration.stopObservers()
        restoration.cancelRestoration()
        restoration.releaseCandidate(editor.current)
        previews.clear()
        transactions.clear()
        editor.reset(EditorState(busy = false, closed = true))
    }

    fun cancelRestoration() = restoration.cancelRestoration()
    fun rejectCandidate(reprocess: Boolean) = restoration.rejectCandidate(reprocess)
    fun retryCandidatePreview() = restoration.retryCandidatePreview()
    fun applyCandidate() = restoration.applyCandidate()

    suspend fun loadRevisionHistory() = transactions.loadRevisionHistory()

    suspend fun renderHistoryThumbnail(snapshot: RenderSnapshot): Bitmap =
        checkNotNull(editor.data).renderer.render(snapshot, RenderSpec(maxEdge = 180))

    suspend fun renderHistoryPreview(snapshot: RenderSnapshot): Bitmap =
        checkNotNull(editor.data).renderer.render(snapshot, RenderSpec(maxEdge = 1024))

    fun switchToRevision(revisionId: String) {
        if (editor.current.workspace == EditorWorkspace.main) transactions.switchToRevision(revisionId)
    }

    internal fun deleteHistoricalRevision(revisionId: String, generation: Long) =
        transactions.deleteHistoricalRevision(revisionId, generation)

    fun restoreOriginal() = transactions.restoreOriginal()

    fun physicalSize(size: MmSize?) {
        if (editor.current.workspace == EditorWorkspace.main) transactions.physicalSize(size)
    }

    fun undo() {
        when {
            editor.current.parameters != null -> updateParameters { it.undo() }
            editor.current.workspace.mode == WorkspaceMode.COMPARE -> restoration.moveCandidate(false)
            editor.current.workspace == EditorWorkspace.main -> transactions.undo()
        }
    }

    fun redo() {
        when {
            editor.current.parameters != null -> updateParameters { it.redo() }
            editor.current.workspace.mode == WorkspaceMode.COMPARE -> restoration.moveCandidate(true)
            editor.current.workspace == EditorWorkspace.main -> transactions.redo()
        }
    }

    fun finish(save: Boolean) {
        if (editor.current.workspace == EditorWorkspace.main || editor.current.previewFailed) {
            transactions.finish(save, restoration::stopObservers)
        }
    }
}
