package com.kitsunescan.feature.output

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kitsunescan.R
import com.kitsunescan.engine.output.ExportProgressEvent
import com.kitsunescan.engine.output.ImageExporter
import com.kitsunescan.engine.output.LayoutRules
import com.kitsunescan.engine.output.NativePdfExporter
import com.kitsunescan.engine.output.OutputPage
import com.kitsunescan.engine.output.PdfExportException
import com.kitsunescan.engine.output.isNoSpaceError
import com.kitsunescan.engine.output.pdfExportMessage
import com.kitsunescan.engine.renderer.PageRenderer
import kotlinx.coroutines.CancellationException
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
import java.io.File
import java.util.concurrent.atomic.AtomicLong

internal sealed interface OutputHandoff {
    data class ShareFile(val file: File, val mime: String) : OutputHandoff
    data class SavePicker(val file: File, val mime: String, val extension: String) : OutputHandoff
}

/**
 * ViewModel-scoped runner for OutputScreen and CalibrationOutput exports and SAF copies.
 * Keeps in-flight work, monotonic progress timing, and cancellation cleanup alive across
 * screen rotations and Activity recreation without retaining an Activity reference.
 */
internal class OutputExportController : ViewModel() {
    data class UiState(
        val progress: OutputProgressState? = null,
        val pendingHandoff: OutputHandoff? = null,
        val status: String? = null,
        val error: String? = null
    ) {
        val busy: Boolean get() = progress != null || pendingHandoff != null
    }

    private val mutableState = MutableStateFlow(UiState())
    val state = mutableState.asStateFlow()
    private var activeJob: Job? = null
    private val nextTaskId = AtomicLong(1L)

    fun startDocumentExport(
        appContext: Context,
        renderer: PageRenderer,
        titleRes: Int,
        safeName: String,
        mime: String,
        extension: String,
        isPdf: Boolean,
        pages: List<OutputPage>,
        multiple: Boolean,
        share: Boolean
    ) {
        val app = appContext.applicationContext
        if (activeJob?.isActive == true || mutableState.value.busy) return
        val taskId = nextTaskId.getAndIncrement()
        val total = pages.size
        val startNanos = SystemClock.elapsedRealtimeNanos()
        mutableState.value = UiState(
            progress = OutputProgressState(
                taskId = taskId,
                titleRes = titleRes,
                stage = OutputProgressStage.PREPARING,
                totalPages = total,
                startedAtNanos = startNanos
            )
        )
        lateinit var currentJob: Job
        currentJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var file: File? = null
            var handedOff = false
            var nextState: UiState? = null
            fun applyEvent(event: ExportProgressEvent) {
                mutableState.update { cur ->
                    val p = cur.progress ?: return@update cur
                    if (p.taskId != taskId || p.cancelling) return@update cur
                    val next = when (event) {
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
                    cur.copy(progress = next)
                }
            }
            try {
                file = withContext(Dispatchers.IO) {
                    File(createExportFolder(app.cacheDir), "$safeName.$extension")
                }
                val target = checkNotNull(file)
                if (isPdf) {
                    NativePdfExporter(renderer).writeTracked(
                        pages = pages,
                        target = target,
                        onEvent = ::applyEvent
                    )
                } else {
                    ImageExporter(renderer).writeTracked(
                        pages = pages.map { it.snapshot },
                        target = target,
                        onEvent = ::applyEvent
                    )
                }
                ensureActive()
                val handoff = if (share) {
                    OutputHandoff.ShareFile(target, mime)
                } else {
                    OutputHandoff.SavePicker(target, mime, extension)
                }
                handedOff = true
                nextState = UiState(pendingHandoff = handoff)
            } catch (e: CancellationException) {
                nextState = UiState(status = app.getString(R.string.output_cancelled))
                throw e
            } catch (e: PdfExportException) {
                nextState = UiState(error = pdfExportMessage(app, e, pages, multiple))
            } catch (e: Exception) {
                nextState = UiState(
                    error = if (isNoSpaceError(e)) app.getString(R.string.output_no_space)
                    else e.message ?: app.getString(R.string.output_failed)
                )
            } finally {
                if (!handedOff) {
                    val temp = file
                    if (temp != null) withContext(NonCancellable + Dispatchers.IO) { temp.delete() }
                }
                if (activeJob === currentJob) activeJob = null
                nextState?.let { mutableState.value = it }
            }
        }
        activeJob = currentJob
        currentJob.start()
    }

