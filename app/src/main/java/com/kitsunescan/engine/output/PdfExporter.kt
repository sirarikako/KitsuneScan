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
    fun placement(system:Margins=Margins(0.0,0.0,0.0,0.0),region:MmRect?=null):Placement {
        val g=snapshot.geometry
        val original=if(rules.mode==PrintMode.ORIGINAL_SIZE)g.physicalWidthMm?.let { MmSize(it,checkNotNull(g.physicalHeightMm)) } else null
        val trusted=g.physicalSource=="USER_CONFIRMED"||g.physicalSource=="PDF"
        return PrintLayout.solve(rules,g.width,g.height,original,system,trusted,region)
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
        val placements=pages.indices.map{SheetLayout.placement(pages,it,systemMargins)}
        // Native PdfDocument may retain page resources until writeTo. 1-up keeps full source resolution;
        // only N-up cells are rendered at 300 DPI of their placed size.
        require(pages.sumOf{it.snapshot.geometry.width.toLong()*it.snapshot.geometry.height}<=120_000_000L){
            "PDF exceeds initial 120 MP batch budget; export fewer pages"
        }
        val rules=pages.first().rules
        val per=rules.perSheet.count
        val sheets=SheetLayout.sheetCount(pages.size,rules)
        val grid=if(per>1)SheetLayout.grid(rules,systemMargins) else null
        val pdf=PdfDocument()
        try {
            for(sheet in 0 until sheets){
                coroutineContext.ensureActive()
                val paper=rules.paper
                val page=pdf.startPage(PdfDocument.PageInfo.Builder(
                    PrintLayout.points(paper.width).roundToInt(),PrintLayout.points(paper.height).roundToInt(),sheet+1).create())
                try {
                    val canvas=page.canvas
                    canvas.drawColor(Color.WHITE)
                    for(i in sheet*per until minOf(pages.size,(sheet+1)*per)){
                        coroutineContext.ensureActive()
                        val placement=placements[i]
                        // N-up cells are small: render at 300 DPI of the placed size instead of full source resolution.
                        val spec=if(per>1)RenderSpec(maxEdge=(maxOf(placement.image.width,placement.image.height)/25.4*300.0).roundToInt().coerceAtLeast(64)) else RenderSpec()
                        val bmp=renderer.render(pages[i].snapshot,spec)
                        try {
                            canvas.save()
                            if(placement.clip)canvas.clipRect(rect(placement.safe))
                            canvas.drawBitmap(bmp,null,rect(placement.image),Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
                            canvas.restore()
                        } finally { bmp.recycle() }
                        progress(i+1,pages.size)
                    }
                    if(rules.dividers&&grid!=null&&grid.gutter>0){
                        val line=Paint().apply{color=Color.GRAY;strokeWidth=.5f;style=Paint.Style.STROKE}
                        grid.dividers.forEach{canvas.drawLine(pt(it.left),pt(it.top),pt(it.right),pt(it.bottom),line)}
                    }
                } finally { pdf.finishPage(page) }
            }
            coroutineContext.ensureActive()
            FileOutputStream(target).use { out -> pdf.writeTo(out);out.fd.sync() }
        } catch(e:Throwable) {target.delete();throw e}
        finally {pdf.close()}
    }

    override suspend fun calibration(rules:LayoutRules,target:File,systemMargins:Margins)=withContext(Dispatchers.IO){
        val layout=CalibrationLayout(rules,systemMargins)
        require(layout.canDraw){"Calibration needs a 115 × 115 mm safe area"}
        val pdf=PdfDocument()
        try {
            val page=pdf.startPage(PdfDocument.PageInfo.Builder(PrintLayout.points(rules.paper.width).roundToInt(),
                PrintLayout.points(rules.paper.height).roundToInt(),1).create())
            try {
                CalibrationArtwork.draw(page.canvas,layout)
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
