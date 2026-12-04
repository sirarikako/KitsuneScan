package com.kitsunescan.engine.output

import android.content.Context
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.*
import kotlinx.coroutines.*
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/** System printer constraints are authoritative; never silently scale strict dimensions. */
class ScanPrintAdapter(
    context:Context,private val name:String,private val exporter:PdfExporter,
    private val pages:List<OutputPage>,private val calibrationRules:LayoutRules?=null
):PrintDocumentAdapter(){
    private val cache=context.applicationContext.cacheDir
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var writing:Job?=null
    private var margins:Margins?=null
    private val count get()=if(calibrationRules!=null)1 else pages.size
    private val rules get()=calibrationRules?:pages.first().rules

    override fun onLayout(oldAttributes:PrintAttributes?,newAttributes:PrintAttributes,
        cancellationSignal:CancellationSignal,callback:LayoutResultCallback,extras:Bundle?){
        margins=null
        if(cancellationSignal.isCanceled){callback.onLayoutCancelled();return}
        try{
            val media=checkNotNull(newAttributes.mediaSize)
            val paper=MmSize(media.widthMils*25.4/1000,media.heightMils*25.4/1000)
            // mil quantization is <= 0.013 mm. Do not change selected layout silently.
            if(abs(paper.width-rules.paper.width)>.06||abs(paper.height-rules.paper.height)>.06)
                throw LayoutException(LayoutProblem.PAPER_CHANGED)
            val m=checkNotNull(newAttributes.minMargins)
            val system=Margins(m.leftMils*25.4/1000,m.topMils*25.4/1000,m.rightMils*25.4/1000,m.bottomMils*25.4/1000)
            if(calibrationRules!=null){
                val safe=rules.margins.atLeast(system)
                require(rules.paper.width-safe.left-safe.right>=115&&rules.paper.height-safe.top-safe.bottom>=115)
            }else{
                require(pages.none{it.snapshot.restoration?.actualBackend=="MOCK"})
                pages.forEach{it.placement(system)}
            }
            margins=system
            callback.onLayoutFinished(PrintDocumentInfo.Builder(name).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(count).build(),oldAttributes!=newAttributes)
        }catch(e:Exception){callback.onLayoutFailed(e.message?:"Invalid print layout")}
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
                if(calibrationRules!=null)exporter.calibration(calibrationRules,file,actual)
                else exporter.write(indices.map{pages[it]},file,actual)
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
            catch(e:Exception){callback.onWriteFailed(e.message?:"Print write failed")}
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
            .setMediaSize(PrintAttributes.MediaSize("KITSUNE_CUSTOM","KitsuneScan",
                (paper.width*1000/25.4).roundToInt(),(paper.height*1000/25.4).roundToInt()))
            .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
            .setColorMode(PrintAttributes.COLOR_MODE_COLOR).build()
    }
}
