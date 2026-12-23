package com.kitsunescan.engine.output

import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.system.ErrnoException
import android.system.OsConstants
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.engine.renderer.PageRenderer
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

// Consent belongs to this output job only. Presets and quick share never inherit it.
data class OutputPage(val snapshot:RenderSnapshot,val rules:LayoutRules,val allowPaperCrop:Boolean=false,
    val allowFitMissing:Boolean=false) {
    // Quick-share presets have no confirmation step and must not silently change scale.
    val usesFit get()=allowFitMissing && rules.originalOnPaper && snapshot.geometry.physicalWidthMm==null
    fun placement(system:Margins=Margins(0.0,0.0,0.0,0.0),region:MmRect?=null):Placement {
        val g=snapshot.geometry
        if(usesFit)return PrintLayout.solve(rules.copy(mode=PrintMode.FIT,keepAspect=true),g.width,g.height,null,system)
        val original=if(rules.mode==PrintMode.ORIGINAL_SIZE)g.physicalWidthMm?.let { MmSize(it,checkNotNull(g.physicalHeightMm)) } else null
        val trusted=g.physicalSource=="USER_CONFIRMED"||g.physicalSource=="PDF"
        return PrintLayout.solve(rules,g.width,g.height,original,system,trusted,region,allowPaperCrop)
    }
}
interface PdfExporter {
    suspend fun write(pages:List<OutputPage>,target:File,systemMargins:Margins=Margins(0.0,0.0,0.0,0.0),
        progress:(Int,Int)->Unit={_,_->})
    suspend fun calibration(rules:LayoutRules,target:File,systemMargins:Margins=Margins(0.0,0.0,0.0,0.0))
}

internal fun isNoSpaceError(error: Throwable): Boolean {
    var cur: Throwable? = error
    while (cur != null) {
        if (cur is ErrnoException && (cur.errno == OsConstants.ENOSPC || cur.errno == OsConstants.EDQUOT)) return true
        val msg = cur.message
        if (msg != null && (msg.contains("ENOSPC", ignoreCase = true) ||
                msg.contains("No space left on device", ignoreCase = true) ||
                msg.contains("EDQUOT", ignoreCase = true) ||
                msg.contains("Disk quota exceeded", ignoreCase = true))
        ) return true
        cur = cur.cause
    }
    return false
}

internal fun displayPageNumber(pages: List<OutputPage>, index: Int, multiple: Boolean): Int =
    if (multiple) index + 1 else pages[index].snapshot.page.position + 1

internal fun pdfErrorLabel(problem: PdfExportProblem): Int = when (problem) {
    PdfExportProblem.PAGE_TOO_LARGE -> com.kitsunescan.R.string.output_pdf_page_too_large
    PdfExportProblem.NO_SPACE -> com.kitsunescan.R.string.output_pdf_no_space
    PdfExportProblem.PAGE_FAILED -> com.kitsunescan.R.string.output_pdf_page_failed
    PdfExportProblem.WRITE_FAILED -> com.kitsunescan.R.string.output_pdf_write_failed
}

internal fun pdfExportMessage(
    context: android.content.Context,
    error: PdfExportException,
    pages: List<OutputPage> = emptyList(),
    multiple: Boolean = false,
    originalPageIndex: Int? = null
): String {
    val label = pdfErrorLabel(error.problem)
    val pageIndex = originalPageIndex ?: error.pageNumber?.minus(1)
    val shownPage = if (pageIndex != null && pageIndex in pages.indices) {
        displayPageNumber(pages, pageIndex, multiple)
    } else error.pageNumber
    return when (error.problem) {
        PdfExportProblem.PAGE_TOO_LARGE, PdfExportProblem.PAGE_FAILED -> {
            if (shownPage != null) {
                val base = context.getString(label, shownPage)
                if (multiple) "$base ${context.getString(com.kitsunescan.R.string.output_merged_page_note)}" else base
            } else context.getString(com.kitsunescan.R.string.output_failed)
        }
        PdfExportProblem.NO_SPACE, PdfExportProblem.WRITE_FAILED -> context.getString(label)
    }
}

internal sealed interface ExportProgressEvent {
    data object Preparing : ExportProgressEvent
    data class ProcessingPage(val activePage: Int, val completedPages: Int, val totalPages: Int) : ExportProgressEvent
    data object FinalizingPdf : ExportProgressEvent
    data object FinalizingZip : ExportProgressEvent
}

