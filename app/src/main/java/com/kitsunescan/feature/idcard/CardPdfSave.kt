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

/** Private cache only. Protect generated, staged, restored picker and copying files.
 * The ViewModel restores its picker reservation before starting share recovery. */
internal object CardPdfTemps {
    private const val PREFIX = "s38-save-"
    private const val TTL = 24 * 60 * 60 * 1000L
    private val owned = Regex("""s38-save--?[0-9]+\.pdf""")
    private val active = mutableMapOf<File, Int>()

    @Synchronized fun restore(dir: File, name: String): File? {
        if (!owned.matches(name)) return null
        val file = File(dir, name)
        active[file] = (active[file] ?: 0) + 1
        return file
    }

    @Synchronized fun create(dir: File): File {
        recover(dir)
        return File.createTempFile(PREFIX, ".pdf", dir).also { active[it] = 1 }
    }

    @Synchronized fun release(file: File) {
        val count = active[file] ?: return
        if (count > 1) active[file] = count - 1 else {
            active.remove(file)
            file.delete()
        }
    }

    @Synchronized fun recover(dir: File) {
        val expiry = System.currentTimeMillis() - TTL
        dir.listFiles()?.forEach { file ->
            if (owned.matches(file.name) && file !in active && file.isFile &&
                file.lastModified() in 1L until expiry) file.delete()
        }
    }
}

/** Owned by DocumentsViewModel. No Activity, launcher, layout draft or purpose in saved state. */
internal class CardPdfSave(
    private val app: Context, private val scope: CoroutineScope, private val state: SavedStateHandle
) {
    private companion object {
        const val KEY = "cardPdfPicker"
    }

    private var work by mutableStateOf<Job?>(null)
    private var staged by mutableStateOf<File?>(null)
    private var pending by mutableStateOf(state.get<String>(KEY)?.let { CardPdfTemps.restore(app.cacheDir, it) })
    var notice by mutableStateOf<Int?>(null)
    val ready get() = staged != null
    val busy get() = work != null || ready || pending != null

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion {
            staged?.let(CardPdfTemps::release)
            pending?.let(CardPdfTemps::release)
        }
    }

    fun prepare(data: ScanData, plan: CardPlan, pages: Map<String, RenderSnapshot>, photos: Map<String, CardPhoto>) {
        if (busy) return
        notice = null
        val task = scope.launch(start = CoroutineStart.LAZY) {
            var temp: File? = null
            try {
                if (!data.cardPagesCurrent(pages)) {
                    notice = R.string.card_changed
                    return@launch
                }
                // Fully render before CreateDocument can create an empty file in the chosen folder.
                val file = withContext(Dispatchers.IO) {
                    val pdf = CardPdfTemps.create(app.cacheDir)
                    temp = pdf
                    pdf.outputStream().use { CardArtwork(data.renderer, plan, pages, photos).pdf(it) }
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
                temp?.let(CardPdfTemps::release)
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
            CardPdfTemps.release(it)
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
            CardPdfTemps.release(file)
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
                        // A failed/unknown size probe is NOT evidence that this is an empty,
                        // newly created target. Do not open a truncating stream or delete it.
                        val empty = try {
                            uri.scheme == ContentResolver.SCHEME_CONTENT &&
                                resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                                    val column = it.getColumnIndex(OpenableColumns.SIZE)
                                    if (column < 0 || !it.moveToFirst()) false
                                    else when (it.getType(column)) {
                                        android.database.Cursor.FIELD_TYPE_INTEGER -> it.getLong(column) == 0L
                                        // Pending MediaStore files can have a null _size even after
                                        // creation. Require positive evidence from the backing file.
                                        android.database.Cursor.FIELD_TYPE_NULL ->
                                            resolver.openFileDescriptor(uri, "r")?.use { fd -> fd.statSize == 0L } == true
                                        else -> false
                                    }
                                } == true
                        } catch (_: Exception) { false }
                        if (!empty) {
                            notice = R.string.card_check_file
                            return@withContext
                        }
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
                CardPdfTemps.release(file)
                work = null
            }
        }
        work = task
        task.start()
    }
}
