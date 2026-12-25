package com.kitsunescan.feature.documents

import com.kitsunescan.engine.ai.choice
import com.kitsunescan.engine.ai.ProcessingChoice
import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.feature.importing.ExternalImportQueue
import com.kitsunescan.feature.importing.StagedImport
import com.kitsunescan.feature.output.ShareController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.text.DateFormat
import java.util.Date

data class PostScanHandoff(val documentId: String, val pageIds: List<String>, val choice: ProcessingChoice) : java.io.Serializable

data class SizeRequest(
    val documentId: String,
    val expected: Map<String, String>,
    val onlyUnknown: Boolean,
    val selectedAspects: List<Double> = emptyList()
)

class DocumentsViewModel internal constructor(
    private val app: Application,
    private val savedState: SavedStateHandle,
    internal val externalImports: ExternalImportQueue
) : AndroidViewModel(app) {
    constructor(app: Application, savedState: SavedStateHandle) :
        this(app, savedState, ExternalImportQueue.get(app))
    // An in-memory S38 session only; never serialize a purpose string or a layout draft.
    internal val cardSession = androidx.compose.runtime.mutableStateOf<com.kitsunescan.feature.idcard.CardSession?>(null)
    // An interrupted camera session cannot be restored after process death.
    init {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val started = android.os.Process.getStartElapsedRealtime()
            val cutoff = System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtime() - started)
            java.io.File(app.cacheDir, "card-camera").listFiles()?.forEach { file ->
                if (file.name.startsWith("capture-") && file.lastModified() < cutoff) file.delete()
            }
        }
    }
    internal val cardPdf = com.kitsunescan.feature.idcard.CardPdfSave(app, viewModelScope, savedState)
    internal val share = ShareController(app, viewModelScope, savedState)

    private val _data = MutableStateFlow<ScanData?>(null)
    val data = _data.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()
    private val _message = MutableStateFlow<Int?>(null)
    val message = _message.asStateFlow()
    val selected = savedState.getStateFlow<String?>("selectedDocument", null)

    // External shares are replayed by their durable queue until acknowledgment.
    private val _postScanHandoff = MutableStateFlow(savedState.get<PostScanHandoff>("localHandoff"))
    val postScanHandoff = _postScanHandoff.asStateFlow()

    private class ExternalHandoff(val acknowledge: () -> Unit) {
        val finished = CompletableDeferred<Unit>()
    }

    private var externalHandoff: ExternalHandoff? = null

    fun consumePostScanHandoff(handoff: PostScanHandoff): Boolean {
        if (!_postScanHandoff.compareAndSet(handoff, null)) return false
        savedState.remove<PostScanHandoff>("localHandoff")
        val external = externalHandoff ?: return true
        return try {
            external.acknowledge()
            external.finished.complete(Unit)
            true
        } catch (e: Exception) {
            external.finished.completeExceptionally(e)
            false
        }
    }

    private val _pendingSize = MutableStateFlow<SizeRequest?>(null)
    val pendingSize = _pendingSize.asStateFlow()
    var sizeRequest: SizeRequest?
        get() = _pendingSize.value
        set(value) { _pendingSize.value = value }

    fun setSizes(request: SizeRequest, size: com.kitsunescan.engine.output.MmSize?) =
        operate { it.documents.setPhysicalSizes(request.documentId, request.expected, size, request.onlyUnknown) }

    fun reorder(documentId: String, pageId: String, targetId: String, expected: List<String>, onRejected: () -> Unit) =
        operate(onRejected) { it.documents.reorderPages(documentId, pageId, targetId, expected) }

    private var pendingLocalImports = 0

    init { initialize() }

    fun initialize() {
        if (_busy.value || _data.value != null) return
        _busy.value = true
        viewModelScope.launch {
            try { _data.value = ScanData.get(app) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { _message.value = R.string.storage_failed }
            finally { _busy.value = false }
        }
    }

    fun select(id: String?) {
        if (_postScanHandoff.value?.documentId != id) {
            savedState.remove<PostScanHandoff>("localHandoff")
            _postScanHandoff.value = null
        }
        savedState["selectedDocument"] = id
    }
    fun clearMessage() { _message.value = null }
    fun reportError() { _message.value = R.string.import_failed }

    fun import(
        target: String?, uris: List<Uri>, kind: String, dpi: Int = 300, cameraFile: File? = null,
        openHandwritingAfterImport: Boolean = true
    ) {
        if (uris.isEmpty()) return
        pendingLocalImports++
        viewModelScope.launch {
            try {
                while (_busy.value) _busy.first { !it }
            } finally {
                pendingLocalImports--
            }
            savedState.remove<PostScanHandoff>("localHandoff")
            _postScanHandoff.value = null
            _busy.value = true
            var id = target
            var allSucceeded = true
            val pageIds = mutableListOf<String>()
            try {
                val source = _data.value ?: ScanData.get(app).also { _data.value = it }
                val documentId = id ?: source.documents.createDocument(defaultName()).id.also { id = it }
                for (uri in uris) {
                    try {
                        pageIds += source.importer.import(documentId, kind, dpi) {
                            checkNotNull(app.contentResolver.openInputStream(uri))
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        allSucceeded = false
                    }
                }
                if (pageIds.isNotEmpty()) {
                    select(documentId)
                    if (allSucceeded && openHandwritingAfterImport) {
                        handoff(source, documentId, pageIds)
                        savedState["localHandoff"] = _postScanHandoff.value
                    }
                }
                if (!allSucceeded || pageIds.isEmpty()) reportImportFailure(pageIds.isNotEmpty())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                reportImportFailure(pageIds.isNotEmpty())
            } finally {
                try {
                    withContext(NonCancellable) {
                        if (target == null && pageIds.isEmpty()) id?.let { documentId ->
                            runCatching { _data.value?.importer?.discardEmptyDocument(documentId) }
                        }
                    }
                } finally {
                    if (allSucceeded && pageIds.isNotEmpty()) cameraFile?.delete()
                    _busy.value = false
                }
            }
        }
    }

    internal fun importExternal(request: StagedImport) {
        val source = _data.value ?: return
        if (_busy.value || pendingLocalImports > 0 || _postScanHandoff.value != null ||
            !externalImports.claim(request)
        ) return
        _busy.value = true
        viewModelScope.launch {
            try {
                externalImports.process(request, deliver = { result, acknowledge ->
                    val pages = source.documents.pages(result.documentId)
                    val survivingIds = result.pageIds.filter { id -> pages.any { it.id == id } }
                    if (result.complete && survivingIds.isNotEmpty()) {
                        val external = ExternalHandoff(acknowledge)
                        externalHandoff = external
                        try {
                            select(result.documentId)
                            handoff(source, result.documentId, survivingIds)
                            external.finished.await()
                        } finally {
                            externalHandoff = null
                            _postScanHandoff.value = null
                        }
                    } else {
                        acknowledge()
                        if (survivingIds.isNotEmpty()) select(result.documentId)
                        if (!result.complete && (survivingIds.isNotEmpty() || result.pageIds.isEmpty())) {
                            reportImportFailure(survivingIds.isNotEmpty())
                        }
                    }
                }) {
                    source.importer.importExternal(request, defaultName())
                }
            } finally {
                _busy.value = false
            }
        }
    }

    private fun defaultName() =
        app.getString(R.string.new_document, DateFormat.getDateTimeInstance().format(Date()))

    private fun handoff(source: ScanData, documentId: String, pageIds: List<String>) {
        _postScanHandoff.value = PostScanHandoff(
            documentId, pageIds.toList(), source.aiPreferences.current.choice
        )
    }

    private fun reportImportFailure(partial: Boolean) {
        _message.value = if (partial) R.string.import_partial_failure else R.string.import_failed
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

    private fun operate(onRejected: () -> Unit = {}, action: suspend (ScanData) -> Unit) {
        val data = _data.value ?: return onRejected()
        if (_busy.value) return onRejected()
        _busy.value = true
        viewModelScope.launch {
            try { action(data) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                onRejected()
                _message.value = R.string.operation_failed
            }
            finally { _busy.value = false }
        }
    }
}
