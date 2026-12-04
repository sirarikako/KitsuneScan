package com.kitsunescan.feature.editor

import android.app.Application
import android.graphics.Bitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kitsunescan.core.data.*
import com.kitsunescan.engine.renderer.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

data class EditorState(
    val busy:Boolean=true, val snapshot:RenderSnapshot?=null, val bitmap:Bitmap?=null,
    val canUndo:Boolean=false, val canRedo:Boolean=false, val dirty:Boolean=false,
    val recovered:Boolean=false, val error:Boolean=false, val closed:Boolean=false
)

class EditorViewModel(app:Application):AndroidViewModel(app) {
    private val _state=MutableStateFlow(EditorState())
    val state=_state.asStateFlow()
    private var data:ScanData?=null
    private var draft:EditDraftRow?=null
    private var sessionId:String?=null
    private val undo=ArrayDeque<String>()
    private val redo=ArrayDeque<String>()

    fun open(id:String,session:String) {
        if(sessionId==session) return
        sessionId=session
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
        _state.value=_state.value.copy(snapshot=snapshot,bitmap=null,dirty=active.workingRevisionId!=active.baseRevisionId,
            canUndo=undo.isNotEmpty(),canRedo=redo.isNotEmpty(),error=false)
        _state.value=_state.value.copy(bitmap=source.renderer.render(snapshot,RenderSpec(maxEdge=1440)))
    }

    private fun operation(action:suspend(ScanData,EditDraftRow)->Unit) {
        val source=data?:return; val active=draft?:return
        if(_state.value.busy || _state.value.closed) return
        _state.value=_state.value.copy(busy=true,error=false)
        viewModelScope.launch {
            try { action(source,active) }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { _state.value=_state.value.copy(error=true) }
            finally { _state.value=_state.value.copy(busy=false) }
        }
    }

    fun geometry(transform:(GeometryRow)->GeometryRow)=operation { source,active ->
        val next=source.documents.saveEditorChange(active,transform(checkNotNull(_state.value.snapshot).geometry),null)
        draft=next; undo.addLast(active.workingRevisionId); redo.clear(); refresh()
    }

    fun adjustment(value:Adjustment)=operation { source,active ->
        if(Adjustment.parse(checkNotNull(_state.value.snapshot).adjustment?.parametersJson)!=value) {
            draft=source.documents.saveEditorChange(active,null,AdjustmentRow(UUID.randomUUID().toString(),active.pageId,value.json()))
            undo.addLast(active.workingRevisionId); redo.clear(); refresh()
        }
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
        draft=null; _state.value=EditorState(busy=false,closed=true)
    }
}