    fun startCalibrationExport(
        appContext: Context,
        renderer: PageRenderer,
        rules: LayoutRules
    ) {
        val app = appContext.applicationContext
        if (activeJob?.isActive == true || mutableState.value.busy) return
        val taskId = nextTaskId.getAndIncrement()
        mutableState.value = UiState(
            progress = OutputProgressState(
                taskId = taskId,
                titleRes = R.string.output_progress_export_pdf,
                stage = OutputProgressStage.PREPARING,
                totalPages = 1,
                startedAtNanos = SystemClock.elapsedRealtimeNanos()
            )
        )
        lateinit var currentJob: Job
        currentJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var temp: File? = null
            var handedOff = false
            var nextState: UiState? = null
            try {
                temp = withContext(Dispatchers.IO) {
                    File.createTempFile("calibration-", ".pdf", app.cacheDir)
                }
                val file = checkNotNull(temp)
                NativePdfExporter(renderer).calibrationTracked(
                    rules = rules,
                    target = file,
                    onEvent = { event ->
                        mutableState.update { cur ->
                            val p = cur.progress ?: return@update cur
                            if (p.taskId != taskId || p.cancelling) return@update cur
                            if (event is ExportProgressEvent.FinalizingPdf) {
                                cur.copy(progress = p.copy(stage = OutputProgressStage.FINALIZING_PDF))
                            } else cur
                        }
                    }
                )
                ensureActive()
                handedOff = true
                nextState = UiState(
                    pendingHandoff = OutputHandoff.SavePicker(file, "application/pdf", "pdf")
                )
            } catch (e: CancellationException) {
                nextState = UiState(status = app.getString(R.string.output_cancelled))
                throw e
            } catch (_: Exception) {
                nextState = UiState(error = app.getString(R.string.output_failed))
            } finally {
                if (!handedOff) {
                    val f = temp
                    if (f != null) withContext(NonCancellable + Dispatchers.IO) { f.delete() }
                }
                if (activeJob === currentJob) activeJob = null
                nextState?.let { mutableState.value = it }
            }
        }
        activeJob = currentJob
        currentJob.start()
    }

    fun startSafCopy(
        appContext: Context,
        sourceFile: File,
        destinationUri: Uri,
        titleRes: Int,
        noSpaceError: Boolean = true
    ) {
        val app = appContext.applicationContext
        if (activeJob?.isActive == true || mutableState.value.busy) return
        val taskId = nextTaskId.getAndIncrement()
        val totalBytes = runCatching { sourceFile.length() }.getOrDefault(0L).coerceAtLeast(0L)
        mutableState.value = UiState(
            progress = OutputProgressState(
                taskId = taskId,
                titleRes = titleRes,
                stage = OutputProgressStage.SAVING_FILE,
                bytesCopied = 0L,
                totalBytes = totalBytes,
                startedAtNanos = SystemClock.elapsedRealtimeNanos()
            )
        )
        lateinit var currentJob: Job
        currentJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var lastReportMs = 0L
            var nextState: UiState? = null
            try {
                copyFileToUriSafely(app, sourceFile, destinationUri) { copied, total ->
                    val nowMs = SystemClock.elapsedRealtime()
                    if (copied >= total || nowMs - lastReportMs >= 40L) {
                        lastReportMs = nowMs
                        mutableState.update { cur ->
                            val p = cur.progress ?: return@update cur
                            if (p.taskId != taskId || p.cancelling) return@update cur
                            cur.copy(progress = p.copy(bytesCopied = copied, totalBytes = total))
                        }
                    }
                }
                nextState = UiState(status = app.getString(R.string.output_saved))
            } catch (e: CancellationException) {
                nextState = UiState(status = app.getString(R.string.output_cancelled))
                throw e
            } catch (e: Exception) {
                nextState = UiState(
                    error = if (!noSpaceError) app.getString(R.string.output_failed)
                    else if (isNoSpaceError(e)) app.getString(R.string.output_no_space)
                    else e.message ?: app.getString(R.string.output_failed)
                )
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { sourceFile.delete() }
                if (activeJob === currentJob) activeJob = null
                nextState?.let { mutableState.value = it }
            }
        }
        activeJob = currentJob
        currentJob.start()
    }

    fun cancel() {
        val current = mutableState.value.progress ?: return
        if (current.cancelling) return
        mutableState.update { cur ->
            val p = cur.progress ?: return@update cur
            if (p.taskId != current.taskId || p.cancelling) cur
            else cur.copy(progress = p.copy(cancelling = true))
        }
        activeJob?.cancel()
    }

    fun consumeHandoff(): OutputHandoff? {
        val handoff = mutableState.value.pendingHandoff ?: return null
        mutableState.update { cur -> if (cur.pendingHandoff == handoff) cur.copy(pendingHandoff = null) else cur }
        return handoff
    }

    fun consumeMessages(): Pair<String?, String?> {
        val cur = mutableState.value
        if (cur.status == null && cur.error == null) return null to null
        mutableState.update { it.copy(status = null, error = null) }
        return cur.status to cur.error
    }

    fun clearIfIdle() {
        if (activeJob?.isActive != true && !mutableState.value.busy) {
            mutableState.value = UiState()
        }
    }
}

/**
 * Copies a completed local temp file to a SAF URI with real byte progress.
 * Only deletes [uri] on cancellation/failure if it was positively verified to be empty (0 bytes)
 * before opening, avoiding deletion of an existing non-empty or unknown-size user file.
 */
internal suspend fun copyFileToUriSafely(
    context: Context,
    file: File,
    uri: Uri,
    onBytes: (copied: Long, total: Long) -> Unit = { _, _ -> }
) = withContext(Dispatchers.IO) {
    require(file.isFile)
    val resolver = context.contentResolver
    val totalBytes = file.length().coerceAtLeast(0L)
    val deleteOnAbort = isConfirmedEmptySafTarget(context, uri)
    ensureActive()
    var complete = false
    try {
        file.inputStream().use { input ->
            checkNotNull(resolver.openOutputStream(uri, "wt")).use { out ->
                val buffer = ByteArray(64 * 1024)
                var copied = 0L
                while (true) {
                    ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                    copied += count
                    onBytes(copied, totalBytes)
                }
                out.flush()
            }
        }
        complete = true
    } finally {
        if (!complete && deleteOnAbort) {
            runCatching {
                if (DocumentsContract.isDocumentUri(context, uri)) DocumentsContract.deleteDocument(resolver, uri)
                else resolver.delete(uri, null, null)
            }
        }
    }
}

private fun isConfirmedEmptySafTarget(context: Context, uri: Uri): Boolean = try {
    if (uri.scheme != android.content.ContentResolver.SCHEME_CONTENT) false
    else context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        val column = cursor.getColumnIndex(OpenableColumns.SIZE)
        if (column < 0 || !cursor.moveToFirst()) false
        else when (cursor.getType(column)) {
            android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(column) == 0L
            android.database.Cursor.FIELD_TYPE_NULL ->
                context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize == 0L } == true
            else -> false
        }
    } == true
} catch (_: Exception) {
    false
}
