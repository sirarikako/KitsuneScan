package com.kitsunescan.feature.editor

import android.app.Application
import android.graphics.Bitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kitsunescan.core.data.*
import com.kitsunescan.engine.renderer.*
import com.kitsunescan.engine.ai.*
import com.kitsunescan.engine.output.MmSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.UUID

enum class EditorPanel { MAIN, GEOMETRY, ADJUST, FILTER, MOCK }

data class EditorState(
    val busy:Boolean=true, val snapshot:RenderSnapshot?=null, val bitmap:Bitmap?=null,
    val canUndo:Boolean=false, val canRedo:Boolean=false, val dirty:Boolean=false,
    val recovered:Boolean=false, val error:Boolean=false, val closed:Boolean=false,
    val pageIds:List<String> = emptyList(),
    val panel: EditorPanel = EditorPanel.MAIN,
    val mockProgress:RestorationEvent?=null, val mockRunning:Boolean=false,
    val mockCancelled:Boolean=false, val candidate:RestorationCandidate?=null
)

class EditorViewModel(app:Application):AndroidViewModel(app) {
    private val _state=MutableStateFlow(EditorState())
    val state=_state.asStateFlow()
    private var data:ScanData?=null
    private var draft:EditDraftRow?=null
    private var sessionId:String?=null
    private val undo=ArrayDeque<String>()
    private val redo=ArrayDeque<String>()
    private var previewJob:Job?=null
    private var mockJob:Job?=null
    private var stableBitmap:Bitmap?=null
    private var previewGeneration=0L
    private data class AdjustmentCheckpoint(val revision: String, val undo: List<String>, val redo: List<String>)
    private var adjustmentCheckpoint: AdjustmentCheckpoint? = null

    /** Single session-owned route; do not infer full-screen navigation from transient composition. */
    fun setPanel(panel: EditorPanel) {
        val current = _state.value
        if (panel != EditorPanel.MAIN && (current.busy || current.closed || current.snapshot == null || current.bitmap == null)) {
            android.util.Log.w("EditorRoute", "Rejected route $panel: busy=${current.busy}, closed=${current.closed}, snapshot=${current.snapshot != null}, preview=${current.bitmap != null}")
            return
        }
        android.util.Log.d("EditorRoute", "Accepted route ${current.panel} -> $panel")
        _state.value = current.copy(panel = panel)
    }

    fun beginAdjustmentPanel() {
        val active = draft ?: return
        adjustmentCheckpoint = AdjustmentCheckpoint(active.workingRevisionId, undo.toList(), redo.toList())
    }
    fun endAdjustmentPanel() { cancelPreview(); adjustmentCheckpoint = null; _state.value = _state.value.copy(bitmap = stableBitmap) }
    fun cancelAdjustmentPanel() {
        val checkpoint = adjustmentCheckpoint ?: return
        adjustmentCheckpoint = null
        operation { source, active ->
            if (active.workingRevisionId != checkpoint.revision) {
                draft = source.documents.selectDraftRevision(active, checkpoint.revision)
                undo.clear(); undo.addAll(checkpoint.undo)
                redo.clear(); redo.addAll(checkpoint.redo)
                refresh()
            } else _state.value = _state.value.copy(bitmap = stableBitmap)
        }
    }
    suspend fun renderNative(snapshot: RenderSnapshot): Bitmap =
        checkNotNull(data).renderer.render(snapshot, RenderSpec(maxEdge = null))

    suspend fun renderGeometry(snapshot: RenderSnapshot, geometry: GeometryRow, maxEdge: Int = 1440): Bitmap =
        checkNotNull(data).renderer.render(snapshot.copy(geometry = geometry, restoration = null, mask = null),
            RenderSpec(maxEdge = maxEdge))

