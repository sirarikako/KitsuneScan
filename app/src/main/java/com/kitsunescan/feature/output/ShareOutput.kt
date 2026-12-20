package com.kitsunescan.feature.output

import android.app.Activity
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import com.kitsunescan.R
import com.kitsunescan.core.data.DocumentRow
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.output.ExportProgressEvent
import com.kitsunescan.engine.output.LayoutRules
import com.kitsunescan.engine.output.NativePdfExporter
import com.kitsunescan.engine.output.OutputPage
import com.kitsunescan.engine.renderer.PageRenderer
import com.kitsunescan.engine.renderer.RenderSpec
import com.kitsunescan.feature.importing.ExternalShareActivity
import java.io.File
import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first

internal enum class ShareAction { PDF, IMAGES, GALLERY }

internal data class SharePage(val snapshot: RenderSnapshot, val filename: String)

internal data class ShareContent(val documents: List<DocumentRow>, val pages: List<SharePage>, val skippedEmpty: Int) {
    val containsMock = pages.any { it.snapshot.restoration?.actualBackend == "MOCK" }
    val pdfName = safeOutputName(documents.singleOrNull()?.name ?: "KitsuneScan") + ".pdf"
}

internal suspend fun loadShareContent(
    data: ScanData,
    documents: List<DocumentRow>,
    selected: Set<String>?
): ShareContent {
    val snapshots = if (selected == null) data.documents.outputDocumentSnapshots(documents.map { it.id })
        else data.documents.outputSnapshots(documents.single().id, selected)
    val counts = if (selected == null) snapshots.groupingBy { it.page.documentId }.eachCount()
        else mapOf(documents.single().id to data.documents.observePages(documents.single().id).first().size)
    val names = documents.associate { it.id to it.name }
    val included = documents.filter { it.id in counts }
    return ShareContent(included, snapshots.map {
        val page = it.page
        SharePage(it, pageImageName(names.getValue(page.documentId), page.position + 1, counts.getValue(page.documentId)))
    }, skippedEmpty = documents.size - included.size)
}

internal class ShareFailure(val label: Int) : IllegalStateException()

internal suspend fun writePagePng(renderer: PageRenderer, page: SharePage, stream: OutputStream) {
    val spec = RenderSpec()
    val geometry = page.snapshot.geometry
    if (geometry.width.toLong() * geometry.height > spec.maxPixels) {
        throw ShareFailure(R.string.share_pixel_limit)
    }
    val bitmap = renderer.render(page.snapshot, spec)
    try {
        currentCoroutineContext().ensureActive()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
    } finally {
        bitmap.recycle()
    }
}

internal suspend fun prepareSharedFiles(
    context: Context,
    data: ScanData,
    action: ShareAction,
    content: ShareContent,
    folder: File,
    progress: (Int) -> Unit,
    onEvent: ((ExportProgressEvent) -> Unit)? = null
): Intent {
    val files = when (action) {
        ShareAction.PDF -> {
            val prefs = data.outputPreferences
            val default = prefs.defaultPreset()
            val rules = prefs.presets().firstOrNull { it.name == default }?.rules ?: LayoutRules()
            val target = File(folder, content.pdfName)
            NativePdfExporter(data.renderer).writeTracked(
                pages = content.pages.map { OutputPage(it.snapshot, rules) },
                target = target,
                progress = { done, _ -> progress(done) },
                onEvent = onEvent
            )
            listOf(target)
        }
        ShareAction.IMAGES -> {
            onEvent?.invoke(ExportProgressEvent.Preparing)
            content.pages.mapIndexed { index, page ->
                currentCoroutineContext().ensureActive()
                onEvent?.invoke(
                    ExportProgressEvent.ProcessingPage(
                        activePage = index + 1,
                        completedPages = index,
                        totalPages = content.pages.size
                    )
                )
                // Separate paths preserve filenames even for documents with identical safe names.
                val parent = File(folder, index.toString()).also { check(it.mkdir()) }
                File(parent, page.filename).also { file ->
                    file.outputStream().use { writePagePng(data.renderer, page, it) }
                    progress(index + 1)
                }
            }
        }
        ShareAction.GALLERY -> error("Gallery output uses MediaStore")
    }
    val uris = files.map { FileProvider.getUriForFile(context, context.packageName + ".camera", it) }
    return shareIntent(if (action == ShareAction.PDF) "application/pdf" else "image/png", uris)
}

internal fun Activity.startShareChooser(intent: Intent) {
    val receiver = ComponentName(this, ExternalShareActivity::class.java)
    startActivity(Intent.createChooser(intent, null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(receiver)))
}

internal fun shareIntent(mime: String, uris: List<Uri>): Intent {
    val first = uris.first()
    return Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
        type = mime
        if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, first)
        else putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        clipData = ClipData.newRawUri(null, first).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
