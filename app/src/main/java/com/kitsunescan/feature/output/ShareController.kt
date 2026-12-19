package com.kitsunescan.feature.output

import android.content.Context
import android.content.Intent
import androidx.lifecycle.SavedStateHandle
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.output.LayoutException
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ShareController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val savedState: SavedStateHandle
) {
    data class Progress(val completed: Int, val total: Int, val cancelling: Boolean = false)
    data class Error(val label: Int, val detail: String? = null, val layout: Boolean = false)
    class GalleryNotice(val saved: Int, val total: Int, val error: Error? = null)
    data class Handoff(val intent: Intent, val folder: File)
    data class State(
        val progress: Progress? = null,
        val error: Error? = null,
        val handoff: Handoff? = null,
        val close: Boolean = false
    )

    private val gallery = GalleryWriter(context)
    private val mutableState = MutableStateFlow(State(
        error = if (savedState.get<Boolean>("shareRunning") == true) Error(R.string.output_cancelled) else null
    ))
    val state = mutableState.asStateFlow()
    private val mutableNotice = MutableStateFlow<GalleryNotice?>(null)
    val notice = mutableNotice.asStateFlow()
    private var job: Job? = null

    init {
        savedState["shareRunning"] = false
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    recoverShareExportsOnce(context.cacheDir)
                    com.kitsunescan.feature.idcard.CardPdfTemps.recover(context.cacheDir)
                    gallery.recover()
                }?.let {
                    // Only dismiss a restored, interrupted sheet. The user may already
                    // have opened another share while the MediaStore query was running.
                    mutableState.update { state ->
                        if (state.error?.label == R.string.output_cancelled) State(close = true) else state
                    }
                    val error = if (it.saved < it.total) Error(R.string.output_cancelled) else null
                    mutableNotice.value = GalleryNotice(it.saved, it.total, error)
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                mutableState.update { it.copy(error = Error(R.string.output_failed, error.localizedMessage)) }
            }
        }
    }

    fun start(data: ScanData, action: ShareAction, content: ShareContent) {
        if (mutableState.value.progress != null || mutableState.value.handoff != null ||
            mutableState.value.close || content.pages.isEmpty() || content.containsMock) return
        val total = content.pages.size
        mutableState.value = State(progress = Progress(0, total))
        savedState["shareRunning"] = true
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var completed = 0
            var folder: File? = null
            var keepFolder = false
            fun progress(count: Int) {
                completed = count
                mutableState.update { it.copy(progress = it.progress?.copy(completed = count)) }
            }
            try {
                val intent = withContext(Dispatchers.IO) {
                    if (action == ShareAction.GALLERY) {
                        gallery.save(total) { batch ->
                            content.pages.forEachIndexed { index, page ->
                                ensureActive()
                                batch.publish(page.filename, onPublished = { progress(index + 1) }) {
                                    writePagePng(data.renderer, page, it)
                                }
                            }
                        }
                        null
                    } else {
                        recoverShareExportsOnce(context.cacheDir)
                        val target = createExportFolder(context.cacheDir)
                        folder = target
                        val marker = File(target, SHARE_INCOMPLETE)
                        check(marker.createNewFile())
                        val prepared = prepareSharedFiles(context, data, action, content, target, ::progress)
                        ensureActive()
                        check(marker.delete())
                        prepared
                    }
                }
                ensureActive()
                if (intent == null) {
                    mutableNotice.value = GalleryNotice(completed, total)
                    mutableState.value = State(close = true)
                } else {
                    mutableState.value = State(handoff = Handoff(intent, checkNotNull(folder)))
                    keepFolder = true
                }
            } catch (error: Exception) {
                val failure = when (error) {
                    is CancellationException -> Error(R.string.output_cancelled)
                    is LayoutException -> Error(problemLabel(error.problem), layout = true)
                    is com.kitsunescan.engine.output.PdfExportException -> Error(
                        when (error.problem) {
                            com.kitsunescan.engine.output.PdfExportProblem.NO_SPACE -> R.string.output_pdf_no_space
                            com.kitsunescan.engine.output.PdfExportProblem.WRITE_FAILED -> R.string.output_pdf_write_failed
                            else -> R.string.output_failed
                        },
                        com.kitsunescan.engine.output.pdfExportMessage(
                            context,
                            error,
                            content.pages.map { com.kitsunescan.engine.output.OutputPage(it.snapshot, com.kitsunescan.engine.output.LayoutRules()) },
                            multiple = content.documents.size > 1
                        )
                    )
                    is ShareFailure -> Error(error.label)
                    else -> Error(R.string.output_failed, error.localizedMessage)
                }
                if (action == ShareAction.GALLERY) {
                    mutableNotice.value = GalleryNotice(completed, total, failure)
                }
                mutableState.value = if (action == ShareAction.GALLERY || error is CancellationException) {
                    State(close = true)
                } else {
                    State(error = failure)
                }
                if (error is CancellationException) throw error
            } finally {
                savedState["shareRunning"] = false
                val temporaryFolder = folder
                if (!keepFolder && temporaryFolder != null) withContext(NonCancellable + Dispatchers.IO) {
                    temporaryFolder.deleteRecursively()
                }
            }
        }
    }

    fun cancel() {
        mutableState.update { it.copy(progress = it.progress?.copy(cancelling = true)) }
        job?.cancel()
    }

    fun takeHandoff(): Handoff? {
        val handoff = mutableState.value.handoff ?: return null
        mutableState.value = State()
        return handoff
    }

    fun launchFailed(handoff: Handoff, error: Exception) {
        mutableState.value = State(error = Error(R.string.output_failed, error.localizedMessage))
        scope.launch(Dispatchers.IO) { handoff.folder.deleteRecursively() }
    }

    fun reset() {
        val previous = mutableState.value
        mutableState.value = State()
        previous.handoff?.let { scope.launch(Dispatchers.IO) { it.folder.deleteRecursively() } }
    }

    fun acknowledgeNotice(notice: GalleryNotice) {
        mutableNotice.compareAndSet(notice, null)
    }
}