internal inline fun writeFileAtomically(
    target: File,
    checkActive: () -> Unit = {},
    noinline onCommitNanos: ((Long) -> Unit)? = null,
    write: (BufferedOutputStream) -> Unit
) {
    val parent = target.absoluteFile.parentFile ?: throw PdfExportException(PdfExportProblem.WRITE_FAILED)
    if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
        throw PdfExportException(PdfExportProblem.WRITE_FAILED)
    }
    val temp = try {
        File.createTempFile(".ks-pdf-", ".tmp", parent)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw PdfExportException(if (isNoSpaceError(e)) PdfExportProblem.NO_SPACE else PdfExportProblem.WRITE_FAILED, cause = e)
    }
    var committed = false
    var commitNanos = 0L
    val measureCommit = onCommitNanos != null
    try {
        FileOutputStream(temp).use { fos ->
            val buffered = BufferedOutputStream(fos, 64 * 1024)
            write(buffered)
            checkActive()
            try {
                val t0 = if (measureCommit) PrintPerfLog.nowNanos() else 0L
                buffered.flush()
                fos.fd.sync()
                if (measureCommit) commitNanos += (PrintPerfLog.nowNanos() - t0).coerceAtLeast(0L)
            } catch (e: CancellationException) {
                throw e
            } catch (e: PdfExportException) {
                throw e
            } catch (e: Exception) {
                throw PdfExportException(if (isNoSpaceError(e)) PdfExportProblem.NO_SPACE else PdfExportProblem.WRITE_FAILED, cause = e)
            }
        }
        checkActive()
        try {
            val t0 = if (measureCommit) PrintPerfLog.nowNanos() else 0L
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            if (measureCommit) commitNanos += (PrintPerfLog.nowNanos() - t0).coerceAtLeast(0L)
            committed = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw PdfExportException(if (isNoSpaceError(e)) PdfExportProblem.NO_SPACE else PdfExportProblem.WRITE_FAILED, cause = e)
        }
    } finally {
        if (measureCommit) onCommitNanos.invoke(commitNanos)
        if (!committed) temp.delete()
    }
}

/**
 * Streams rasterized pages one at a time via [StreamingPdfWriter] into a sibling temp file,
 * then atomically replaces [target] so failures never corrupt an existing file.
 * Keeps calibration() on Android's vector [PdfDocument].
 */
class NativePdfExporter(private val renderer:PageRenderer):PdfExporter {
    override suspend fun write(pages:List<OutputPage>,target:File,systemMargins:Margins,progress:(Int,Int)->Unit)=
        writeTracked(pages, target, systemMargins, progress, onEvent = null, perfSink = null)

