package com.kitsunescan.engine.output

import android.graphics.*
import android.graphics.pdf.PdfDocument
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.engine.renderer.PageRenderer
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

data class OutputPage(val snapshot:RenderSnapshot,val rules:LayoutRules) {
    fun placement(system:Margins=Margins(0.0,0.0,0.0,0.0)):Placement {
        val g=snapshot.geometry
        val original=if(rules.mode==PrintMode.ORIGINAL_SIZE)g.physicalWidthMm?.let { MmSize(it,checkNotNull(g.physicalHeightMm)) } else null
        return PrintLayout.solve(rules,g.width,g.height,original,system)
    }
}
interface PdfExporter {
    suspend fun write(pages:List<OutputPage>,target:File,systemMargins:Margins=Margins(0.0,0.0,0.0,0.0),
        progress:(Int,Int)->Unit={_,_->})
    suspend fun calibration(rules:LayoutRules,target:File,systemMargins:Margins=Margins(0.0,0.0,0.0,0.0))
}

/** Provisional native raster backend. Keeps exact placement in points; page MediaBox is integer points. */
class NativePdfExporter(private val renderer:PageRenderer):PdfExporter {
    override suspend fun write(pages:List<OutputPage>,target:File,systemMargins:Margins,progress:(Int,Int)->Unit)=withContext(Dispatchers.IO){
        require(pages.isNotEmpty())
        require(pages.none{it.snapshot.restoration?.actualBackend=="MOCK"}){"Mock results cannot be exported"}
        val placements=pages.map{it.placement(systemMargins)}
        // Native PdfDocument may retain page resources until writeTo. Do not silently downsample.
        require(pages.sumOf{it.snapshot.geometry.width.toLong()*it.snapshot.geometry.height}<=120_000_000L){
            "PDF exceeds initial 120 MP batch budget; export fewer pages"
        }
        val pdf=PdfDocument()
        try {
            pages.forEachIndexed { i,item ->
                coroutineContext.ensureActive()
                val bmp=renderer.render(item.snapshot,RenderSpec())
                try {
                    val paper=item.rules.paper
                    val page=pdf.startPage(PdfDocument.PageInfo.Builder(
                        PrintLayout.points(paper.width).roundToInt(),PrintLayout.points(paper.height).roundToInt(),i+1).create())
                    try {
                        val canvas=page.canvas
                        canvas.drawColor(Color.WHITE)
                        val placement=placements[i]
                        canvas.save()
                        if(placement.clip)canvas.clipRect(rect(placement.safe))
                        canvas.drawBitmap(bmp,null,rect(placement.image),Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
                        canvas.restore()
                    } finally { pdf.finishPage(page) }
                } finally { bmp.recycle() }
                progress(i+1,pages.size)
            }
            coroutineContext.ensureActive()
            FileOutputStream(target).use { out -> pdf.writeTo(out);out.fd.sync() }
        } catch(e:Throwable) {target.delete();throw e}
        finally {pdf.close()}
    }

    override suspend fun calibration(rules:LayoutRules,target:File,systemMargins:Margins)=withContext(Dispatchers.IO){
        val m=rules.margins.atLeast(systemMargins)
        val safe=MmRect(m.left,m.top,rules.paper.width-m.right,rules.paper.height-m.bottom)
        require(safe.width>=115 && safe.height>=115){"Calibration needs a 115 × 115 mm safe area"}
        val pdf=PdfDocument()
        try {
            val page=pdf.startPage(PdfDocument.PageInfo.Builder(PrintLayout.points(rules.paper.width).roundToInt(),
                PrintLayout.points(rules.paper.height).roundToInt(),1).create())
            try {
                val c=page.canvas
                val p=Paint(Paint.ANTI_ALIAS_FLAG).apply{color=Color.BLACK;strokeWidth=.6f; textSize=9f}
                fun line(x:Double,y:Double,x2:Double,y2:Double){c.drawLine(pt(x),pt(y),pt(x2),pt(y2),p)}
                fun text(s:String,x:Double,y:Double){c.drawText(s,pt(x),pt(y),p)}
                val x=safe.left+5;val y=safe.top+5
                line(x,y,x+100,y);line(x,y,x,y+100)
                for(i in 0..100 step 5){
                    val tick=if(i%10==0)3.0 else 1.5
                    line(x+i,y,x+i,y+tick);line(x,y+i,x+tick,y+i)
                }
                text("100 mm",x+40,y+7);text("100 mm",x+4,y+98)
                p.style=Paint.Style.STROKE
                c.drawRect(rect(MmRect(x+22,y+22,x+72,y+72)),p)
                c.drawRect(rect(safe),p)
                p.style=Paint.Style.FILL
                text("50 x 50 mm",x+30,y+48)
                // Rulers start at the actual paper edges, not at the configured safe rectangle.
                val w=rules.paper.width;val h=rules.paper.height
                for(i in 0..20){
                    val d=i.toDouble();val tick=if(i%5==0)4.0 else 2.0
                    line(w/2,d,w/2+tick,d)
                    line(w/2,h-d,w/2+tick,h-d)
                    line(d,h/2,d,h/2+tick)
                    line(w-d,h/2,w-d,h/2+tick)
                    if(i%5==0){
                        text("$i",w/2+5,d+1)
                        text("$i",w/2+5,h-d-1)
                        text("$i",d,h/2-2)
                        text("$i",w-d-3,h/2-2)
                    }
                }
            }finally{pdf.finishPage(page)}
            FileOutputStream(target).use{pdf.writeTo(it);it.fd.sync()}
        }catch(e:Throwable){target.delete();throw e}
        finally{pdf.close()}
    }
    private fun pt(mm:Double)=PrintLayout.points(mm).toFloat()
    private fun rect(r:MmRect)=RectF(pt(r.left),pt(r.top),pt(r.right),pt(r.bottom))
}

class ImageExporter(private val renderer:PageRenderer) {
    /** Single PNG or ordered ZIP of PNGs; no JPEG recompression. */
    suspend fun write(pages:List<RenderSnapshot>,target:File,progress:(Int,Int)->Unit={_,_->})=withContext(Dispatchers.IO){
        require(pages.isNotEmpty())
        require(pages.none{it.restoration?.actualBackend=="MOCK"}){"Mock results cannot be exported"}
        try {
            if(pages.size==1){
                val bmp=renderer.render(pages.single(),RenderSpec())
                try{FileOutputStream(target).use{check(bmp.compress(Bitmap.CompressFormat.PNG,100,it));it.fd.sync()}}
                finally{bmp.recycle()}
                progress(1,1)
            }else{
                FileOutputStream(target).use{file->
                    ZipOutputStream(file).use{zip->
                        pages.forEachIndexed{i,snap->
                            coroutineContext.ensureActive()
                            val bmp=renderer.render(snap,RenderSpec())
                            try{
                                zip.putNextEntry(ZipEntry("page-%04d.png".format(java.util.Locale.ROOT,i+1)))
                                check(bmp.compress(Bitmap.CompressFormat.PNG,100,zip))
                                zip.closeEntry()
                            }finally{bmp.recycle()}
                            progress(i+1,pages.size)
                        }
                        zip.finish();file.fd.sync()
                    }
                }
            }
            Unit
        }catch(e:Throwable){target.delete();throw e}
    }
}
