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
    private val count get()=if(calibrationRules!=null)1 else SheetLayout.sheetCount(pages.size,pages.first().rules)
    private val rules get()=calibrationRules?:pages.first().rules

    override fun onLayout(oldAttributes:PrintAttributes?,newAttributes:PrintAttributes,
        cancellationSignal:CancellationSignal,callback:LayoutResultCallback,extras:Bundle?){
        margins=null
        if(cancellationSignal.isCanceled){callback.onLayoutCancelled();return}
        try{
            val media=checkNotNull(newAttributes.mediaSize)
            val paper=rules.paper
            if(!PrintMedia.matches(paper,media)){
                callback.onLayoutFailed(app.getString(R.string.output_print_paper_mismatch,
                    paper.width,paper.height,media.widthMils*25.4/1000,media.heightMils*25.4/1000))
                return
            }
            val m=checkNotNull(newAttributes.minMargins)
            val system=Margins(m.leftMils*25.4/1000,m.topMils*25.4/1000,m.rightMils*25.4/1000,m.bottomMils*25.4/1000)
            if(calibrationRules!=null){
                if(!CalibrationLayout(rules,system).canDraw){
                    callback.onLayoutFailed(app.getString(R.string.output_calibration_system_margins))
                    return
                }
            }else{
                require(pages.none{it.snapshot.restoration?.actualBackend=="MOCK"})
                pages.indices.forEach{SheetLayout.placement(pages,it,system)}
                if(pages.first().rules.perSheet!=PagesPerSheet.ONE)SheetLayout.grid(pages.first().rules,system)
            }
            margins=system
            callback.onLayoutFinished(PrintDocumentInfo.Builder(name).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(count).build(),oldAttributes!=newAttributes)
        }catch(e:LayoutException){callback.onLayoutFailed(app.getString(problemLabel(e.problem)))}
        catch(_:Exception){callback.onLayoutFailed(app.getString(R.string.output_failed))}
    }

    override fun onWrite(ranges:Array<out PageRange>,destination:ParcelFileDescriptor,
        cancellationSignal:CancellationSignal,callback:WriteResultCallback){
        val actual=margins
        val indices=(0 until count).filter{i->ranges.any{i in it.start..it.end}}
        if(cancellationSignal.isCanceled){destination.close();callback.onWriteCancelled();return}
        if(actual==null||indices.isEmpty()){destination.close();callback.onWriteFailed("No valid layout or page range");return}
        if(writing?.isActive==true){destination.close();callback.onWriteFailed("Previous write still active");return}
        writing=scope.launch(start=CoroutineStart.UNDISPATCHED){
            var temp:File?=null
            try{
                temp=withContext(Dispatchers.IO){File.createTempFile("print-", ".pdf",cache)}
                val file=checkNotNull(temp)
                val selection=if(calibrationRules!=null) SelectedPrintPages(emptyList(),emptyList())
                else selectSheetPages(pages,indices)
                try{
                    if(calibrationRules!=null)exporter.calibration(calibrationRules,file,actual)
                    else exporter.write(selection.pages,file,actual)
                }catch(e:PdfExportException){
                    callback.onWriteFailed(printWriteErrorMessage(app,pages,selection,e))
                    return@launch
                }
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
                if(cancellationSignal.isCanceled)callback.onWriteCancelled()
                else callback.onWriteFinished(indices.map{PageRange(it,it)}.toTypedArray())
            }catch(e:CancellationException){callback.onWriteCancelled()}
            catch(e:Exception){callback.onWriteFailed(if(isNoSpaceError(e))app.getString(R.string.output_no_space) else e.message?:app.getString(R.string.output_failed))}
            finally{
                runCatching{destination.close()};temp?.delete()
                cancellationSignal.setOnCancelListener(null)
            }
        }
        val job=writing
        if(job?.isActive==true)cancellationSignal.setOnCancelListener{job.cancel()}
    }
    override fun onFinish(){scope.cancel()}
    companion object{
        fun attributes(paper:MmSize):PrintAttributes=PrintAttributes.Builder()
            .setMediaSize(PrintMedia.request(paper))
            .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
            .setColorMode(PrintAttributes.COLOR_MODE_COLOR).build()
    }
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
