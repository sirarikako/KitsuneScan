package com.kitsunescan.feature.editor

import android.app.Application
import android.graphics.Bitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kitsunescan.core.data.*
import com.kitsunescan.engine.ai.*
import com.kitsunescan.engine.output.MmSize
import com.kitsunescan.engine.renderer.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.UUID

enum class EditorPanel { MAIN, GEOMETRY, ADJUST, FILTER, AI, REGION_RESTORE, HISTORY }

data class EditorState(
    val busy: Boolean = true,
    val snapshot: RenderSnapshot? = null,
    val bitmap: Bitmap? = null,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val dirty: Boolean = false,
    val recovered: Boolean = false,
    val error: Boolean = false,
    val errorMessage: String? = null,
    val errorNonce: Long = 0L,
    val closed: Boolean = false,
    val pageIds: List<String> = emptyList(),
    val panel: EditorPanel = EditorPanel.MAIN,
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
    val candidatePreviewFailed: Boolean = false
)

class EditorViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(EditorState())
    val state = _state.asStateFlow()
    private var data: ScanData? = null
    private var draft: EditDraftRow? = null
    private var sessionId: String? = null
    private val undo = ArrayDeque<String>()
    private val redo = ArrayDeque<String>()
    private var previewJob: Job? = null
    private var restorationJob: Job? = null
    private var candidatePreviewJob: Job? = null
    private var candidatePreviewGeneration = 0L
    private var modelsObserverJob: Job? = null
    private var prefsObserverJob: Job? = null
    private var stableBitmap: Bitmap? = null
    private var previewGeneration = 0L
    private data class AdjustmentCheckpoint(val revision: String, val undo: List<String>, val redo: List<String>)
    private var adjustmentCheckpoint: AdjustmentCheckpoint? = null

    /** Single session-owned route; do not infer full-screen navigation from transient composition. */
    fun setPanel(panel: EditorPanel) {
        val current = _state.value
        if (current.closed) return
        if (panel == EditorPanel.REGION_RESTORE) {
            val allowed = current.candidate != null ||
                (!current.busy && hasAlignedRestoration(current.snapshot))
            if (!allowed) return
            _state.value = current.copy(panel = panel)
            return
        }
        if (panel != EditorPanel.MAIN && (current.busy || current.snapshot == null || current.bitmap == null)) return
        _state.value = current.copy(panel = panel)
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
        _state.value = _state.value.copy(bitmap = stableBitmap)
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
                _state.value = _state.value.copy(bitmap = stableBitmap)
            }
        }
    }

    suspend fun renderNative(snapshot: RenderSnapshot): Bitmap =
        checkNotNull(data).renderer.render(snapshot, RenderSpec(maxEdge = null))

    suspend fun renderGeometry(snapshot: RenderSnapshot, geometry: GeometryRow, maxEdge: Int = 1440): Bitmap =
        checkNotNull(data).renderer.render(
            snapshot.copy(geometry = geometry, restoration = null, mask = null),
            RenderSpec(maxEdge = maxEdge)
        )

    suspend fun renderFilter(snapshot: RenderSnapshot, filter: PageFilter): Bitmap {
        val a = Adjustment.parse(snapshot.adjustment?.parametersJson).copy(filter = filter)
        return checkNotNull(data).renderer.render(
            snapshot.copy(adjustment = AdjustmentRow("filter-preview", snapshot.page.id, a.json())),
            RenderSpec(maxEdge = 160)
        )
    }

    suspend fun renderComparison(
        snapshot: RenderSnapshot,
        candidate: RestorationCandidate,
        regions: List<MaskRect> = emptyList()
    ): Pair<Bitmap, Bitmap> {
        val baseline = snapshot.copy(restoration = null, mask = null)
        val maskRow = MaskRegions.toMaskRowOrNull(candidate.row.geometryId, regions, id = "compare-mask-preview")
        val before = renderNative(baseline)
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
        val maskRow = MaskRegions.toMaskRowOrNull(restoration.geometryId, regions, id = "region-mask-preview")
        return checkNotNull(data).renderer.render(
            snapshot.copy(restoration = restoration, mask = maskRow),
            RenderSpec(maxEdge = maxEdge)
        )
    }

    private fun cancelPreview() {
        previewGeneration++
        previewJob?.cancel()
        previewJob = null
    }

    private fun stopObservers() {
        modelsObserverJob?.cancel()
        modelsObserverJob = null
        prefsObserverJob?.cancel()
        prefsObserverJob = null
        candidatePreviewJob?.cancel()
        candidatePreviewJob = null
    }

    fun open(id: String, session: String) {
        if (sessionId == session || _state.value.restorationRunning) return
        sessionId = session
        cancelPreview()
        stopObservers()
        stableBitmap = null
        draft = null
        adjustmentCheckpoint = null
        undo.clear()
        redo.clear()
        _state.value = EditorState()
        viewModelScope.launch {
            try {
                val source = ScanData.get(getApplication())
                data = source
                startAiObservers(source)
                val working = source.documents.beginDraft(id)
                draft = working
                if (working.workingRevisionId != working.baseRevisionId) undo.addLast(working.baseRevisionId)
                _state.value = _state.value.copy(recovered = undo.isNotEmpty())
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.value = _state.value.copy(error = true, errorMessage = null, errorNonce = _state.value.errorNonce + 1)
            } finally {
                _state.value = _state.value.copy(busy = false)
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
        val snapshot = source.documents.renderSnapshot(active.pageId, active.workingRevisionId)
        val pages = source.documents.observePages(snapshot.page.documentId).first().map { it.id }
        _state.value = _state.value.copy(
            snapshot = snapshot,
            bitmap = null,
            pageIds = pages,
            dirty = active.workingRevisionId != active.baseRevisionId,
            canUndo = undo.isNotEmpty(),
            canRedo = redo.isNotEmpty(),
            error = false
        )
        stableBitmap = null
        stableBitmap = source.renderer.render(snapshot, RenderSpec(maxEdge = 1440))
        _state.value = _state.value.copy(bitmap = stableBitmap)
    }

    private fun operation(action: suspend (ScanData, EditDraftRow) -> Unit) {
        val source = data ?: return
        val active = draft ?: return
        if (_state.value.busy || _state.value.closed || _state.value.candidate != null) return
        cancelPreview()
        _state.value = _state.value.copy(busy = true, error = false, errorMessage = null, bitmap = stableBitmap)
        viewModelScope.launch {
            try {
                action(source, active)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.value = _state.value.copy(
                    error = true,
                    errorMessage = null,
                    errorNonce = _state.value.errorNonce + 1
                )
            } finally {
                _state.value = _state.value.copy(busy = false)
            }
        }
    }

    fun geometry(transform: (GeometryRow) -> GeometryRow) = operation { source, active ->
        val original = checkNotNull(_state.value.snapshot).geometry
        val changed = transform(original)
        if (changed == original) return@operation
        val next = source.documents.saveEditorChange(active, changed, null)
        draft = next
        undo.addLast(active.workingRevisionId)
        redo.clear()
        refresh()
    }

    /** Latest-only transient preview, never writes Room revisions. */
    fun previewAdjustment(value: Adjustment) {
        val source = data ?: return
        val snapshot = _state.value.snapshot ?: return
        if (_state.value.busy || _state.value.closed || _state.value.candidate != null) return
        cancelPreview()
        val generation = previewGeneration
        if (Adjustment.parse(snapshot.adjustment?.parametersJson) == value) {
            _state.value = _state.value.copy(bitmap = stableBitmap)
            return
        }
        previewJob = viewModelScope.launch {
            try {
                delay(80)
                val transient = snapshot.copy(adjustment = AdjustmentRow("preview", snapshot.page.id, value.json()))
                val bitmap = source.renderer.render(transient, RenderSpec(maxEdge = 720))
                if (generation == previewGeneration && !_state.value.busy) {
                    _state.value = _state.value.copy(bitmap = bitmap)
                } else {
                    bitmap.recycle()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (generation == previewGeneration) _state.value = _state.value.copy(bitmap = stableBitmap)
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

    fun startLocalAi() {
        if (_state.value.busy || _state.value.closed || _state.value.candidate != null || _state.value.restorationRunning) return
        val source = data ?: return
        val active = draft ?: return
        val snapshot = _state.value.snapshot ?: return
        val model = _state.value.defaultModel ?: return
        val params = source.aiPreferences.current
        cancelPreview()
        _state.value = _state.value.copy(
            busy = true,
            error = false,
            errorMessage = null,
            bitmap = stableBitmap,
            restorationRunning = true,
            restorationIsMock = false,
            restorationModelName = model.displayName,
            restorationProgress = RestorationEvent.Preparing
        )
        restorationJob = viewModelScope.launch {
            try {
                val candidate = source.restoration.process(
                    draft = active,
                    snapshot = snapshot,
                    model = ModelReference(model.id, model.version, model.sha256),
                    config = params.toRestorationConfig(),
                    engine = source.localEngine
                ) { event ->
                    _state.value = _state.value.copy(restorationProgress = event)
                }
                _state.value = _state.value.copy(
                    candidate = candidate,
                    candidateMaskRegions = emptyList(),
                    candidatePreviewUpdating = false,
                    candidatePreviewFailed = false
                )
            } catch (e: CancellationException) {
                _state.value = _state.value.copy(
                    cancelledNonce = _state.value.cancelledNonce + 1,
                    cancelledIsMock = false
                )
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    error = true,
                    errorMessage = e.message?.takeIf { it.isNotBlank() },
                    errorNonce = _state.value.errorNonce + 1
                )
            } finally {
                _state.value = _state.value.copy(
                    busy = false,
                    restorationRunning = false,
                    restorationProgress = null,
                    restorationModelName = null
                )
            }
        }
    }

    fun startMock(fail: Boolean = false) {
        if (!mockAvailable || _state.value.busy || _state.value.closed || _state.value.candidate != null || _state.value.restorationRunning) return
        val source = data ?: return
        val active = draft ?: return
        val snapshot = _state.value.snapshot ?: return
        cancelPreview()
        _state.value = _state.value.copy(
            busy = true,
            error = false,
            errorMessage = null,
            bitmap = stableBitmap,
            restorationRunning = true,
            restorationIsMock = true,
            restorationModelName = null,
            restorationProgress = RestorationEvent.Preparing
        )
        restorationJob = viewModelScope.launch {
            try {
                val engine = DevelopmentRestoration.create(getApplication(), source, snapshot, fail)
                val candidate = source.restoration.process(
                    active,
                    snapshot,
                    ModelReference("debug-mock", "1", "not-a-model"),
                    RestorationConfig("MOCK", "{}"),
                    engine
                ) { event ->
                    _state.value = _state.value.copy(restorationProgress = event)
                }
                _state.value = _state.value.copy(
                    candidate = candidate,
                    candidateMaskRegions = emptyList(),
                    candidatePreviewUpdating = false,
                    candidatePreviewFailed = false
                )
            } catch (e: CancellationException) {
                _state.value = _state.value.copy(
                    cancelledNonce = _state.value.cancelledNonce + 1,
                    cancelledIsMock = true
                )
                throw e
            } catch (_: Exception) {
                _state.value = _state.value.copy(
                    error = true,
                    errorMessage = null,
                    errorNonce = _state.value.errorNonce + 1
                )
            } finally {
                _state.value = _state.value.copy(
                    busy = false,
                    restorationRunning = false,
                    restorationProgress = null,
                    restorationModelName = null
                )
            }
        }
    }

    override fun onCleared() {
        cancelPreview()
        stopObservers()
        restorationJob?.cancel()
        stableBitmap = null
        draft = null
        undo.clear()
        redo.clear()
        _state.value = EditorState(busy = false, closed = true)
        super.onCleared()
    }

    fun cancelRestoration() {
        if (_state.value.restorationRunning) restorationJob?.cancel()
    }

    fun rejectCandidate() {
        if (_state.value.busy) return
        candidatePreviewGeneration++
        candidatePreviewJob?.cancel()
        candidatePreviewJob = null
        _state.value = _state.value.copy(
            candidate = null,
            candidateMaskRegions = emptyList(),
            candidatePreviewUpdating = false,
            candidatePreviewFailed = false
        )
    }

    fun updateCandidateMaskRegions(regions: List<MaskRect>) {
        val currentState = _state.value
        val currentCandidate = currentState.candidate ?: return
        val snapshot = currentState.snapshot ?: return
        val source = data ?: return
        if (regions == currentState.candidateMaskRegions &&
            !currentState.candidatePreviewUpdating &&
            !currentState.candidatePreviewFailed
        ) {
            return
        }
        val generation = ++candidatePreviewGeneration
        candidatePreviewJob?.cancel()
        _state.value = currentState.copy(
            candidateMaskRegions = regions,
            candidatePreviewUpdating = true,
            candidatePreviewFailed = false
        )
        val candidateId = currentCandidate.row.id
        candidatePreviewJob = viewModelScope.launch {
            try {
                val baseline = snapshot.copy(restoration = null, mask = null)
                val maskRow = MaskRegions.toMaskRowOrNull(currentCandidate.row.geometryId, regions, id = "candidate-mask-preview")
                val updatedAfter = source.renderer.render(
                    baseline.copy(restoration = currentCandidate.row, mask = maskRow),
                    RenderSpec(maxEdge = 1024)
                )
                val latest = _state.value.candidate
                if (generation == candidatePreviewGeneration && latest != null && latest.row.id == candidateId) {
                    _state.value = _state.value.copy(
                        candidate = latest.copy(after = updatedAfter),
                        candidatePreviewUpdating = false,
                        candidatePreviewFailed = false
                    )
                } else {
                    updatedAfter.recycle()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                val latest = _state.value.candidate
                if (generation == candidatePreviewGeneration && latest != null && latest.row.id == candidateId) {
                    _state.value = _state.value.copy(
                        candidatePreviewUpdating = false,
                        candidatePreviewFailed = true
                    )
                }
            }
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
        val regions = current.candidateMaskRegions
        if (current.busy || current.closed || current.candidatePreviewUpdating || current.candidatePreviewFailed) return
        candidatePreviewGeneration++
        candidatePreviewJob?.cancel()
        candidatePreviewJob = null
        _state.value = current.copy(
            candidate = null,
            candidateMaskRegions = emptyList(),
            candidatePreviewUpdating = false,
            candidatePreviewFailed = false,
            panel = EditorPanel.MAIN
        )
        operation { source, active ->
            if (active != candidate.draft) throw EditConflictException()
            val maskRow = MaskRegions.toMaskRowOrNull(candidate.row.geometryId, regions)
            draft = source.restoration.apply(candidate, maskRow)
            undo.addLast(active.workingRevisionId)
            redo.clear()
            refresh()
        }
    }

    fun applyEditorMaskRegions(regions: List<MaskRect>) = operation { source, active ->
        val snapshot = checkNotNull(_state.value.snapshot)
        require(hasAlignedRestoration(snapshot)) { "Region restore requires an aligned restoration" }
        val existing = MaskRegions.parse(snapshot.mask?.regionsJson)
        if (existing == regions) return@operation
        val maskRow = MaskRegions.toMaskRowOrNull(snapshot.geometry.id, regions)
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
        draft = null
        stableBitmap = null
        undo.clear()
        redo.clear()
        restorationJob = null
        _state.value = EditorState(busy = false, closed = true)
    }
}
