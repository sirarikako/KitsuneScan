package com.kitsunescan.feature.idcard

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.*
import androidx.core.content.FileProvider
import com.kitsunescan.R
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.output.*
import com.kitsunescan.feature.output.*
import kotlinx.coroutines.*
import java.io.File

internal enum class CardAction { SAVE, PNG, PDF, PRINT }

internal suspend fun ScanData.cardPagesCurrent(documentId: String, selected: Map<String, RenderSnapshot>): Boolean {
    val heads = documents.outputSnapshots(documentId, selected.keys)
    return heads.size == selected.size && heads.all { it.revision.id == selected[it.page.id]?.revision?.id }
}

internal suspend fun deliverCard(
    activity: Activity, data: ScanData, action: CardAction, plan: CardPlan,
    snapshots: Map<String, RenderSnapshot>, onSaved: () -> Unit = {}
) {
    val artwork = CardArtwork(data.renderer, plan, snapshots)
    val name = "KitsuneScan-" + System.currentTimeMillis()
    val app = activity.applicationContext
    when (action) {
        CardAction.SAVE -> withContext(Dispatchers.IO) {
            GalleryWriter(app).save(1) { batch ->
                batch.publish("$name.png", onPublished = onSaved) { artwork.png(it) }
            }
        }
        CardAction.PRINT -> {
            val adapter = CardPrintAdapter(app, name, artwork)
            try {
                checkNotNull(activity.getSystemService(PrintManager::class.java)
                    .print(name, adapter, ScanPrintAdapter.attributes(plan.paper)))
            } catch (failure: Exception) {
                adapter.onFinish()
                throw failure
            }
        }
        CardAction.PNG, CardAction.PDF -> {
            var pending: File? = null
            try {
                val intent = withContext(Dispatchers.IO) {
                    recoverShareExportsOnce(app.cacheDir)
                    val folder = createExportFolder(app.cacheDir).also { pending = it }
                    val marker = File(folder, SHARE_INCOMPLETE)
                    check(marker.createNewFile())
                    val pdf = action == CardAction.PDF
                    val file = File(folder, if (pdf) "$name.pdf" else "$name.png")
                    file.outputStream().use { if (pdf) artwork.pdf(it) else artwork.png(it) }
                    ensureActive()
                    val uri = FileProvider.getUriForFile(app, app.packageName + ".camera", file)
                    val prepared = shareIntent(if (pdf) "application/pdf" else "image/png", listOf(uri))
                    check(marker.delete())
                    prepared
                }
                currentCoroutineContext().ensureActive()
                check(!activity.isFinishing && !activity.isDestroyed)
                activity.startShareChooser(intent)
                pending = null // Retain successfully handed-off files under the standard export TTL.
            } finally {
                pending?.let { withContext(NonCancellable + Dispatchers.IO) { it.deleteRecursively() } }
            }
        }
    }
}

internal fun CardPlan.checkPrinter(attributes: PrintAttributes): LayoutProblem? {
    val media = attributes.mediaSize ?: return LayoutProblem.PAPER_CHANGED
    if (!PrintMedia.matches(paper, media)) return LayoutProblem.PAPER_CHANGED
    val m = attributes.minMargins ?: return LayoutProblem.MARGINS
    val area = Margins(m.leftMils * .0254, m.topMils * .0254, m.rightMils * .0254, m.bottomMils * .0254)
    return if (fits(area)) null else LayoutProblem.MARGINS
}

/** Always one sheet. Changing the driver margins must not shift or shrink the slots. */
internal class CardPrintAdapter(private val app: Context, private val name: String,
                               private val artwork: CardArtwork) : PrintDocumentAdapter() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var accepted = false

    override fun onLayout(oldAttributes: PrintAttributes?, newAttributes: PrintAttributes,
        cancellationSignal: CancellationSignal, callback: LayoutResultCallback, extras: Bundle?) =
        onLayout(oldAttributes, newAttributes, cancellationSignal, callback::onLayoutFinished,
            callback::onLayoutFailed, callback::onLayoutCancelled)

    // Android owns the result callback constructors. Keep the exact driver path testable
    // with a real descriptor, cancellation signal, page ranges and PDF renderer.
    internal fun onLayout(oldAttributes: PrintAttributes?, newAttributes: PrintAttributes,
        cancellationSignal: CancellationSignal, finished: (PrintDocumentInfo, Boolean) -> Unit,
        failed: (CharSequence) -> Unit, cancelled: () -> Unit) {
        accepted = false
        if (cancellationSignal.isCanceled) return cancelled()
        val problem = try { artwork.plan.checkPrinter(newAttributes) }
            catch (_: IllegalArgumentException) { LayoutProblem.MARGINS }
        if (problem != null) {
            val label = if (problem == LayoutProblem.PAPER_CHANGED) R.string.card_print_size else R.string.card_no_space
            return failed(app.getString(label))
        }
        accepted = true
        finished(PrintDocumentInfo.Builder("$name.pdf").setPageCount(1)
            .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).build(), oldAttributes != newAttributes)
    }

    override fun onWrite(ranges: Array<out PageRange>, destination: ParcelFileDescriptor,
        cancellationSignal: CancellationSignal, callback: WriteResultCallback) =
        onWrite(ranges, destination, cancellationSignal, callback::onWriteFinished,
            callback::onWriteFailed, callback::onWriteCancelled)

    internal fun onWrite(ranges: Array<out PageRange>, destination: ParcelFileDescriptor,
        cancellationSignal: CancellationSignal, finished: (Array<PageRange>) -> Unit,
        failed: (CharSequence) -> Unit, cancelled: () -> Unit) {
        if (cancellationSignal.isCanceled || !accepted || ranges.none { it.start == 0 }) {
            runCatching { destination.close() }
            if (cancellationSignal.isCanceled) cancelled()
            else failed(app.getString(R.string.output_failed))
            return
        }
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withContext(Dispatchers.IO) {
                    ParcelFileDescriptor.AutoCloseOutputStream(destination).use { artwork.pdf(it) }
                }
                if (cancellationSignal.isCanceled) cancelled()
                else finished(arrayOf(PageRange(0, 0)))
            } catch (_: CancellationException) {
                cancelled()
            } catch (_: Exception) {
                failed(app.getString(R.string.output_failed))
            } catch (_: OutOfMemoryError) {
                failed(app.getString(R.string.card_memory))
            } finally {
                runCatching { destination.close() }
                cancellationSignal.setOnCancelListener(null)
            }
        }
        if (job.isActive) cancellationSignal.setOnCancelListener { job.cancel() }
    }

    override fun onFinish() { scope.cancel() }
}