    internal suspend fun writeTracked(
        pages: List<OutputPage>,
        target: File,
        systemMargins: Margins = Margins(0.0, 0.0, 0.0, 0.0),
        progress: (Int, Int) -> Unit = { _, _ -> },
        onEvent: ((ExportProgressEvent) -> Unit)? = null,
        perfSink: PrintWritePerfSink? = null,
        forPrint: Boolean = false
    ) = withContext(Dispatchers.IO) {
        require(pages.isNotEmpty())
        require(pages.none{it.snapshot.restoration?.actualBackend=="MOCK"}){"Mock results cannot be exported"}
        onEvent?.invoke(ExportProgressEvent.Preparing)
        val placements=pages.indices.map{SheetLayout.placement(pages,it,systemMargins)}
        val rules=pages.first().rules
        val per=rules.perSheet.count
        val sheets=SheetLayout.sheetCount(pages.size,rules)
        val grid=if(per>1)SheetLayout.grid(rules,systemMargins) else null
        val ctx=coroutineContext
        val measurePerf=perfSink!=null
        var finalizeNanos=0L
        try {
            writeFileAtomically(
                target,
                checkActive = { ctx.ensureActive() },
                onCommitNanos = if (measurePerf) { nanos -> finalizeNanos += nanos } else null
            ) { buffered ->
            val pdf=StreamingPdfWriter(buffered)
            try {
                val t0=if(measurePerf) PrintPerfLog.nowNanos() else 0L
                pdf.begin()
                if(measurePerf) finalizeNanos+=(PrintPerfLog.nowNanos()-t0).coerceAtLeast(0L)
            }
            catch (e: CancellationException) { throw e }
            catch (e: PdfExportException) { throw e }
            catch (e: Exception) {
                throw PdfExportException(if(isNoSpaceError(e)) PdfExportProblem.NO_SPACE else PdfExportProblem.WRITE_FAILED, cause=e)
            }
            for(sheetIndex in 0 until sheets){
                ctx.ensureActive()
                val upright=!forPrint && per==1 && placements[sheetIndex*per].clockwise
                val paper=if(upright)rules.paper.landscape() else rules.paper
                val sheet=pdf.startSheet(paper.width,paper.height)
                for(i in sheetIndex*per until minOf(pages.size,(sheetIndex+1)*per)){
                    ctx.ensureActive()
                    val placement=if(upright)placements[i].upright(rules.paper) else placements[i]
                    // N-up cells are rendered at 300 DPI of placed size (downscale only); 1-up keeps full source resolution.
                    val spec=if(per>1)RenderSpec(maxEdge=(maxOf(placement.image.width,placement.image.height)/25.4*300.0).roundToInt().coerceAtLeast(64)) else RenderSpec()
                    val g=pages[i].snapshot.geometry
                    val pageNo=i+1
                    onEvent?.invoke(ExportProgressEvent.ProcessingPage(activePage=pageNo,completedPages=i,totalPages=pages.size))
                    try { spec.size(g.width,g.height) }
                    catch (e: IllegalArgumentException) {
                        throw PdfExportException(PdfExportProblem.PAGE_TOO_LARGE,pageNumber=pageNo,cause=e)
                    }
                    perfSink?.onRenderStarted(i)
                    val renderStart=if(measurePerf) PrintPerfLog.nowNanos() else 0L
                    val bmp=try {
                        renderer.render(pages[i].snapshot,spec)
                    } catch (e: CancellationException) { throw e }
                    catch (e: PdfExportException) { throw e }
                    catch (e: IllegalArgumentException) {
                        val problem=if(e.message?.contains("budget",ignoreCase=true)==true) PdfExportProblem.PAGE_TOO_LARGE else PdfExportProblem.PAGE_FAILED
                        throw PdfExportException(problem,pageNumber=pageNo,cause=e)
                    } catch (e: Exception) {
                        throw PdfExportException(if(isNoSpaceError(e)) PdfExportProblem.NO_SPACE else PdfExportProblem.PAGE_FAILED,pageNumber=pageNo,cause=e)
                    }
                    val renderEnd=if(measurePerf) PrintPerfLog.nowNanos() else 0L
                    try {
                        perfSink?.onRendered(i,bmp.width,bmp.height,(renderEnd-renderStart).coerceAtLeast(0L)/1_000_000L)
                        val imageRect=pdfRect(placement.image)
                        val clipRect=if(placement.clip) pdfRect(placement.safe) else null
                        val encodeStart=if(measurePerf) PrintPerfLog.nowNanos() else 0L
                        var encoded=false
                        try {
                            sheet.drawImage(BitmapRgbRaster(bmp),imageRect,clipRect,clockwise=placement.clockwise){ ctx.ensureActive() }
                            encoded=true
                        } finally {
                            perfSink?.onEncodeFinished(i,(PrintPerfLog.nowNanos()-encodeStart).coerceAtLeast(0L)/1_000_000L,encoded)
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: PdfExportException) { throw e }
                    catch (e: Exception) {
                        throw PdfExportException(if(isNoSpaceError(e)) PdfExportProblem.NO_SPACE else PdfExportProblem.WRITE_FAILED,pageNumber=pageNo,cause=e)
                    } finally { bmp.recycle() }
                    progress(pageNo,pages.size)
                    if(pageNo==pages.size) onEvent?.invoke(ExportProgressEvent.FinalizingPdf)
                }
                try {
                    val t0=if(measurePerf) PrintPerfLog.nowNanos() else 0L
                    if(rules.dividers&&grid!=null){
                        sheet.drawDividers(grid.dividers.map{PdfLine(pt(it.left),pt(it.top),pt(it.right),pt(it.bottom))})
                    }
                    sheet.finishSheet()
                    if(measurePerf) finalizeNanos+=(PrintPerfLog.nowNanos()-t0).coerceAtLeast(0L)
                } catch (e: CancellationException) { throw e }
                catch (e: PdfExportException) { throw e }
                catch (e: Exception) {
                    throw PdfExportException(if(isNoSpaceError(e)) PdfExportProblem.NO_SPACE else PdfExportProblem.WRITE_FAILED, cause=e)
                }
            }
            ctx.ensureActive()
            onEvent?.invoke(ExportProgressEvent.FinalizingPdf)
            try {
                val t0=if(measurePerf) PrintPerfLog.nowNanos() else 0L
                pdf.finish()
                if(measurePerf) finalizeNanos+=(PrintPerfLog.nowNanos()-t0).coerceAtLeast(0L)
            }
            catch (e: CancellationException) { throw e }
            catch (e: PdfExportException) { throw e }
            catch (e: Exception) {
                throw PdfExportException(if(isNoSpaceError(e)) PdfExportProblem.NO_SPACE else PdfExportProblem.WRITE_FAILED, cause=e)
            }
            }
        } finally {
            if (measurePerf) perfSink?.onFinalize(finalizeNanos / 1_000_000L)
        }
    }

    override suspend fun calibration(rules:LayoutRules,target:File,systemMargins:Margins)=
        calibrationTracked(rules, target, systemMargins, onEvent = null, perfSink = null)

    internal suspend fun calibrationTracked(
        rules: LayoutRules,
        target: File,
        systemMargins: Margins = Margins(0.0, 0.0, 0.0, 0.0),
        onEvent: ((ExportProgressEvent) -> Unit)? = null,
        perfSink: PrintWritePerfSink? = null
    ) = withContext(Dispatchers.IO) {
        val layout=CalibrationLayout(rules,systemMargins)
        require(layout.canDraw){"Calibration needs a 115 × 115 mm safe area"}
        onEvent?.invoke(ExportProgressEvent.FinalizingPdf)
        val measurePerf=perfSink!=null
        val pdf=PdfDocument()
        try {
            val wPt=PrintLayout.points(rules.paper.width).roundToInt()
            val hPt=PrintLayout.points(rules.paper.height).roundToInt()
            val drawStart=if(measurePerf) PrintPerfLog.nowNanos() else 0L
            val page=pdf.startPage(PdfDocument.PageInfo.Builder(wPt,hPt,1).create())
            try {
                CalibrationArtwork.draw(page.canvas,layout)
            }finally{pdf.finishPage(page)}
            val drawEnd=if(measurePerf) PrintPerfLog.nowNanos() else 0L
            val writeStart=if(measurePerf) PrintPerfLog.nowNanos() else 0L
            FileOutputStream(target).use{pdf.writeTo(it);it.fd.sync()}
            if(measurePerf){
                val writeEnd=PrintPerfLog.nowNanos()
                perfSink?.onEncodeFinished(0,(drawEnd-drawStart).coerceAtLeast(0L)/1_000_000L,true)
                perfSink?.onFinalize((writeEnd-writeStart).coerceAtLeast(0L)/1_000_000L)
            }
        }catch(e:Throwable){target.delete();throw e}
        finally{pdf.close()}
    }
    private fun pt(mm:Double)=PrintLayout.points(mm)
    private fun pdfRect(r:MmRect)=PdfRect(pt(r.left),pt(r.top),pt(r.right),pt(r.bottom))

    private class BitmapRgbRaster(private val bitmap:Bitmap):RgbRaster{
        override val width:Int get()=bitmap.width
        override val height:Int get()=bitmap.height
        override fun readRows(startY:Int,rowCount:Int,dest:IntArray){
            bitmap.getPixels(dest,0,width,0,startY,width,rowCount)
        }
    }
}

class ImageExporter(private val renderer:PageRenderer) {
    /** Single PNG or ordered ZIP of PNGs; no JPEG recompression. */
    suspend fun write(pages:List<RenderSnapshot>,target:File,progress:(Int,Int)->Unit={_,_->})=
        writeTracked(pages, target, progress, onEvent = null)

