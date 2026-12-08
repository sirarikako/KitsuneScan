package com.kitsunescan.feature.documents

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.text.DateFormat
import java.util.Date

data class PostScanHandoff(val documentId: String, val pageIds: List<String>)

data class SizeRequest(val documentId: String, val expected: Map<String, String>, val onlyUnknown: Boolean)

class DocumentsViewModel(private val app: Application, private val savedState: SavedStateHandle) : AndroidViewModel(app) {
    private val _data = MutableStateFlow<ScanData?>(null)
    val data = _data.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()
    private val _message = MutableStateFlow<Int?>(null)
    val message = _message.asStateFlow()
    val selected = savedState.getStateFlow<String?>("selectedDocument", null)

    private val _postScanHandoff = MutableStateFlow<PostScanHandoff?>(null)
    val postScanHandoff = _postScanHandoff.asStateFlow()

    fun consumePostScanHandoff(handoff: PostScanHandoff): Boolean =
        _postScanHandoff.compareAndSet(handoff, null)

    private val _pendingSize = MutableStateFlow<SizeRequest?>(null)
    val pendingSize = _pendingSize.asStateFlow()
    var sizeRequest: SizeRequest?
        get() = _pendingSize.value
        set(value) { _pendingSize.value = value }

    fun setSizes(request: SizeRequest, size: com.kitsunescan.engine.output.MmSize?) =
        operate { it.documents.setPhysicalSizes(request.documentId, request.expected, size, request.onlyUnknown) }

    fun reorder(documentId: String, pageId: String, targetId: String, expected: List<String>) =
        operate { it.documents.reorderPages(documentId, pageId, targetId, expected) }

    private var importRunning = false

    init { initialize() }

    fun initialize() {
        if (_busy.value || _data.value != null) return
        _busy.value = true
        viewModelScope.launch {
            try { _data.value = ScanData.get(app) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { _message.value = R.string.storage_failed }
            finally { if (!importRunning) _busy.value = false }
        }
    }

    fun select(id: String?) {
        if (_postScanHandoff.value?.documentId != id) _postScanHandoff.value = null
        savedState["selectedDocument"] = id
    }
    fun clearMessage() { _message.value = null }
    fun reportError() { _message.value = R.string.import_failed }

    fun import(
        target: String?, uris: List<Uri>, kind: String, dpi: Int = 300, cameraFile: File? = null,
        openHandwritingAfterImport: Boolean = false
    ) {
        if (uris.isEmpty() || importRunning) return
        _postScanHandoff.value = null
        importRunning = true
        _busy.value = true
        viewModelScope.launch {
            var allSucceeded = false
            try {
                val data = _data.value ?: ScanData.get(app).also { _data.value = it }
                val id = target ?: data.documents.createDocument(
                    app.getString(R.string.new_document, DateFormat.getDateTimeInstance().format(Date()))
                ).id
                select(id)
                val importedPageIds = mutableListOf<String>()
                for (uri in uris) {
                    importedPageIds += data.importer.import(id, kind, dpi) {
                        checkNotNull(app.contentResolver.openInputStream(uri))
                    }
                }
                allSucceeded = true
                if (openHandwritingAfterImport && allSucceeded && importedPageIds.isNotEmpty() && selected.value == id) {
                    _postScanHandoff.value = PostScanHandoff(id, importedPageIds.toList())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _message.value = R.string.import_failed
            } finally {
                if (allSucceeded) cameraFile?.delete()
                importRunning = false
                _busy.value = false
            }
        }
    }

    fun rename(documentId: String, name: String) = operate { it.documents.rename(documentId, name) }
    fun move(documentId: String, pageId: String, direction: Int) =
        operate { it.documents.movePage(documentId, pageId, direction) }

    fun deleteDocuments(ids: Set<String>) = operate {
        it.documents.deleteDocuments(ids)
        if (selected.value in ids) select(null)
    }

    fun deletePages(documentId: String, ids: Set<String>) =
        operate { it.documents.deletePages(documentId, ids) }

    private fun operate(action: suspend (ScanData) -> Unit) {
        val data = _data.value ?: return
        if (_busy.value) return
        _busy.value = true
        viewModelScope.launch {
            try { action(data) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { _message.value = R.string.operation_failed }
            finally { _busy.value = false }
        }
    }
}
