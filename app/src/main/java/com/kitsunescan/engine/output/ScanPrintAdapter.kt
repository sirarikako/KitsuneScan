package com.kitsunescan.engine.output

import android.content.Context
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.*
import com.kitsunescan.R
import kotlinx.coroutines.*
import java.io.File

/** System printer constraints are authoritative; never silently scale strict dimensions. */
class ScanPrintAdapter(
    context:Context,private val name:String,private val exporter:PdfExporter,
    private val pages:List<OutputPage>,private val calibrationRules:LayoutRules?=null,
    private val problemLabel:(LayoutProblem)->Int
):PrintDocumentAdapter(){
    private val app=context.applicationContext
    private val cache=app.cacheDir
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var writing:Job?=null
    private var margins:Margins?=null
    private var perf:PrintPerfSession?=PrintPerfLog.createSession(
        pageCount=if(calibrationRules!=null)1 else pages.size,
        perSheet=if(calibrationRules!=null)1 else pages.first().rules.perSheet.count,
        sheetCount=count
    )
    private val count get()=if(calibrationRules!=null)1 else SheetLayout.sheetCount(pages.size,pages.first().rules)
    private val rules get()=calibrationRules?:pages.first().rules

    private fun layoutKey(system: Margins): PrintLayoutKey {
        val effective = if (calibrationRules == null && rules.originalOnPaper && pages.none { it.usesFit }) Margins(0.0,0.0,0.0,0.0) else system
        return buildLayoutKey(rules, effective, if (calibrationRules != null) 1 else pages.size, count)
    }

    internal fun setPerfSessionForTest(session:PrintPerfSession?){perf=session}

    override fun onStart(){
        super.onStart()
        perf?.onStart()
    }

    override fun onLayout(oldAttributes:PrintAttributes?,newAttributes:PrintAttributes,
        cancellationSignal:CancellationSignal,callback:LayoutResultCallback,extras:Bundle?)=
        handleLayout(oldAttributes,newAttributes,cancellationSignal,
            callback::onLayoutFinished,callback::onLayoutFailed,callback::onLayoutCancelled)

    internal fun handleLayout(
        oldAttributes:PrintAttributes?,newAttributes:PrintAttributes,
        cancellationSignal:CancellationSignal,
        finished:(PrintDocumentInfo,Boolean)->Unit,
        failed:(CharSequence)->Unit,
        cancelled:()->Unit
    ){
        val session=perf
        val layoutStart=if(session!=null) PrintPerfLog.nowNanos() else 0L
        val oldSnap=if(session!=null) oldAttributes?.toPerfSnapshot() else null
        val newSnap=if(session!=null) newAttributes.toPerfSnapshot() else null
        // Preserve existing contract behavior until real-device logs confirm changed() optimization.
        val returnedChanged=oldAttributes!=newAttributes
        fun logLayout(key:PrintLayoutKey?,status:String){
            if(session!=null&&newSnap!=null){
                val ms=((PrintPerfLog.nowNanos()-layoutStart).coerceAtLeast(0L))/1_000_000L
                session.onLayout(oldSnap,newSnap,key,returnedChanged,ms,status)
            }
        }
        margins=null
        if(cancellationSignal.isCanceled){
            logLayout(null,"CANCELLED")
            cancelled()
            return
        }
        try{
            val media=checkNotNull(newAttributes.mediaSize)
            val paper=rules.paper
            if(!PrintMedia.matches(paper,media)){
                logLayout(null,"FAILED_PAPER_MISMATCH")
                failed(app.getString(R.string.output_print_paper_mismatch,
                    paper.width,paper.height,media.widthMils*25.4/1000,media.heightMils*25.4/1000))
                return
            }
            val m=checkNotNull(newAttributes.minMargins)
            val system=Margins(m.leftMils*25.4/1000,m.topMils*25.4/1000,m.rightMils*25.4/1000,m.bottomMils*25.4/1000)
            if(calibrationRules!=null){
                if(!CalibrationLayout(rules,system).canDraw){
                    logLayout(null,"FAILED_MARGINS")
                    failed(app.getString(R.string.output_calibration_system_margins))
                    return
                }
            }else{
                require(pages.none{it.snapshot.restoration?.actualBackend=="MOCK"})
                pages.indices.forEach{SheetLayout.placement(pages,it,system)}
                if(pages.first().rules.perSheet!=PagesPerSheet.ONE)SheetLayout.grid(pages.first().rules,system)
            }
            margins=system
            val layoutKey=if(session!=null) layoutKey(system) else null
            logLayout(layoutKey,"OK")
            finished(PrintDocumentInfo.Builder(name).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(count).build(),returnedChanged)
        }catch(e:LayoutException){
            logLayout(null,"FAILED_${e.problem.name}")
            failed(app.getString(problemLabel(e.problem)))
        }catch(_:Exception){
            logLayout(null,"FAILED_ERROR")
            failed(app.getString(R.string.output_failed))
        }
    }

    override fun onWrite(ranges:Array<out PageRange>,destination:ParcelFileDescriptor,
        cancellationSignal:CancellationSignal,callback:WriteResultCallback)=
        handleWrite(ranges,destination,cancellationSignal,
            callback::onWriteFinished,callback::onWriteFailed,callback::onWriteCancelled)

    internal fun handleWrite(
        ranges:Array<out PageRange>,destination:ParcelFileDescriptor,
        cancellationSignal:CancellationSignal,
        finished:(Array<PageRange>)->Unit,
        failed:(CharSequence)->Unit,
        cancelled:()->Unit
    ){
        val session=perf
        val actual=margins
        val indices=(0 until count).filter{i->ranges.any{i in it.start..it.end}}
        val selection=if(calibrationRules!=null) SelectedPrintPages(emptyList(),emptyList())
            else selectSheetPages(pages,indices)
        val layoutKey=if(session!=null&&actual!=null) layoutKey(actual) else null
        val logicalIndices=if(calibrationRules!=null) listOf(0) else selection.originalIndices
        val hadActive=writing?.isActive==true
        val handle=session?.beginWrite(
            rangesText=formatAndroidPageRanges(ranges),
            sheetIndices=indices,
            logicalPageIndices=logicalIndices,
            layoutKey=layoutKey,
            hadActiveWrite=hadActive,
            calibration=calibrationRules!=null
        )
        if(cancellationSignal.isCanceled){
            handle?.let{session.finishWrite(it,PrintWriteResult.CANCELLED)}
            destination.close()
            cancelled()
            return
        }
        if(actual==null||indices.isEmpty()){
            handle?.let{session.finishWrite(it,PrintWriteResult.REJECTED_INVALID)}
            destination.close()
            failed("No valid layout or page range")
            return
        }
        if(hadActive){
            handle?.let{session.finishWrite(it,PrintWriteResult.REJECTED_ACTIVE)}
            destination.close()
            failed("Previous write still active")
            return
        }
        writing=scope.launch(start=CoroutineStart.UNDISPATCHED){
            var temp:File?=null
            var result=PrintWriteResult.FAILED
            var callbackRangesText="none"
            var fileBytes=0L
            try{
                temp=withContext(Dispatchers.IO){File.createTempFile("print-", ".pdf",cache)}
                val file=checkNotNull(temp)
                try{
                    if(calibrationRules!=null){
                        if(exporter is NativePdfExporter)exporter.calibrationTracked(calibrationRules,file,actual,perfSink=handle)
                        else exporter.calibration(calibrationRules,file,actual)
                    }else{
                        if(exporter is NativePdfExporter)exporter.writeTracked(selection.pages,file,actual,perfSink=handle,forPrint=true)
                        else exporter.write(selection.pages,file,actual)
                    }
                }catch(e:PdfExportException){
                    result=PrintWriteResult.FAILED
                    failed(printWriteErrorMessage(app,pages,selection,e))
                    return@launch
                }
                fileBytes=file.length()
                val copyStart=if(handle!=null) PrintPerfLog.nowNanos() else 0L
                withContext(Dispatchers.IO){
                    file.inputStream().use{input->
                        ParcelFileDescriptor.AutoCloseOutputStream(destination).use{out->
                            val bytes=ByteArray(64*1024)
                            while(true){
                                ensureActive()
                                val n=input.read(bytes);if(n<0)break
                                out.write(bytes,0,n)
                            }
                        }
                    }
                }
                if(handle!=null)handle.recordCopy(((PrintPerfLog.nowNanos()-copyStart).coerceAtLeast(0L))/1_000_000L)
                if(cancellationSignal.isCanceled){
                    result=PrintWriteResult.CANCELLED
                    cancelled()
                }else{
                    val outRanges=indices.map{PageRange(it,it)}.toTypedArray()
                    result=PrintWriteResult.SUCCESS
                    callbackRangesText=PrintPerfSession.formatIndexRanges(indices)
                    finished(outRanges)
                }
            }catch(e:CancellationException){
                result=PrintWriteResult.CANCELLED
                cancelled()
            }catch(e:Exception){
                result=PrintWriteResult.FAILED
                failed(if(isNoSpaceError(e))app.getString(R.string.output_no_space) else e.message?:app.getString(R.string.output_failed))
            }finally{
                handle?.let{session.finishWrite(it,result,callbackRangesText,fileBytes)}
                runCatching{destination.close()};temp?.delete()
                cancellationSignal.setOnCancelListener(null)
            }
        }
        val job=writing
        if(job?.isActive==true)cancellationSignal.setOnCancelListener{job.cancel()}
    }
    override fun onFinish(){
        scope.cancel()
        perf?.onFinish()
    }
    companion object{
        fun attributes(paper:MmSize):PrintAttributes=PrintAttributes.Builder()
            .setMediaSize(PrintMedia.request(paper))
            .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
            .setColorMode(PrintAttributes.COLOR_MODE_COLOR).build()
    }
}