    suspend fun renderFilter(snapshot: RenderSnapshot, filter: PageFilter): Bitmap {
        val a = Adjustment.parse(snapshot.adjustment?.parametersJson).copy(filter = filter)
        return checkNotNull(data).renderer.render(snapshot.copy(adjustment = AdjustmentRow("filter-preview", snapshot.page.id, a.json())),
            RenderSpec(maxEdge = 160))
    }

    suspend fun renderComparison(snapshot: RenderSnapshot, candidate: RestorationCandidate): Pair<Bitmap, Bitmap> {
        val baseline = snapshot.copy(restoration = null, mask = null)
        val before = renderNative(baseline)
        try { return before to renderNative(baseline.copy(restoration = candidate.row)) }
        catch (e: Throwable) { before.recycle(); throw e }
    }

    private fun cancelPreview() {
        previewGeneration++
        previewJob?.cancel()
        previewJob=null
    }

    fun open(id:String,session:String) {
        if(sessionId==session || _state.value.mockRunning) return
        sessionId=session
        cancelPreview(); stableBitmap=null; draft=null; adjustmentCheckpoint=null
        undo.clear(); redo.clear()
        _state.value=EditorState()
        viewModelScope.launch {
            try {
                val source=ScanData.get(getApplication())
                data=source
                val working=source.documents.beginDraft(id)
                draft=working
                if(working.workingRevisionId!=working.baseRevisionId) undo.addLast(working.baseRevisionId)
                _state.value=_state.value.copy(recovered=undo.isNotEmpty())
                refresh()
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { _state.value=_state.value.copy(error=true) }
            finally { _state.value=_state.value.copy(busy=false) }
        }
    }

    private suspend fun refresh() {
        val source=checkNotNull(data); val active=checkNotNull(draft)
        val snapshot=source.documents.renderSnapshot(active.pageId,active.workingRevisionId)
        val pages=source.documents.observePages(snapshot.page.documentId).first().map { it.id }
        _state.value=_state.value.copy(snapshot=snapshot,bitmap=null,pageIds=pages,dirty=active.workingRevisionId!=active.baseRevisionId,
            canUndo=undo.isNotEmpty(),canRedo=redo.isNotEmpty(),error=false)
        stableBitmap=null
        stableBitmap=source.renderer.render(snapshot,RenderSpec(maxEdge=1440))
        _state.value=_state.value.copy(bitmap=stableBitmap)
    }

    private fun operation(action:suspend(ScanData,EditDraftRow)->Unit) {
        val source=data?:return; val active=draft?:return
        if(_state.value.busy || _state.value.closed || _state.value.candidate!=null) return
        cancelPreview()
        _state.value=_state.value.copy(busy=true,error=false,bitmap=stableBitmap)
        viewModelScope.launch {
            try { action(source,active) }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { _state.value=_state.value.copy(error=true) }
            finally { _state.value=_state.value.copy(busy=false) }
        }
    }

    fun geometry(transform:(GeometryRow)->GeometryRow)=operation { source,active ->
        val original=checkNotNull(_state.value.snapshot).geometry
        val changed=transform(original)
        if(changed==original)return@operation
        val next=source.documents.saveEditorChange(active,changed,null)
        draft=next; undo.addLast(active.workingRevisionId); redo.clear(); refresh()
    }

    /** Latest-only transient preview, never writes Room revisions. */
    fun previewAdjustment(value:Adjustment) {
        val source=data?:return
        val snapshot=_state.value.snapshot?:return
        if(_state.value.busy || _state.value.closed || _state.value.candidate!=null)return
        cancelPreview()
        val generation=previewGeneration
        if(Adjustment.parse(snapshot.adjustment?.parametersJson)==value) {
            _state.value=_state.value.copy(bitmap=stableBitmap)
            return
        }
        previewJob=viewModelScope.launch {
            try {
                delay(80)
                val transient=snapshot.copy(adjustment=AdjustmentRow("preview",snapshot.page.id,value.json()))
                val bitmap=source.renderer.render(transient,RenderSpec(maxEdge=720))
                if(generation==previewGeneration && !_state.value.busy)
                    _state.value=_state.value.copy(bitmap=bitmap)
                else bitmap.recycle()
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { if(generation==previewGeneration)_state.value=_state.value.copy(bitmap=stableBitmap) }
        }
    }

    fun adjustment(value:Adjustment)=operation { source,active ->
        if(Adjustment.parse(checkNotNull(_state.value.snapshot).adjustment?.parametersJson)!=value) {
            draft=source.documents.saveEditorChange(active,null,AdjustmentRow(UUID.randomUUID().toString(),active.pageId,value.json()))
            undo.addLast(active.workingRevisionId); redo.clear(); refresh()
        }
    }

    val mockAvailable: Boolean get() = DevelopmentRestoration.available

    fun startMock(fail:Boolean=false) {
        if(!mockAvailable || _state.value.busy || _state.value.closed || _state.value.candidate!=null)return
        val source=data?:return
        val active=draft?:return
        val snapshot=_state.value.snapshot?:return
        cancelPreview()
        _state.value=_state.value.copy(busy=true,error=false,bitmap=stableBitmap,
            mockRunning=true,mockCancelled=false,mockProgress=RestorationEvent.Preparing)
        mockJob=viewModelScope.launch {
            try {
                val engine=DevelopmentRestoration.create(getApplication(),source,snapshot,fail)
                val candidate=source.restoration.process(active,snapshot,
                    ModelReference("debug-mock","1","not-a-model"),
                    RestorationConfig("MOCK","{}"),engine) { event ->
                    _state.value=_state.value.copy(mockProgress=event)
                }
                _state.value=_state.value.copy(candidate=candidate)
            } catch(e:CancellationException) {
                _state.value=_state.value.copy(mockCancelled=true)
                throw e
            } catch(_:Exception) {
                _state.value=_state.value.copy(error=true)
            } finally {
                _state.value=_state.value.copy(busy=false,mockRunning=false,mockProgress=null)
            }
        }
    }

    override fun onCleared() {
        cancelPreview()
        mockJob?.cancel()
        stableBitmap=null; draft=null; undo.clear(); redo.clear()
        _state.value=EditorState(busy=false,closed=true)
        super.onCleared()
    }

    fun cancelMock() {
        if(_state.value.mockRunning)mockJob?.cancel()
    }

    fun rejectMock() {
        if(!_state.value.busy)_state.value=_state.value.copy(candidate=null)
    }

    fun applyMock() {
        val candidate=_state.value.candidate?:return
        if(_state.value.busy || _state.value.closed)return
        _state.value=_state.value.copy(candidate=null)
        operation { source,active ->
            if(active!=candidate.draft)throw EditConflictException()
            draft=source.restoration.apply(candidate)
            undo.addLast(active.workingRevisionId);redo.clear();refresh()
        }
    }

    fun physicalSize(size:MmSize?)=operation { source,active ->
        val next=source.documents.savePhysicalSize(active,size)
        if(next!=active){draft=next;undo.addLast(active.workingRevisionId);redo.clear();refresh()}
    }

    fun undo()=operation { source,active ->
        if(undo.isNotEmpty()) {
            draft=source.documents.selectDraftRevision(active,undo.last())
            undo.removeLast(); redo.addLast(active.workingRevisionId); refresh()
        }
    }
    fun redo()=operation { source,active ->
        if(redo.isNotEmpty()) {
            draft=source.documents.selectDraftRevision(active,redo.last())
            redo.removeLast(); undo.addLast(active.workingRevisionId); refresh()
        }
    }
    fun finish(save:Boolean)=operation { source,active ->
        if(save) source.documents.commitDraft(active.pageId,active.token,active.generation)
        else source.documents.discardDraft(active.pageId,active.token,active.generation)
        draft=null; stableBitmap=null; undo.clear(); redo.clear(); mockJob=null
        _state.value=EditorState(busy=false,closed=true)
    }
}
