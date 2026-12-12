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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class EditorViewModel(app: Application, private val savedState: SavedStateHandle) : AndroidViewModel(app) {
    private companion object {
        // A destroyed ViewModel cannot own cleanup of unpublished candidate assets.
        val candidateCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
    private val editor = EditorSession(viewModelScope, savedState)
    internal val state = editor.state
    internal val brushPresentation get() = editor.brushPresentation
    internal var beforePreview by editor::beforePreview
    private var candidateStrokes = emptyList<BrushStroke>()
    private val previews = EditorPreviewController(editor)
    private val transactions = EditorTransactionController(editor, previews)
    internal var beforeWrite by transactions::beforeWrite
    private var openJob: Job? = null
    private var geometryJob: Job? = null
    private var brushOpenJob: Job? = null
    private var restorationJob: Job? = null
    private var candidatePreviewJob: Job? = null
    private val candidatePreviews = PreviewRequests()
    private var modelsObserverJob: Job? = null
    private var prefsObserverJob: Job? = null
    private val geometryPreviews = PreviewRequests()

    internal fun takeMessages(state: EditorState) = editor.takeMessages(state)

    fun setPanel(panel: EditorPanel) {
        val current = editor.current
        if (current.closed || current.busy || current.geometryPreparing || current.tool != null ||
            current.candidate != null || panel == EditorPanel.GEOMETRY) return
        if (panel != EditorPanel.MAIN && (!current.toolsEnabled || current.workspace != EditorWorkspace.main)) return
        val tool = if (panel == EditorPanel.ADJUST) {
            transactions.checkpoint()
        } else null
        if (panel != EditorPanel.AI) editor.saveAutoChoice(editor.id, null)
        editor.current = current.copy(workspace = current.workspace.openPanel(panel), tool = tool,
            autoBinarizationChoice = current.autoBinarizationChoice.takeIf { panel == EditorPanel.AI })
    }

    fun endAdjustmentPanel() {
        if (editor.current.tool !is AdjustmentSession || editor.current.busy) return
        previews.cancelPreview()
        editor.current = editor.current.copy(bitmap = previews.stableBitmap, transientPreview = false,
            workspace = EditorWorkspace.main, tool = null)
    }

    fun cancelAdjustmentPanel() = transactions.cancelAdjustmentPanel()

    fun geometry(transform: (GeometryRow) -> GeometryRow) {
        if (editor.current.workspace == EditorWorkspace.main) transactions.geometry(transform)
    }

    internal fun applyWorkspaceGeometry(edit: GeometryEdit, changed: GeometryRow) {
        if (editor.current.geometryEdit !== edit) return
        if (changed.hasEquivalentCropGeometry(edit.snapshot.geometry)) closeGeometry()
        else transactions.applyGeometry(edit, changed)
    }

    suspend fun renderNative(snapshot: RenderSnapshot): Bitmap =
        checkNotNull(editor.data).renderer.render(snapshot, RenderSpec(maxEdge = null))

    internal suspend fun prepareGeometryPreview(snapshot: RenderSnapshot, maxEdge: Int): Bitmap {
        editor.beforePreview(EditorPreviewStage.GEOMETRY)
        return checkNotNull(editor.data).renderer.renderSourcePreview(snapshot, maxEdge)
    }

    internal fun openGeometry(anchor: CanvasAnchor) {
        val current = editor.current
        val snapshot = current.snapshot ?: return
        if (current.bitmap == null) return
        val identity = editor.previewIdentity() ?: return
        if (current.busy || current.geometryPreparing || current.workspace != EditorWorkspace.main) return
        val request = geometryPreviews.begin(identity)
        editor.current = current.copy(geometryPreparing = true)
        geometryJob = editor.scope.launch {
            var pending: Bitmap? = null
            try {
                val start = SystemClock.elapsedRealtime()
                val maxEdge = minOf(2560, maxOf(snapshot.sourceWidth, snapshot.sourceHeight))
                val bitmap = prepareGeometryPreview(snapshot, maxEdge)
                pending = bitmap
                currentCoroutineContext().ensureActive()
                if (!geometryPreviews.accepts(request, editor.previewIdentity())) return@launch
                val latest = editor.current
                val geometry = GeometrySession(snapshot.geometry, snapshot.sourceWidth, snapshot.sourceHeight, snapshot.sourceGeometry)
                editor.current = latest.copy(
                    workspace = latest.workspace.openPanel(EditorPanel.GEOMETRY),
                    geometryPreparing = false, tool = GeometryEdit(snapshot, bitmap, geometry, anchor)
                )
                pending = null
                Log.d("GeometryScreen", "S06 preview prepared: ${bitmap.width}×${bitmap.height}, ${SystemClock.elapsedRealtime() - start}ms")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("GeometryScreen", "Unable to prepare geometry preview", e)
                if (geometryPreviews.accepts(request, editor.previewIdentity())) {
                    val latest = editor.current
                    editor.current = latest.copy(error = true, errorMessage = null, errorNonce = latest.errorNonce + 1)
                }
            } finally {
                pending?.recycle()
                if (geometryPreviews.accepts(request, editor.previewIdentity())) {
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
        editor.current = current.copy(workspace = EditorWorkspace.main, tool = null,
            cropReturn = CropReturn(revision, revision, edit.entryAnchor, CropReturnKind.CANCEL))
    }

    internal fun consumeCropReturn(value: CropReturn) {
        if (editor.current.cropReturn == value) editor.current = editor.current.copy(cropReturn = null)
    }

    suspend fun renderFilter(snapshot: RenderSnapshot, filter: PageFilter): Bitmap {
        val a = Adjustment.parse(snapshot.adjustment?.parametersJson).copy(filter = filter)
        return checkNotNull(editor.data).renderer.render(
            snapshot.copy(adjustment = AdjustmentRow("filter-preview", snapshot.page.id, a.json())),
            RenderSpec(maxEdge = 160)
        )
    }

    internal suspend fun hasReadableBrushReference(snapshot: RenderSnapshot): Boolean =
        editor.data?.renderer?.hasReadableBrushReference(snapshot) == true

    internal fun openWorkspaceBrush(sliding: Boolean = false, stillAllowed: () -> Boolean = { true }) {
        val requested = editor.previewIdentity() ?: return
        val current = editor.current
        val snapshot = current.snapshot ?: return
        val input = current.candidate?.let { snapshot.copy(restoration = it.row) } ?: snapshot
        if (!stillAllowed() || current.busy || current.closed || current.geometryPreparing ||
            current.candidatePreviewUpdating || current.candidatePreviewFailed ||
            current.workspace.openBrush().mode != WorkspaceMode.BRUSH ||
            current.brushSession != null || !input.hasAlignedBrushResult()) return
        if (input.restoration?.whiteBackground?.let { it in 0..255 } == true) {
            openBrush(sliding)
            return
        }
        if (brushOpenJob?.isActive == true) return
        brushOpenJob = editor.scope.launch {
            if (hasReadableBrushReference(input) && editor.previewIdentity() == requested && stillAllowed() &&
                editor.current.workspace == current.workspace) openBrush(sliding)
        }
    }

    private fun openBrush(sliding: Boolean) {
        val current = editor.current
        val snap = current.snapshot ?: return
        val active = editor.draft ?: return
        val candidate = current.candidate
        if (current.busy || current.closed || current.candidatePreviewUpdating || current.candidatePreviewFailed) return
        val input = if (candidate == null) snap else snap.copy(
            restoration = candidate.row,
            mask = BrushStrokes.mask(candidate.row.geometryId, candidateStrokes)
        )
        if (!input.hasAlignedBrushResult()) return
        val workspace = current.workspace.openBrush()
        if (workspace.mode != WorkspaceMode.BRUSH || current.brushSession != null) return
        editor.saveAutoChoice(editor.id, null)
        editor.current = current.copy(
            workspace = workspace,
            tool = BrushSession(input, active, candidate?.row?.id, sliding),
            autoBinarizationChoice = null
        )
    }

    internal fun addBrushStroke(stroke: BrushStroke) {
        val current = editor.current
        if (current.busy) return
        val session = current.brushSession ?: return
        editor.current = current.copy(tool = session.copy(added = session.added + stroke, undone = emptyList()))
    }

    internal fun undoBrushStroke() {
        val current = editor.current
        if (current.busy) return
        val session = current.brushSession ?: return
        val stroke = session.added.lastOrNull() ?: return
        editor.current = current.copy(tool = session.copy(
            added = session.added.dropLast(1), undone = session.undone + stroke
        ))
    }

    internal fun redoBrushStroke() {
        val current = editor.current
        if (current.busy) return
        val session = current.brushSession ?: return
        val stroke = session.undone.lastOrNull() ?: return
        editor.current = current.copy(tool = session.copy(
            added = session.added + stroke, undone = session.undone.dropLast(1)
        ))
    }

    internal fun closeBrush() {
        if (!editor.current.busy) closeBrush(applied = false)
    }

    private fun closeBrush(applied: Boolean) {
        val current = editor.current
        editor.brushPresentation = null
        editor.current = current.copy(workspace = current.workspace.closeBrush(applied), tool = null)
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
            return refreshCandidatePreview(strokes)
        }
        transactions.applyBrush(session, strokes) { closeBrush(applied = true) }
        return true
    }

    internal suspend fun prepareBrushPreview(snapshot: RenderSnapshot, maxEdge: Int?): PageRenderer.BrushPreview {
        editor.beforePreview(if (maxEdge == null) EditorPreviewStage.BRUSH_HIGH else EditorPreviewStage.BRUSH_LOW)
        return checkNotNull(editor.data).renderer.prepareBrushPreview(snapshot, maxEdge)
    }

    internal suspend fun renderBrushPatch(
        preview: PageRenderer.BrushPreview,
        strokes: List<BrushStroke>,
        area: android.graphics.Rect
    ) = checkNotNull(editor.data).renderer.brushPreviewPatch(preview, strokes, area)

    internal suspend fun renderBrushOriginal(snapshot: RenderSnapshot, maxEdge: Int?): Bitmap =
        checkNotNull(editor.data).renderer.render(snapshot.copy(restoration = null, mask = null, adjustment = null),
            RenderSpec(maxEdge = maxEdge))

    suspend fun renderComparison(
        snapshot: RenderSnapshot,
        candidate: RestorationCandidate
    ): Pair<Bitmap, Bitmap> {
        val baseline = snapshot.copy(restoration = null, mask = null)
        val maskRow = BrushStrokes.mask(candidate.row.geometryId, candidateStrokes, id = "compare-mask-preview")
        val before = renderNative(baseline.copy(adjustment = null))
        try {
            return before to renderNative(baseline.copy(restoration = candidate.row, mask = maskRow))
        } catch (e: Throwable) {
            before.recycle()
            throw e
        }
    }

    private fun stopObservers() {
        modelsObserverJob?.cancel()
        modelsObserverJob = null
        prefsObserverJob?.cancel()
        prefsObserverJob = null
        candidatePreviewJob?.cancel()
        candidatePreviewJob = null
    }

    fun open(id: String, session: String, initialAutoBinarization: Boolean? = null) {
        if (editor.id == session && editor.current.pageId == id) return
        openJob?.cancel()
        brushOpenJob?.cancel()
        cancelGeometryPreparation()
        releaseCandidate(editor.current)
        candidateStrokes = emptyList()
        previews.cancelPreview()
        stopObservers()
        previews.clear()
        editor.brushPresentation = null
        transactions.clear()
        val restoredChoice = savedState.get<Boolean>("autoBinarizationChoice")
            .takeIf { savedState.get<String>("autoAiSession") == session }
        val automaticChoice = restoredChoice ?: initialAutoBinarization
        editor.saveAutoChoice(session, automaticChoice)
        editor.reset(EditorState(sessionId = session, pageId = id, pendingAutoBinarization = automaticChoice))
        openJob = editor.scope.launch {
            try {
                val source = ScanData.get(getApplication())
                currentCoroutineContext().ensureActive()
                editor.data = source
                editor.current = editor.current.copy(aiParams = source.aiPreferences.current)
                startAiObservers(source)
                val working = source.documents.beginDraft(id)
                currentCoroutineContext().ensureActive()
                if (editor.id != session) return@launch
                transactions.restore(working)
                previews.refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (editor.id == session) {
                    editor.current = editor.current.copy(error = true, errorMessage = null, errorNonce = editor.current.errorNonce + 1)
                }
            } finally {
                if (editor.id == session) editor.current = editor.current.copy(busy = false)
            }
        }
    }

    private fun startAiObservers(source: ScanData) {
        modelsObserverJob?.cancel()
        modelsObserverJob = editor.scope.launch {
            source.models.observeModels().collect { models ->
                val defaultModel = models.firstOrNull { it.isDefault } ?: models.firstOrNull()
                editor.current = editor.current.copy(
                    defaultModel = defaultModel,
                    installedModelCount = models.size
                )
            }
        }
        prefsObserverJob?.cancel()
        prefsObserverJob = editor.scope.launch {
            source.aiPreferences.state.collect { params ->
                editor.current = editor.current.copy(aiParams = params)
            }
        }
    }

    internal fun retryWorkspacePreview() = previews.retryWorkspacePreview()
    fun previewAdjustment(value: Adjustment) = previews.previewAdjustment(value)

    fun adjustment(value: Adjustment) {
        if (editor.current.workspace.mode in listOf(WorkspaceMode.EDIT, WorkspaceMode.ADJUST, WorkspaceMode.FILTER) &&
            editor.current.workspace.overlay == null && editor.current.snapshot != null) transactions.adjustment(value)
    }

    val mockAvailable: Boolean get() = DevelopmentRestoration.available

    fun setSheetBinarization(enabled: Boolean) {
        val current = editor.current
        if (current.workspace.overlay != WorkspaceOverlay.HANDWRITING) return
        if (current.autoBinarizationChoice != null) {
            editor.saveAutoChoice(editor.id, enabled)
            editor.current = current.copy(autoBinarizationChoice = enabled)
        } else {
            editor.data?.aiPreferences?.setBinarizationEnabled(enabled)
        }
    }

    fun startLocalAi(overrideParameters: LocalRestorationParameters? = null) {
        val source = editor.data ?: return
        val active = editor.draft ?: return
        val snapshot = editor.current.snapshot ?: return
        val model = editor.current.defaultModel ?: return
        val params = overrideParameters ?: source.aiPreferences.current.copy(
            binarizationEnabled = editor.current.autoBinarizationChoice ?: source.aiPreferences.current.binarizationEnabled
        )
        startRestoration(isMock = false, modelName = model.displayName) { progress ->
            source.restoration.process(
                draft = active,
                snapshot = snapshot,
                model = ModelReference(model.id, model.version, model.sha256),
                config = params.toRestorationConfig(),
                engine = source.localEngine,
                retainForEditor = false,
                onEvent = progress
            )
        }
    }

    fun startMock(fail: Boolean = false) {
        if (!mockAvailable) return
        val source = editor.data ?: return
        val active = editor.draft ?: return
        val snapshot = editor.current.snapshot ?: return
        startRestoration(isMock = true, modelName = null) { progress ->
            val engine = DevelopmentRestoration.create(getApplication(), source, snapshot, fail)
            source.restoration.process(
                active, snapshot, ModelReference("debug-mock", "1", "not-a-model"),
                RestorationConfig("MOCK", "{}"), engine, onEvent = progress
            )
        }
    }

    private fun startRestoration(
        isMock: Boolean,
        modelName: String?,
        process: suspend ((RestorationEvent) -> Unit) -> RestorationCandidate
    ) {
        val current = editor.current
        val identity = editor.previewIdentity() ?: return
        if (current.busy || current.closed || current.candidate != null ||
            current.workspace.overlay != WorkspaceOverlay.HANDWRITING) return
        previews.cancelPreview()
        editor.saveAutoChoice(editor.id, null)
        editor.current = current.copy(
            busy = true,
            error = false,
            errorMessage = null,
            bitmap = previews.stableBitmap,
            transientPreview = false,
            workspace = current.workspace.startProcessing(),
            autoBinarizationChoice = null,
            restorationIsMock = isMock,
            restorationModelName = modelName,
            restorationProgress = RestorationEvent.Preparing
        )
        restorationJob = editor.scope.launch {
            try {
                val result = process { event ->
                    if (editor.previewIdentity() == identity) editor.current = editor.current.copy(restorationProgress = event)
                }
                if (!currentCoroutineContext().isActive || editor.previewIdentity() != identity) {
                    disposeCandidate(result)
                    currentCoroutineContext().ensureActive()
                    return@launch
                }
                editor.current = editor.current.copy(
                    candidate = result, restorationProgress = null,
                    workspace = editor.current.workspace.showCandidate(result.row.id),
                    candidatePreviewUpdating = false,
                    candidatePreviewFailed = false
                )
            } catch (e: CancellationException) {
                if (editor.id == identity.session) editor.current = editor.current.copy(
                    cancelledNonce = editor.current.cancelledNonce + 1, cancelledIsMock = isMock
                )
                throw e
            } catch (e: Exception) {
                if (editor.id == identity.session) editor.current = editor.current.copy(
                    error = true,
                    errorMessage = e.message?.takeIf { !isMock && it.isNotBlank() },
                    errorNonce = editor.current.errorNonce + 1
                )
            } finally {
                if (editor.id == identity.session) editor.current = editor.current.copy(
                    busy = false,
                    workspace = editor.current.workspace.finishProcessing(),
                    restorationProgress = null,
                    restorationModelName = null
                )
            }
        }
    }

    override fun onCleared() {
        openJob?.cancel()
        brushOpenJob?.cancel()
        cancelGeometryPreparation()
        previews.cancelPreview()
        stopObservers()
        restorationJob?.cancel()
        releaseCandidate(editor.current)
        previews.clear()
        editor.brushPresentation = null
        transactions.clear()
        editor.reset(EditorState(busy = false, closed = true))
        super.onCleared()
    }

    fun cancelRestoration() {
        if (editor.current.restorationRunning) restorationJob?.cancel()
    }

    private fun releaseCandidate(state: EditorState) {
        candidatePreviews.invalidate()
        candidatePreviewJob?.cancel()
        candidatePreviewJob = null
        state.candidate?.let(::disposeCandidate)
    }

    private fun disposeCandidate(candidate: RestorationCandidate) {
        candidate.retireBitmaps()
        val retained = candidate.retained
        if (retained != null) retained.close()
        else editor.data?.localEngine?.let { engine ->
            candidateCleanupScope.launch {
                engine.discardCandidateAssets(candidate.row.outputAssetId, candidate.row.binaryReferenceAssetId)
            }
        }
    }

    fun rejectCandidate(reprocess: Boolean) {
        val current = editor.current
        val candidate = current.candidate ?: return
        if (current.busy || current.workspace.mode != WorkspaceMode.COMPARE) return
        clearCandidate(current.workspace.rejectCandidate(reprocess && candidate.row.actualBackend != "MOCK"))
    }

    private fun clearCandidate(destination: EditorWorkspace) {
        val current = editor.current
        candidateStrokes = emptyList()
        editor.saveAutoChoice(editor.id, null)
        editor.current = current.copy(
            candidate = null,
            workspace = destination,
            autoBinarizationChoice = null,
            candidatePreviewUpdating = false,
            candidatePreviewFailed = false
        )
        releaseCandidate(current)
    }

    private fun refreshCandidatePreview(strokes: List<BrushStroke>): Boolean {
        val currentState = editor.current
        val currentCandidate = currentState.candidate ?: return false
        val snapshot = currentState.snapshot ?: return false
        val source = editor.data ?: return false
        val identity = editor.previewIdentity() ?: return false
        if (currentState.draft != currentCandidate.draft || currentState.closed || currentState.busy) return false
        editor.brushPresentation = null
        candidateStrokes = strokes
        val request = candidatePreviews.begin(identity)
        candidatePreviewJob?.cancel()
        editor.current = currentState.copy(
            workspace = currentState.workspace.closeBrush(applied = true),
            tool = null,
            candidatePreviewUpdating = true,
            candidatePreviewFailed = false
        )
        candidatePreviewJob = editor.scope.launch {
            var owned: Bitmap? = null
            try {
                editor.beforePreview(EditorPreviewStage.CANDIDATE)
                val maskRow = BrushStrokes.mask(currentCandidate.row.geometryId, strokes, id = "candidate-mask-preview")
                val updatedAfter = source.renderer.render(snapshot.copy(restoration = currentCandidate.row, mask = maskRow),
                    RenderSpec(maxEdge = 1024))
                owned = updatedAfter
                currentCoroutineContext().ensureActive()
                val latest = editor.current.candidate
                if (latest != null && candidatePreviews.accepts(request, editor.previewIdentity())) {
                    editor.current = editor.current.copy(
                        candidate = latest.withAfter(updatedAfter),
                        candidatePreviewUpdating = false,
                        candidatePreviewFailed = false
                    )
                    latest.afterLease?.retire()
                    owned = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                val latest = editor.current.candidate
                if (latest != null && candidatePreviews.accepts(request, editor.previewIdentity())) {
                    editor.current = editor.current.copy(
                        candidatePreviewUpdating = false,
                        candidatePreviewFailed = true
                    )
                }
            } finally { owned?.recycle() }
        }
        return true
    }

    fun retryCandidatePreview() {
        val current = editor.current
        if (current.candidate == null || !current.candidatePreviewFailed) return
        refreshCandidatePreview(candidateStrokes)
    }

    fun applyCandidate() {
        val current = editor.current
        val candidate = current.candidate ?: return
        if (current.workspace.mode != WorkspaceMode.COMPARE || current.candidatePreviewUpdating ||
            current.candidatePreviewFailed) return
        val mask = BrushStrokes.mask(candidate.row.geometryId, candidateStrokes)
        transactions.applyCandidate(candidate, mask) { clearCandidate(EditorWorkspace.main) }
    }

    suspend fun loadRevisionHistory() = transactions.loadRevisionHistory()

    suspend fun renderHistoryThumbnail(snapshot: RenderSnapshot): Bitmap =
        checkNotNull(editor.data).renderer.render(snapshot, RenderSpec(maxEdge = 180))

    suspend fun renderHistoryPreview(snapshot: RenderSnapshot): Bitmap =
        checkNotNull(editor.data).renderer.render(snapshot, RenderSpec(maxEdge = 1024))

    fun switchToRevision(revisionId: String) {
        if (editor.current.workspace == EditorWorkspace.main) transactions.switchToRevision(revisionId)
    }

    suspend fun deleteHistoricalRevision(revisionId: String) = transactions.deleteHistoricalRevision(revisionId)

    fun physicalSize(size: MmSize?) {
        if (editor.current.workspace == EditorWorkspace.main) transactions.physicalSize(size)
    }

    fun undo() {
        if (editor.current.workspace == EditorWorkspace.main) transactions.undo()
    }

    fun redo() {
        if (editor.current.workspace == EditorWorkspace.main) transactions.redo()
    }

    fun finish(save: Boolean) {
        if (editor.current.workspace == EditorWorkspace.main || editor.current.previewFailed) {
            transactions.finish(save, ::stopObservers)
        }
    }
}
