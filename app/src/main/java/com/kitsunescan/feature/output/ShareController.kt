package com.kitsunescan.feature.output

import android.content.Context
import android.content.Intent
import androidx.lifecycle.SavedStateHandle
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import android.os.SystemClock
import com.kitsunescan.engine.output.ExportProgressEvent
import com.kitsunescan.engine.output.LayoutException
import java.io.File
import java.util.concurrent.atomic.AtomicLong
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
    data class Error(val label: Int, val detail: String? = null, val layout: Boolean = false)
    class GalleryNotice(val saved: Int, val total: Int, val error: Error? = null)
    data class Handoff(val intent: Intent, val folder: File)
    data class State(
        val progress: OutputProgressState? = null,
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
    private val nextTaskId = AtomicLong(1L)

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
        val taskId = nextTaskId.getAndIncrement()
        val titleRes = if (action == ShareAction.GALLERY) R.string.output_progress_save_images
            else R.string.output_progress_prepare_share
        mutableState.value = State(
            progress = OutputProgressState(
                taskId = taskId,
                titleRes = titleRes,
                stage = OutputProgressStage.PREPARING,
                totalPages = total,
                startedAtNanos = SystemClock.elapsedRealtimeNanos()
            )
        )
        savedState["shareRunning"] = true
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var completed = 0
            var folder: File? = null
            var keepFolder = false
            var nextState: State? = null
            fun updateProgress(transform: (OutputProgressState) -> OutputProgressState) {
                mutableState.update { cur ->
                    val p = cur.progress ?: return@update cur
                    if (p.taskId != taskId || p.cancelling) return@update cur
                    cur.copy(progress = transform(p))
                }
            }
            fun applyEvent(event: ExportProgressEvent) {
                updateProgress { p ->
                    when (event) {
                        ExportProgressEvent.Preparing -> p.copy(stage = OutputProgressStage.PREPARING)
                        is ExportProgressEvent.ProcessingPage -> p.copy(
                            stage = OutputProgressStage.PROCESSING_PAGES,
                            activePage = event.activePage,
                            completedPages = event.completedPages,
                            totalPages = event.totalPages
                        )
                        ExportProgressEvent.FinalizingPdf -> p.copy(
                            stage = OutputProgressStage.FINALIZING_PDF,
                            completedPages = p.totalPages
                        )
                        ExportProgressEvent.FinalizingZip -> p.copy(
                            stage = OutputProgressStage.FINALIZING_ZIP,
                            completedPages = p.totalPages
                        )
                    }
                }
            }
            fun progress(count: Int) {
                completed = count
                updateProgress { p ->
                    if (count >= p.totalPages) p.copy(stage = OutputProgressStage.SAVING_FILE, completedPages = count)
                    else p.copy(stage = OutputProgressStage.PROCESSING_PAGES, activePage = count + 1, completedPages = count)
                }
            }
            try {
                val intent = withContext(Dispatchers.IO) {
                    if (action == ShareAction.GALLERY) {
                        gallery.save(total) { batch ->
                            content.pages.forEachIndexed { index, page ->
                                ensureActive()
                                updateProgress {
                                    it.copy(
                                        stage = OutputProgressStage.PROCESSING_PAGES,
                                        activePage = index + 1,
                                        completedPages = index,
                                        totalPages = total
                                    )
                                }
                                batch.publish(page.filename, onPublished = { progress(index + 1) }) {
                                    writePagePng(data.renderer, page, it)
                                    if (index == total - 1) {
                                        updateProgress { p -> p.copy(stage = OutputProgressStage.SAVING_FILE, completedPages = total) }
                                    }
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
                        val prepared = prepareSharedFiles(
                            context, data, action, content, target,
                            progress = { count -> completed = count },
                            onEvent = ::applyEvent
                        )
                        ensureActive()
                        check(marker.delete())
                        prepared
                    }
                }
                ensureActive()
                if (intent == null) {
                    mutableNotice.value = GalleryNotice(completed, total)
                    nextState = State(close = true)
                } else {
                    nextState = State(handoff = Handoff(intent, checkNotNull(folder)))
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
                nextState = if (action == ShareAction.GALLERY || error is CancellationException) {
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
                nextState?.let { mutableState.value = it }
            }
        }
    }

    fun cancel() {
        val current = mutableState.value.progress ?: return
        if (current.cancelling) return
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
