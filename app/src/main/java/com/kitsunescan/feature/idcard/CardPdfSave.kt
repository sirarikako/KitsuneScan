package com.kitsunescan.feature.idcard

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import androidx.lifecycle.SavedStateHandle
import com.kitsunescan.R
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.data.ScanData
import java.io.File
import kotlinx.coroutines.*

/** Owned by DocumentsViewModel. No Activity, launcher, layout draft or purpose in saved state. */
internal class CardPdfSave(
    private val app: Context, private val scope: CoroutineScope, private val state: SavedStateHandle
) {
    private companion object {
        const val KEY = "cardPdfPicker"
        const val PREFIX = "s38-save-"
    }

    private var work by mutableStateOf<Job?>(null)
    private var staged by mutableStateOf<File?>(null)
    private var pending by mutableStateOf(state.get<String>(KEY)?.let { File(app.cacheDir, it) })
    var notice by mutableStateOf<Int?>(null)
    val ready get() = staged != null
    val busy get() = work != null || ready || pending != null

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion {
            staged?.delete()
            pending?.delete()
        }
    }

    fun prepare(data: ScanData, documentId: String, plan: CardPlan, pages: Map<String, RenderSnapshot>) {
        if (busy) return
        notice = null
        val task = scope.launch(start = CoroutineStart.LAZY) {
            var temp: File? = null
            try {
                if (!data.cardPagesCurrent(documentId, pages)) {
                    notice = R.string.card_changed
                    return@launch
                }
                // Fully render before CreateDocument can create an empty file in the chosen folder.
                val file = withContext(Dispatchers.IO) {
                    val dir = app.cacheDir
                    val expiry = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
                    dir.listFiles { f -> f.name.startsWith(PREFIX) && f.name.endsWith(".pdf") }
                        ?.filter { it.lastModified() < expiry }?.forEach { it.delete() }
                    val pdf = File.createTempFile(PREFIX, ".pdf", dir)
                    temp = pdf
                    pdf.outputStream().use { CardArtwork(data.renderer, plan, pages).pdf(it) }
                    pdf
                }
                staged = file
                temp = null
            } catch (e: CancellationException) {
                notice = R.string.output_cancelled
                throw e
            } catch (_: OutOfMemoryError) { notice = R.string.card_memory }
            catch (_: Exception) { notice = R.string.output_failed }
            finally {
                temp?.delete()
                work = null
            }
        }
        work = task
        task.start()
    }

    fun cancel() {
        work?.cancel()
        staged?.let {
            staged = null
            it.delete()
            notice = R.string.output_cancelled
        }
    }

    fun launchPicker(launch: (String) -> Unit) {
        val file = staged ?: return
        staged = null
        pending = file
        state[KEY] = file.name
        try {
            launch("KitsuneScan-" + System.currentTimeMillis() + ".pdf")
        } catch (_: Exception) {
            result(null)
            notice = R.string.output_failed
        }
    }

    fun result(uri: Uri?) {
        val file = pending ?: return // ignore stale or duplicate result
        pending = null
        state.remove<String>(KEY)
        if (uri == null) {
            file.delete()
            notice = R.string.output_cancelled
            return
        }
        val task = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()
            try {
                // Even cancellation before the IO dispatch must settle the newly created destination.
                // A fully closed stream is committed; late cancellation must not undo it.
                withContext(Dispatchers.IO + NonCancellable) {
                    val resolver = app.contentResolver
                    var created = false
                    var complete = false
                    try {
                        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
                        val size = resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
                        }
                        // CreateDocument returns a fresh destination. Never overwrite or remove existing data.
                        check(size == null || size <= 0L)
                        created = true
                        owner.ensureActive()
                        file.inputStream().use { input ->
                            checkNotNull(resolver.openOutputStream(uri, "w")).use { output ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    owner.ensureActive()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    output.write(buffer, 0, count)
                                }
                                output.flush()
                            }
                        }
                        complete = true
                        notice = R.string.output_saved
                    } catch (_: CancellationException) { notice = R.string.output_cancelled }
                    catch (_: OutOfMemoryError) { notice = R.string.card_memory }
                    catch (_: Exception) { notice = R.string.output_failed }
                    finally {
                        if (created && !complete) {
                            val removed = try {
                                if (DocumentsContract.isDocumentUri(app, uri)) DocumentsContract.deleteDocument(resolver, uri)
                                else resolver.delete(uri, null, null) > 0
                            } catch (_: Exception) { false }
                            if (!removed) notice = R.string.card_check_file
                        }
                    }
                }
            } finally {
                file.delete()
                work = null
            }
        }
        work = task
        task.start()
    }
}
