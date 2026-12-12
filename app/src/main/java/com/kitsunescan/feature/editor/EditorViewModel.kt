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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.UUID

internal data class BrushSession(
    val snapshot: RenderSnapshot,
    val draft: EditDraftRow,
    val candidateId: String?,
    val initialSliding: Boolean,
    val added: List<BrushStroke> = emptyList(),
    val undone: List<BrushStroke> = emptyList(),
    val key: Any = Any()
)

internal enum class EditorPreviewStage { SNAPSHOT, BITMAP, GEOMETRY, BRUSH_LOW, BRUSH_HIGH, BRUSH_PATCH }

internal data class EditorState(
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
    val brushSession: BrushSession? = null,
    val geometryPreparing: Boolean = false,
    val geometryEdit: GeometryEdit? = null,
    val cropReturn: CropReturn? = null,
    val transactionResult: EditorTransactionResult? = null,
    val defaultModel: ModelPackageRow? = null,
    val installedModelCount: Int = 0,
    val aiParams: LocalRestorationParameters = LocalRestorationParameters(),
    val restorationProgress: RestorationEvent? = null,
    val restorationRunning: Boolean = false,
    val restorationIsMock: Boolean = false,
    val restorationModelName: String? = null,
    val cancelledNonce: Long = 0L,
    val cancelledIsMock: Boolean = false,
    val candidate: RestorationCandidate? = null,
    val candidateMaskRegions: List<MaskRect> = emptyList(),
    val candidatePreviewUpdating: Boolean = false,
    val candidatePreviewFailed: Boolean = false,
    val initialHandwritingHandledSession: String? = null,
    val autoBinarizationChoice: Boolean? = null
) {
    val dirty: Boolean get() = draft?.let { it.baseRevisionId != it.workingRevisionId } == true
}