private fun buildLayoutKey(rules:LayoutRules,system:Margins,pageCount:Int,sheetCount:Int)=PrintLayoutKey(
    paperWidthMm=rules.paper.width,
    paperHeightMm=rules.paper.height,
    systemLeftMm=system.left,
    systemTopMm=system.top,
    systemRightMm=system.right,
    systemBottomMm=system.bottom,
    perSheet=rules.perSheet.count,
    order=rules.order.name,
    gutterMm=rules.gutter,
    dividers=rules.dividers,
    mode=rules.mode.name,
    pageCount=pageCount,
    sheetCount=sheetCount
)

private fun PrintAttributes.toPerfSnapshot():PrintAttrSnapshot{
    val media=mediaSize
    val wMm=media?.widthMils?.let{it*25.4/1000.0}
    val hMm=media?.heightMils?.let{it*25.4/1000.0}
    val orientation=when{
        wMm==null||hMm==null->"?"
        wMm>hMm->"L"
        wMm<hMm->"P"
        else->"S"
    }
    val color=when(colorMode){
        PrintAttributes.COLOR_MODE_COLOR->"COLOR"
        PrintAttributes.COLOR_MODE_MONOCHROME->"MONO"
        else->"UNKNOWN"
    }
    val duplex=when(duplexMode){
        PrintAttributes.DUPLEX_MODE_NONE->"NONE"
        PrintAttributes.DUPLEX_MODE_LONG_EDGE->"LONG"
        PrintAttributes.DUPLEX_MODE_SHORT_EDGE->"SHORT"
        else->"UNKNOWN"
    }
    val m=minMargins
    val r=resolution
    return PrintAttrSnapshot(
        widthMm=wMm,heightMm=hMm,orientation=orientation,
        leftMils=m?.leftMils,topMils=m?.topMils,rightMils=m?.rightMils,bottomMils=m?.bottomMils,
        hDpi=r?.horizontalDpi,vDpi=r?.verticalDpi,
        colorMode=color,duplexMode=duplex
    )
}