    internal suspend fun writeTracked(
        pages: List<RenderSnapshot>,
        target: File,
        progress: (Int, Int) -> Unit = { _, _ -> },
        onEvent: ((ExportProgressEvent) -> Unit)? = null
    ) = withContext(Dispatchers.IO) {
        require(pages.isNotEmpty())
        require(pages.none{it.restoration?.actualBackend=="MOCK"}){"Mock results cannot be exported"}
        onEvent?.invoke(ExportProgressEvent.Preparing)
        try {
            if(pages.size==1){
                onEvent?.invoke(ExportProgressEvent.ProcessingPage(activePage=1,completedPages=0,totalPages=1))
                val bmp=renderer.render(pages.single(),RenderSpec())
                try{
                    FileOutputStream(target).use{
                        check(bmp.compress(Bitmap.CompressFormat.PNG,100,it))
                        it.fd.sync()
                    }
                }
                finally{bmp.recycle()}
                progress(1,1)
            }else{
                FileOutputStream(target).use{file->
                    ZipOutputStream(file).use{zip->
                        pages.forEachIndexed{i,snap->
                            coroutineContext.ensureActive()
                            onEvent?.invoke(ExportProgressEvent.ProcessingPage(activePage=i+1,completedPages=i,totalPages=pages.size))
                            val bmp=renderer.render(snap,RenderSpec())
                            try{
                                zip.putNextEntry(ZipEntry("page-%04d.png".format(java.util.Locale.ROOT,i+1)))
                                check(bmp.compress(Bitmap.CompressFormat.PNG,100,zip))
                                zip.closeEntry()
                            }finally{bmp.recycle()}
                            progress(i+1,pages.size)
                        }
                        onEvent?.invoke(ExportProgressEvent.FinalizingZip)
                        zip.finish();file.fd.sync()
                    }
                }
            }
            Unit
        }catch(e:Throwable){target.delete();throw e}
    }
}