class EditorViewModel(app: Application, private val savedState: SavedStateHandle) : AndroidViewModel(app) {
    private companion object {
        // A destroyed ViewModel cannot own cleanup of unpublished candidate assets.
        val candidateCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
    private val _state = MutableStateFlow(EditorState())
    internal val state = _state.asStateFlow()
    private var candidateStrokes = emptyList<BrushStroke>()
    private var data: ScanData? = null
    private var draft: EditDraftRow?
        get() = _state.value.draft
        set(value) { _state.value = _state.value.copy(draft = value) }
    internal var brushPresentation: BrushPresentation? = null
        private set
    @Volatile internal var beforePreview: suspend (EditorPreviewStage) -> Unit = {}
    private var sessionId: String? = null
    private val undo = ArrayDeque<String>()
    private val redo = ArrayDeque<String>()
    private var openJob: Job? = null
    private var geometryJob: Job? = null
    private var brushOpenJob: Job? = null
    private var previewJob: Job? = null
    private var restorationJob: Job? = null
    private var candidatePreviewJob: Job? = null
    private val candidatePreviews = PreviewRequests()
    private var modelsObserverJob: Job? = null
    private var prefsObserverJob: Job? = null
    private var stableBitmap: Bitmap? = null
    private val editorPreviews = PreviewRequests()
    private val geometryPreviews = PreviewRequests()
    private data class AdjustmentCheckpoint(val revision: String, val undo: List<String>, val redo: List<String>)
    private var adjustmentCheckpoint: AdjustmentCheckpoint? = null

    /** Single session-owned route; do not infer full-screen navigation from transient composition. */
    private fun saveAutoChoice(session: String?, choice: Boolean?) {
        savedState["autoAiSession"] = session.takeIf { choice != null }
        savedState["autoBinarizationChoice"] = choice
    }

    fun setPanel(panel: EditorPanel) {
        val current = _state.value
        if (current.closed) return
        if (panel == EditorPanel.REGION_RESTORE) {
            val allowed = if (current.candidate != null) {
                !current.busy && !current.candidatePreviewUpdating && !current.candidatePreviewFailed
            } else !current.busy && hasAlignedRestoration(current.snapshot)
            if (!allowed) return
            saveAutoChoice(sessionId, null)
            _state.value = current.copy(workspace = current.workspace.openPanel(panel), autoBinarizationChoice = null)
            return
        }
        if (panel != EditorPanel.MAIN && (current.busy || current.snapshot == null || current.bitmap == null)) return
        if (panel != EditorPanel.AI) saveAutoChoice(sessionId, null)
        _state.value = current.copy(workspace = current.workspace.openPanel(panel),
            autoBinarizationChoice = current.autoBinarizationChoice.takeIf { panel == EditorPanel.AI })
    }

    fun hasAlignedRestoration(snapshot: RenderSnapshot?): Boolean =
        snapshot?.restoration?.let { it.aligned && it.geometryId == snapshot.geometry.id } == true

    fun beginAdjustmentPanel() {
        val active = draft ?: return
        adjustmentCheckpoint = AdjustmentCheckpoint(active.workingRevisionId, undo.toList(), redo.toList())
    }

    fun endAdjustmentPanel() {
        cancelPreview()
        adjustmentCheckpoint = null
        _state.value = _state.value.copy(bitmap = stableBitmap, transientPreview = false)
    }

    fun cancelAdjustmentPanel() {
        val checkpoint = adjustmentCheckpoint ?: return
        adjustmentCheckpoint = null
        operation { source, active ->
            if (active.workingRevisionId != checkpoint.revision) {
                draft = source.documents.selectDraftRevision(active, checkpoint.revision)
                undo.clear(); undo.addAll(checkpoint.undo)
                redo.clear(); redo.addAll(checkpoint.redo)
                refresh()
            } else {
                _state.value = _state.value.copy(bitmap = stableBitmap, transientPreview = false)
            }
        }
    }

    suspend fun renderNative(snapshot: RenderSnapshot): Bitmap =
        checkNotNull(data).renderer.render(snapshot, RenderSpec(maxEdge = null))

    internal suspend fun prepareGeometryPreview(snapshot: RenderSnapshot, maxEdge: Int): Bitmap {
        beforePreview(EditorPreviewStage.GEOMETRY)
        return checkNotNull(data).renderer.renderSourcePreview(snapshot, maxEdge)
    }

    internal fun openGeometry(anchor: CanvasAnchor) {
        val current = _state.value
        val snapshot = current.snapshot ?: return
        if (current.bitmap == null) return
        val identity = previewIdentity() ?: return
        if (current.busy || current.geometryPreparing || current.workspace != EditorWorkspace.main) return
        val request = geometryPreviews.begin(identity)
        _state.value = current.copy(geometryPreparing = true)
        geometryJob = viewModelScope.launch {
            var pending: Bitmap? = null
            try {
                val start = SystemClock.elapsedRealtime()
                val maxEdge = minOf(2560, maxOf(snapshot.sourceWidth, snapshot.sourceHeight))
                val bitmap = prepareGeometryPreview(snapshot, maxEdge)
                pending = bitmap
                currentCoroutineContext().ensureActive()
                if (!geometryPreviews.accepts(request, previewIdentity())) return@launch
                val latest = _state.value
                val geometry = GeometrySession(snapshot.geometry, snapshot.sourceWidth, snapshot.sourceHeight, snapshot.sourceGeometry)
                _state.value = latest.copy(
                    workspace = latest.workspace.openPanel(EditorPanel.GEOMETRY),
                    geometryEdit = GeometryEdit(snapshot, bitmap, geometry, anchor)
                )
                pending = null
                Log.d("GeometryScreen", "S06 preview prepared: ${bitmap.width}×${bitmap.height}, ${SystemClock.elapsedRealtime() - start}ms")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("GeometryScreen", "Unable to prepare geometry preview", e)
                if (geometryPreviews.accepts(request, previewIdentity())) {
                    val latest = _state.value
                    _state.value = latest.copy(error = true, errorMessage = null, errorNonce = latest.errorNonce + 1)
                }
            } finally {
                pending?.recycle()
                if (geometryPreviews.accepts(request, previewIdentity())) {
                    _state.value = _state.value.copy(geometryPreparing = false)
                }
            }
        }
    }

    internal fun cancelGeometryPreparation() {
        geometryPreviews.invalidate()
        geometryJob?.cancel()
        geometryJob = null
        _state.value = _state.value.copy(geometryPreparing = false)
    }

    internal fun closeGeometry() {
        val current = _state.value
        if (current.busy) return
        val edit = current.geometryEdit ?: return
        val revision = edit.snapshot.revision.id
        _state.value = current.copy(workspace = EditorWorkspace.main, geometryEdit = null,
            cropReturn = CropReturn(revision, revision, edit.entryAnchor, CropReturnKind.CANCEL))
    }

    internal fun consumeCropReturn(value: CropReturn) {
        if (_state.value.cropReturn == value) _state.value = _state.value.copy(cropReturn = null)
    }

    suspend fun renderFilter(snapshot: RenderSnapshot, filter: PageFilter): Bitmap {
        val a = Adjustment.parse(snapshot.adjustment?.parametersJson).copy(filter = filter)
        return checkNotNull(data).renderer.render(
            snapshot.copy(adjustment = AdjustmentRow("filter-preview", snapshot.page.id, a.json())),
            RenderSpec(maxEdge = 160)
        )
    }

    internal suspend fun hasReadableBrushReference(snapshot: RenderSnapshot): Boolean =
        data?.renderer?.hasReadableBrushReference(snapshot) == true

    internal fun openWorkspaceBrush(sliding: Boolean = false, stillAllowed: () -> Boolean = { true }) {
        val requested = previewIdentity() ?: return
        val current = _state.value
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
        brushOpenJob = viewModelScope.launch {
            if (hasReadableBrushReference(input) && previewIdentity() == requested && stillAllowed() &&
                _state.value.workspace == current.workspace) openBrush(sliding)
        }
    }

    private fun openBrush(sliding: Boolean) {
        val current = _state.value
        val snap = current.snapshot ?: return
        val active = draft ?: return
        val candidate = current.candidate
        if (current.busy || current.closed || current.candidatePreviewUpdating || current.candidatePreviewFailed) return
        val input = if (candidate == null) snap else snap.copy(
            restoration = candidate.row,
            mask = BrushStrokes.mask(candidate.row.geometryId, current.candidateMaskRegions, candidateStrokes)
        )
        if (!input.hasAlignedBrushResult()) return
        val workspace = current.workspace.openBrush()
        if (workspace.mode != WorkspaceMode.BRUSH || current.brushSession != null) return
        saveAutoChoice(sessionId, null)
        _state.value = current.copy(
            workspace = workspace,
            brushSession = BrushSession(input, active, candidate?.row?.id, sliding),
            autoBinarizationChoice = null
        )
    }

    internal fun addBrushStroke(stroke: BrushStroke) {
        val current = _state.value
        if (current.busy) return
        val session = current.brushSession ?: return
        _state.value = current.copy(brushSession = session.copy(added = session.added + stroke, undone = emptyList()))
    }

    internal fun undoBrushStroke() {
        val current = _state.value
        if (current.busy) return
        val session = current.brushSession ?: return
        val stroke = session.added.lastOrNull() ?: return
        _state.value = current.copy(brushSession = session.copy(
            added = session.added.dropLast(1), undone = session.undone + stroke
        ))
    }

    internal fun redoBrushStroke() {
        val current = _state.value
        if (current.busy) return
        val session = current.brushSession ?: return
        val stroke = session.undone.lastOrNull() ?: return
        _state.value = current.copy(brushSession = session.copy(
            added = session.added + stroke, undone = session.undone.dropLast(1)
        ))
    }

    internal fun closeBrush() {
        if (!_state.value.busy) closeBrush(applied = false)
    }

    private fun closeBrush(applied: Boolean) {
        val current = _state.value
        brushPresentation = null
        _state.value = current.copy(workspace = current.workspace.closeBrush(applied), brushSession = null)
    }

    internal fun attachBrushPresentation(presentation: BrushPresentation) {
        if (_state.value.brushSession?.key === presentation.sessionKey) brushPresentation = presentation
    }

    internal fun detachBrushPresentation(presentation: BrushPresentation) {
        if (brushPresentation === presentation) brushPresentation = null
    }

    internal fun canApplyBrush(presentation: BrushPresentation): Boolean {
        val current = _state.value
        val session = current.brushSession ?: return false
        return brushPresentation === presentation && session.key === presentation.sessionKey &&
            current.workspace.mode == WorkspaceMode.BRUSH && !current.busy && !current.closed &&
            !current.previewFailed && !current.candidatePreviewUpdating && !current.candidatePreviewFailed &&
            current.snapshot?.revision?.id == session.snapshot.revision.id && current.draft == session.draft &&
            current.candidate?.row?.id == session.candidateId && session.added.isNotEmpty() &&
            presentation.showsCompletedStrokes(session.added)
    }

    internal fun applyBrush(presentation: BrushPresentation): Boolean {
        if (!canApplyBrush(presentation)) return false
        val current = _state.value
        val session = checkNotNull(current.brushSession)
        val row = checkNotNull(session.snapshot.restoration)
        val strokes = BrushStrokes.parse(session.snapshot.mask?.strokesJson) + session.added
        if (session.candidateId != null) {
            updateCandidateEdits(current.candidateMaskRegions, strokes, returnFromBrush = true)
            return true
        }
        operation { source, active ->
            if (active != session.draft) throw EditConflictException()
            val regions = MaskRegions.parse(session.snapshot.mask?.regionsJson)
            val mask = BrushStrokes.mask(row.geometryId, regions, strokes)
            draft = source.documents.saveMaskChange(active, mask, expectedRestorationId = row.id)
            closeBrush(applied = true)
            undo.addLast(active.workingRevisionId)
            redo.clear()
            refresh()
        }
        return true
    }

    internal suspend fun prepareBrushPreview(snapshot: RenderSnapshot, maxEdge: Int?): PageRenderer.BrushPreview {
        beforePreview(if (maxEdge == null) EditorPreviewStage.BRUSH_HIGH else EditorPreviewStage.BRUSH_LOW)
        return checkNotNull(data).renderer.prepareBrushPreview(snapshot, maxEdge)
    }

    internal suspend fun renderBrushPatch(
        preview: PageRenderer.BrushPreview,
        strokes: List<BrushStroke>,
        area: android.graphics.Rect
    ) = checkNotNull(data).renderer.brushPreviewPatch(preview, strokes, area)

    internal suspend fun renderBrushOriginal(snapshot: RenderSnapshot, maxEdge: Int?): Bitmap =
        checkNotNull(data).renderer.render(snapshot.copy(restoration = null, mask = null, adjustment = null),
            RenderSpec(maxEdge = maxEdge))

    internal fun strokesForRegionScreen(snapshot: RenderSnapshot, restoration: RestorationRow): List<BrushStroke> =
        if (_state.value.candidate?.row?.id == restoration.id) candidateStrokes
        else BrushStrokes.parse(snapshot.mask?.strokesJson)

    suspend fun renderComparison(
        snapshot: RenderSnapshot,
        candidate: RestorationCandidate,
        regions: List<MaskRect> = emptyList()
    ): Pair<Bitmap, Bitmap> {
        val baseline = snapshot.copy(restoration = null, mask = null)
        val maskRow = BrushStrokes.mask(candidate.row.geometryId, regions, candidateStrokes, id = "compare-mask-preview")
        val before = renderNative(baseline.copy(adjustment = null))
        try {
            return before to renderNative(baseline.copy(restoration = candidate.row, mask = maskRow))
        } catch (e: Throwable) {
            before.recycle()
            throw e
        }
    }

    suspend fun renderMaskPreview(
        snapshot: RenderSnapshot,
        restoration: RestorationRow,
        regions: List<MaskRect>,
        maxEdge: Int = 1440
    ): Bitmap {
        val strokes = strokesForRegionScreen(snapshot, restoration)
        val maskRow = BrushStrokes.mask(restoration.geometryId, regions, strokes, id = "region-mask-preview")
        return checkNotNull(data).renderer.render(
            snapshot.copy(restoration = restoration, mask = maskRow),
            RenderSpec(maxEdge = maxEdge)
        )
    }

    private fun cancelPreview() {
        editorPreviews.invalidate()
        previewJob?.cancel()
        previewJob = null
    }

    private fun previewIdentity(): PreviewIdentity? {
        val current = _state.value
        val snapshot = current.snapshot ?: return null
        return PreviewIdentity(sessionId, snapshot.page.id, snapshot.geometry.id, snapshot.revision.id, current.candidate?.row?.id)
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
        if (sessionId == session || _state.value.restorationRunning) return
        openJob?.cancel()
        brushOpenJob?.cancel()
        cancelGeometryPreparation()
        releaseCandidate(_state.value)
        candidateStrokes = emptyList()
        sessionId = session
        cancelPreview()
        stopObservers()
        stableBitmap = null
        brushPresentation = null
        adjustmentCheckpoint = null
        undo.clear()
        redo.clear()
        val restoredChoice = savedState.get<Boolean>("autoBinarizationChoice")
            .takeIf { savedState.get<String>("autoAiSession") == session }
        val automaticChoice = restoredChoice ?: initialAutoBinarization
        saveAutoChoice(session, automaticChoice)
        _state.value = EditorState()
        openJob = viewModelScope.launch {
            try {
                val source = ScanData.get(getApplication())
                currentCoroutineContext().ensureActive()
                data = source
                _state.value = _state.value.copy(aiParams = source.aiPreferences.current)
                startAiObservers(source)
                val working = source.documents.beginDraft(id)
                currentCoroutineContext().ensureActive()
                if (sessionId != session) return@launch
                draft = working
                if (working.workingRevisionId != working.baseRevisionId) undo.addLast(working.baseRevisionId)
                _state.value = _state.value.copy(recovered = undo.isNotEmpty())
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (sessionId == session) {
                    _state.value = _state.value.copy(error = true, errorMessage = null, errorNonce = _state.value.errorNonce + 1)
                }
            } finally {
                if (sessionId == session) {
                    val current = _state.value
                    val autoReady = automaticChoice != null && !current.error &&
                        current.snapshot != null && current.bitmap != null
                    if (!autoReady) saveAutoChoice(session, null)
                    _state.value = current.copy(
                        busy = false,
                        workspace = if (autoReady) EditorWorkspace.main.openPanel(EditorPanel.AI) else current.workspace,
                        initialHandwritingHandledSession = session.takeIf { initialAutoBinarization != null },
                        autoBinarizationChoice = automaticChoice.takeIf { autoReady }
                    )
                }
            }
        }
    }

    private fun startAiObservers(source: ScanData) {
        modelsObserverJob?.cancel()
        modelsObserverJob = viewModelScope.launch {
            source.models.observeModels().collect { models ->
                val defaultModel = models.firstOrNull { it.isDefault } ?: models.firstOrNull()
                _state.value = _state.value.copy(
                    defaultModel = defaultModel,
                    installedModelCount = models.size
                )
            }
        }
        prefsObserverJob?.cancel()
        prefsObserverJob = viewModelScope.launch {
            source.aiPreferences.state.collect { params ->
                _state.value = _state.value.copy(aiParams = params)
            }
        }
    }

    private suspend fun refresh() {
        val source = checkNotNull(data)
        val active = checkNotNull(draft)
        val session = sessionId
        _state.value = _state.value.copy(
            canUndo = undo.isNotEmpty(),
            canRedo = redo.isNotEmpty()
        )
        try {
            val documentId = _state.value.snapshot?.page?.documentId ?: source.documents.pageDocumentId(active.pageId)
            val pages = source.documents.observePages(documentId).first().map { it.id }
            currentCoroutineContext().ensureActive()
            if (session != sessionId || active != draft) return
            _state.value = _state.value.copy(pageIds = pages)

            beforePreview(EditorPreviewStage.SNAPSHOT)
            val snapshot = source.documents.renderSnapshot(active.pageId, active.workingRevisionId)
            currentCoroutineContext().ensureActive()
            if (session != sessionId || active != draft) return
            val previous = stableBitmap.takeIf {
                _state.value.snapshot?.geometry?.hasEquivalentCropGeometry(snapshot.geometry) == true
            }
            _state.value = _state.value.copy(snapshot = snapshot, bitmap = previous, transientPreview = false)

            beforePreview(EditorPreviewStage.BITMAP)
            val rendered = try {
                source.renderer.render(snapshot, RenderSpec(maxEdge = 1440))
            } catch (failure: OutOfMemoryError) {
                throw IllegalStateException("Unable to allocate editor preview", failure)
            }
            if (session != sessionId || active != draft || !currentCoroutineContext().isActive) {
                rendered.recycle()
                currentCoroutineContext().ensureActive()
                return
            }
            stableBitmap = rendered
            _state.value = _state.value.copy(bitmap = rendered, previewFailed = false, error = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (session == sessionId && active == draft) {
                stableBitmap = null
                val current = _state.value
                _state.value = current.copy(
                    snapshot = current.snapshot?.takeIf { it.revision.id == active.workingRevisionId },
                    bitmap = null,
                    transientPreview = false,
                    previewFailed = true
                )
            }
            throw e
        }
    }

    private fun operation(candidateId: String? = null, action: suspend (ScanData, EditDraftRow) -> Unit) {
        val source = data ?: return
        val active = draft ?: return
        val session = sessionId
        if (_state.value.busy || _state.value.closed || _state.value.candidate?.row?.id != candidateId) return
        cancelPreview()
        _state.value = _state.value.copy(
            busy = true, error = false, errorMessage = null, bitmap = stableBitmap,
            transientPreview = false, transactionResult = null
        )
        viewModelScope.launch {
            try {
                action(source, active)
                if (session == sessionId) _state.value = _state.value.copy(
                    transactionResult = EditorTransactionResult.afterOperation(draft != active, failed = false)
                )
            } catch (e: CancellationException) {
                throw e
            } catch (failure: Exception) {
                if (session == sessionId) {
                    val latest = _state.value
                    val changedDraft = draft != active
                    val committed = changedDraft && failure !is EditConflictException
                    _state.value = latest.copy(
                        error = true,
                        errorMessage = null,
                        errorNonce = latest.errorNonce + 1,
                        transactionResult = EditorTransactionResult.afterOperation(committed, failed = true)
                    )
                }
            } finally {
                if (session == sessionId) _state.value = _state.value.copy(busy = false)
            }
        }
    }

    private suspend fun persistGeometry(source: ScanData, active: EditDraftRow, changed: GeometryRow): EditDraftRow? {
        val original = checkNotNull(_state.value.snapshot).geometry
        if (changed.hasEquivalentCropGeometry(original)) return null
        val next = source.documents.saveEditorChange(active, changed, null)
        if (next.workingRevisionId == active.workingRevisionId) return null
        draft = next
        undo.addLast(active.workingRevisionId)
        redo.clear()
        return next
    }

    fun geometry(transform: (GeometryRow) -> GeometryRow) = operation { source, active ->
        val original = checkNotNull(_state.value.snapshot).geometry
        if (persistGeometry(source, active, transform(original)) != null) refresh()
    }

    internal fun applyWorkspaceGeometry(edit: GeometryEdit, changed: GeometryRow) {
        if (_state.value.geometryEdit !== edit) return
        if (changed.hasEquivalentCropGeometry(edit.snapshot.geometry)) {
            closeGeometry()
            return
        }
        operation { source, active ->
            val next = persistGeometry(source, active, changed)
            try {
                if (next != null) refresh()
            } finally {
                val cropReturn = next?.takeIf {
                    _state.value.bitmap != null && _state.value.snapshot?.revision?.id == it.workingRevisionId
                }?.let {
                    CropReturn(edit.snapshot.revision.id, it.workingRevisionId,
                        cropReturnAnchor(edit.snapshot.geometry, changed, edit.entryAnchor), CropReturnKind.APPLY)
                }
                _state.value = _state.value.copy(
                    workspace = EditorWorkspace.main, geometryEdit = null, cropReturn = cropReturn
                )
            }
        }
    }

    internal fun retryWorkspacePreview() {
        val current = _state.value
        if (current.busy || current.closed || !current.previewFailed || current.draft == null) return
        val session = sessionId
        _state.value = current.copy(busy = true)
        viewModelScope.launch {
            try {
                refresh()
                if (sessionId == session && current.transactionResult == EditorTransactionResult.COMMITTED_PREVIEW_FAILED) {
                    _state.value = _state.value.copy(transactionResult = EditorTransactionResult.COMMITTED)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (sessionId == session) {
                    val latest = _state.value
                    _state.value = latest.copy(error = true, errorMessage = null, errorNonce = latest.errorNonce + 1)
                }
            } finally {
                if (sessionId == session) _state.value = _state.value.copy(busy = false)
            }
        }
    }

    /** Latest-only transient preview, never writes Room revisions. */
    fun previewAdjustment(value: Adjustment) {
        val source = data ?: return
        val snapshot = _state.value.snapshot ?: return
        val identity = previewIdentity() ?: return
        if (_state.value.busy || _state.value.closed || _state.value.candidate != null) return
        cancelPreview()
        if (Adjustment.parse(snapshot.adjustment?.parametersJson) == value) {
            _state.value = _state.value.copy(bitmap = stableBitmap, transientPreview = false)
            return
        }
        val request = editorPreviews.begin(identity)
        previewJob = viewModelScope.launch {
            try {
                delay(80)
                val transient = snapshot.copy(adjustment = AdjustmentRow("preview", snapshot.page.id, value.json()))
                val bitmap = source.renderer.render(transient, RenderSpec(maxEdge = 720))
                if (editorPreviews.accepts(request, previewIdentity()) && !_state.value.busy &&
                    currentCoroutineContext().isActive) {
                    _state.value = _state.value.copy(bitmap = bitmap, transientPreview = true)
                } else {
                    bitmap.recycle()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (editorPreviews.accepts(request, previewIdentity())) {
                    _state.value = _state.value.copy(bitmap = stableBitmap, transientPreview = false)
                }
            }
        }
    }

    fun adjustment(value: Adjustment) = operation { source, active ->
        if (Adjustment.parse(checkNotNull(_state.value.snapshot).adjustment?.parametersJson) != value) {
            draft = source.documents.saveEditorChange(
                active,
                null,
                AdjustmentRow(UUID.randomUUID().toString(), active.pageId, value.json())
            )
            undo.addLast(active.workingRevisionId)
            redo.clear()
            refresh()
        }
    }

    val mockAvailable: Boolean get() = DevelopmentRestoration.available

    fun setSheetBinarization(enabled: Boolean) {
        val current = _state.value
        if (current.workspace.overlay != WorkspaceOverlay.HANDWRITING) return
        if (current.autoBinarizationChoice != null) {
            saveAutoChoice(sessionId, enabled)
            _state.value = current.copy(autoBinarizationChoice = enabled)
        } else {
            data?.aiPreferences?.setBinarizationEnabled(enabled)
        }
    }

    fun startLocalAi(overrideParameters: LocalRestorationParameters? = null) {
        val source = data ?: return
        val active = draft ?: return
        val snapshot = _state.value.snapshot ?: return
        val model = _state.value.defaultModel ?: return
        val params = overrideParameters ?: source.aiPreferences.current.copy(
            binarizationEnabled = _state.value.autoBinarizationChoice ?: source.aiPreferences.current.binarizationEnabled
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
        val source = data ?: return
        val active = draft ?: return
        val snapshot = _state.value.snapshot ?: return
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
        val current = _state.value
        val identity = previewIdentity() ?: return
        if (current.busy || current.closed || current.candidate != null ||
            current.workspace.overlay != WorkspaceOverlay.HANDWRITING) return
        cancelPreview()
        saveAutoChoice(sessionId, null)
        _state.value = current.copy(
            busy = true,
            error = false,
            errorMessage = null,
            bitmap = stableBitmap,
            transientPreview = false,
            restorationRunning = true,
            workspace = current.workspace.startProcessing(),
            autoBinarizationChoice = null,
            restorationIsMock = isMock,
            restorationModelName = modelName,
            restorationProgress = RestorationEvent.Preparing
        )
        restorationJob = viewModelScope.launch {
            try {
                val result = process { event ->
                    if (previewIdentity() == identity) _state.value = _state.value.copy(restorationProgress = event)
                }
                if (!currentCoroutineContext().isActive || previewIdentity() != identity) {
                    disposeCandidate(result)
                    currentCoroutineContext().ensureActive()
                    return@launch
                }
                _state.value = _state.value.copy(
                    candidate = result,
                    workspace = _state.value.workspace.showCandidate(result.row.id),
                    candidateMaskRegions = emptyList(),
                    candidatePreviewUpdating = false,
                    candidatePreviewFailed = false
                )
            } catch (e: CancellationException) {
                if (sessionId == identity.session) _state.value = _state.value.copy(
                    cancelledNonce = _state.value.cancelledNonce + 1, cancelledIsMock = isMock
                )
                throw e
            } catch (e: Exception) {
                if (sessionId == identity.session) _state.value = _state.value.copy(
                    error = true,
                    errorMessage = e.message?.takeIf { !isMock && it.isNotBlank() },
                    errorNonce = _state.value.errorNonce + 1
                )
            } finally {
                if (sessionId == identity.session) _state.value = _state.value.copy(
                    busy = false,
                    workspace = _state.value.workspace.finishProcessing(),
                    restorationRunning = false,
                    restorationProgress = null,
                    restorationModelName = null
                )
            }
        }
    }

    override fun onCleared() {
        sessionId = null
        openJob?.cancel()
        brushOpenJob?.cancel()
        cancelGeometryPreparation()
        cancelPreview()
        stopObservers()
        restorationJob?.cancel()
        releaseCandidate(_state.value)
        stableBitmap = null
        brushPresentation = null
        undo.clear()
        redo.clear()
        _state.value = EditorState(busy = false, closed = true)
        super.onCleared()
    }

    fun cancelRestoration() {
        if (_state.value.restorationRunning) restorationJob?.cancel()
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
        else data?.localEngine?.let { engine ->
            candidateCleanupScope.launch {
                engine.discardCandidateAssets(candidate.row.outputAssetId, candidate.row.binaryReferenceAssetId)
            }
        }
    }

    fun rejectCandidate(reprocess: Boolean) {
        val current = _state.value
        val candidate = current.candidate ?: return
        if (current.busy || current.workspace.mode != WorkspaceMode.COMPARE) return
        clearCandidate(current.workspace.rejectCandidate(reprocess && candidate.row.actualBackend != "MOCK"))
    }

    private fun clearCandidate(destination: EditorWorkspace) {
        val current = _state.value
        candidateStrokes = emptyList()
        saveAutoChoice(sessionId, null)
        _state.value = current.copy(
            candidate = null,
            workspace = destination,
            autoBinarizationChoice = null,
            candidateMaskRegions = emptyList(),
            candidatePreviewUpdating = false,
            candidatePreviewFailed = false
        )
        releaseCandidate(current)
    }

    fun updateCandidateMaskRegions(regions: List<MaskRect>) = updateCandidateEdits(regions, candidateStrokes)

    private fun updateCandidateEdits(regions: List<MaskRect>, strokes: List<BrushStroke>, returnFromBrush: Boolean = false) {
        val currentState = _state.value
        val currentCandidate = currentState.candidate ?: return
        val snapshot = currentState.snapshot ?: return
        val source = data ?: return
        val identity = previewIdentity() ?: return
        if (regions == currentState.candidateMaskRegions && strokes == candidateStrokes &&
            !currentState.candidatePreviewUpdating &&
            !currentState.candidatePreviewFailed
        ) {
            return
        }
        candidateStrokes = strokes
        val request = candidatePreviews.begin(identity)
        candidatePreviewJob?.cancel()
        _state.value = currentState.copy(
            workspace = if (returnFromBrush) currentState.workspace.closeBrush(applied = true) else currentState.workspace,
            brushSession = currentState.brushSession.takeUnless { returnFromBrush },
            candidateMaskRegions = regions,
            candidatePreviewUpdating = true,
            candidatePreviewFailed = false
        )
        candidatePreviewJob = viewModelScope.launch {
            var owned: Bitmap? = null
            try {
                val baseline = snapshot.copy(restoration = null, mask = null)
                val maskRow = BrushStrokes.mask(currentCandidate.row.geometryId, regions, strokes, id = "candidate-mask-preview")
                val updatedAfter = source.renderer.render(baseline.copy(restoration = currentCandidate.row, mask = maskRow),
                    RenderSpec(maxEdge = 1024))
                owned = updatedAfter
                currentCoroutineContext().ensureActive()
                val latest = _state.value.candidate
                if (latest != null && candidatePreviews.accepts(request, previewIdentity())) {
                    _state.value = _state.value.copy(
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
                val latest = _state.value.candidate
                if (latest != null && candidatePreviews.accepts(request, previewIdentity())) {
                    _state.value = _state.value.copy(
                        candidatePreviewUpdating = false,
                        candidatePreviewFailed = true
                    )
                }
            } finally { owned?.recycle() }
        }
    }

    fun retryCandidatePreview() {
        val current = _state.value
        if (current.candidate == null || !current.candidatePreviewFailed) return
        updateCandidateMaskRegions(current.candidateMaskRegions)
    }

    fun applyCandidate() {
        val current = _state.value
        val candidate = current.candidate ?: return
        if (current.workspace.mode != WorkspaceMode.COMPARE || current.candidatePreviewUpdating ||
            current.candidatePreviewFailed) return
        val mask = BrushStrokes.mask(candidate.row.geometryId, current.candidateMaskRegions, candidateStrokes)
        operation(candidate.row.id) { source, active ->
            val saved = try {
                if (active != candidate.draft) throw EditConflictException()
                source.restoration.apply(candidate, mask)
            } catch (e: EditConflictException) {
                // The candidate is tied to a draft that can no longer accept this result.
                clearCandidate(EditorWorkspace.main)
                try {
                    val persisted = source.documents.beginDraft(active.pageId)
                    if (persisted != active) {
                        draft = persisted
                        undo.clear()
                        redo.clear()
                        refresh()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (readFailure: Exception) {
                    e.addSuppressed(readFailure)
                }
                throw e
            }
            draft = saved
            undo.addLast(active.workingRevisionId)
            redo.clear()
            try {
                refresh()
            } finally {
                clearCandidate(EditorWorkspace.main)
            }
        }
    }

    fun applyEditorMaskRegions(regions: List<MaskRect>) = operation { source, active ->
        val snapshot = checkNotNull(_state.value.snapshot)
        require(hasAlignedRestoration(snapshot)) { "Region restore requires an aligned restoration" }
        val existing = MaskRegions.parse(snapshot.mask?.regionsJson)
        if (existing == regions) return@operation
        val maskRow = BrushStrokes.mask(snapshot.geometry.id, regions, BrushStrokes.parse(snapshot.mask?.strokesJson))
        draft = source.documents.saveMaskChange(active, maskRow)
        undo.addLast(active.workingRevisionId)
        redo.clear()
        refresh()
    }

    suspend fun loadRevisionHistory(): List<PageRevisionEntry> {
        val source = data ?: return emptyList()
        val snapshot = _state.value.snapshot ?: return emptyList()
        return source.documents.pageRevisionHistory(
            pageId = snapshot.page.id,
            currentRevisionId = snapshot.revision.id,
            currentGeometryId = snapshot.geometry.id
        )
    }

    suspend fun renderHistoryThumbnail(snapshot: RenderSnapshot): Bitmap =
        checkNotNull(data).renderer.render(snapshot, RenderSpec(maxEdge = 180))

    suspend fun renderHistoryPreview(snapshot: RenderSnapshot): Bitmap =
        checkNotNull(data).renderer.render(snapshot, RenderSpec(maxEdge = 1024))

    fun switchToRevision(revisionId: String) = operation { source, active ->
        if (active.workingRevisionId == revisionId) return@operation
        draft = source.documents.selectDraftRevision(active, revisionId)
        undo.addLast(active.workingRevisionId)
        redo.clear()
        refresh()
    }

    suspend fun deleteHistoricalRevision(revisionId: String): Boolean {
        val source = data ?: return false
        val active = draft ?: return false
        return try {
            source.documents.deleteHistoricalRevision(active.pageId, revisionId)
            undo.removeAll { it == revisionId }
            redo.removeAll { it == revisionId }
            _state.value = _state.value.copy(
                canUndo = undo.isNotEmpty(),
                canRedo = redo.isNotEmpty()
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    fun physicalSize(size: MmSize?) = operation { source, active ->
        val next = source.documents.savePhysicalSize(active, size)
        if (next != active) {
            draft = next
            undo.addLast(active.workingRevisionId)
            redo.clear()
            refresh()
        }
    }

    fun undo() = operation { source, active ->
        if (undo.isNotEmpty()) {
            draft = source.documents.selectDraftRevision(active, undo.last())
            undo.removeLast()
            redo.addLast(active.workingRevisionId)
            refresh()
        }
    }

    fun redo() = operation { source, active ->
        if (redo.isNotEmpty()) {
            draft = source.documents.selectDraftRevision(active, redo.last())
            redo.removeLast()
            undo.addLast(active.workingRevisionId)
            refresh()
        }
    }

    fun finish(save: Boolean) = operation { source, active ->
        if (save) source.documents.commitDraft(active.pageId, active.token, active.generation)
        else source.documents.discardDraft(active.pageId, active.token, active.generation)
        stopObservers()
        stableBitmap = null
        undo.clear()
        redo.clear()
        restorationJob = null
        saveAutoChoice(sessionId, null)
        _state.value = EditorState(busy = false, closed = true)
    }
}