private fun formatAndroidPageRanges(ranges:Array<out PageRange>):String{
    if(ranges.isEmpty())return "[]"
    return "[${ranges.joinToString(","){r->
        when{
            r==PageRange.ALL_PAGES->"ALL_PAGES"
            r.start==r.end->"${r.start}"
            else->"${r.start}..${r.end}"
        }
    }}]"
}

internal data class SelectedPrintPages(
    val pages:List<OutputPage>,
    /** Maps each index in [pages] back to its index in the full print job list before range filtering. */
    val originalIndices:List<Int>
){
    fun originalIndexOf(errorPageNumber:Int?):Int?{
        val subsetIndex=errorPageNumber?.minus(1)?:return null
        return originalIndices.getOrNull(subsetIndex)
    }
}

internal fun selectSheetPages(pages:List<OutputPage>,sheetIndices:List<Int>):SelectedPrintPages{
    if(pages.isEmpty()||sheetIndices.isEmpty())return SelectedPrintPages(emptyList(),emptyList())
    val n=pages.first().rules.perSheet.count
    val pickedIndices=sheetIndices.sorted().distinct().flatMap{sheet->
        if(sheet<0) return@flatMap emptyList()
        val start=sheet.toLong()*n
        if(start<pages.size) (start.toInt() until minOf(pages.size.toLong(),start+n).toInt()).toList()
        else emptyList()
    }
    return SelectedPrintPages(pickedIndices.map{pages[it]},pickedIndices)
}

internal fun selectedSheetPages(pages:List<OutputPage>,sheetIndices:List<Int>):List<OutputPage> =
    selectSheetPages(pages,sheetIndices).pages

internal fun printWriteErrorMessage(
    context:Context,
    allPages:List<OutputPage>,
    selection:SelectedPrintPages,
    error:PdfExportException
):String{
    val mappedIndex=selection.originalIndexOf(error.pageNumber)
    if(error.pageNumber!=null&&mappedIndex==null&&
        (error.problem==PdfExportProblem.PAGE_TOO_LARGE||error.problem==PdfExportProblem.PAGE_FAILED)
    ){
        return context.getString(com.kitsunescan.R.string.output_failed)
    }
    val multi=allPages.map{it.snapshot.page.documentId}.distinct().size>1
    return pdfExportMessage(
        context,
        error,
        allPages,
        multiple=multi,
        originalPageIndex=mappedIndex
    )
}
