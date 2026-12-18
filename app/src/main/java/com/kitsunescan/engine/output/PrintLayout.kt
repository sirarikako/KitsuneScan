package com.kitsunescan.engine.output

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class MmSize(val width:Double,val height:Double) {
    init { require(width.isFinite() && height.isFinite() && width in 1.0..2000.0 && height in 1.0..2000.0) }
    val aspect get()=width/height
    fun landscape()=MmSize(height,width)
}
enum class Paper(val mm:MmSize) {
    A3(MmSize(297.0,420.0)), A4(MmSize(210.0,297.0)), A5(MmSize(148.0,210.0)), A6(MmSize(105.0,148.0)),
    JIS_B4(MmSize(257.0,364.0)), JIS_B5(MmSize(182.0,257.0)), JIS_B6(MmSize(128.0,182.0)),
    ISO_B4(MmSize(250.0,353.0)), ISO_B5(MmSize(176.0,250.0)), ISO_B6(MmSize(125.0,176.0))
}
data class Margins(val left:Double=5.0,val top:Double=5.0,val right:Double=5.0,val bottom:Double=5.0) {
    init { require(listOf(left,top,right,bottom).all{it.isFinite() && it in 0.0..1000.0}) }
    fun atLeast(other:Margins)=Margins(max(left,other.left),max(top,other.top),max(right,other.right),max(bottom,other.bottom))
}
enum class PrintMode { ORIGINAL_SIZE, CUSTOM_SIZE, FIT, FILL }
data class LayoutRules(
    val paper:MmSize=Paper.A4.mm,val mode:PrintMode=PrintMode.FIT,
    val custom:MmSize=MmSize(100.0,100.0),val margins:Margins=Margins(),
    val keepAspect:Boolean=true,val horizontal:Double=.5,val vertical:Double=.5
) {
    init { require(horizontal in 0.0..1.0 && vertical in 0.0..1.0) }
}
data class MmRect(val left:Double,val top:Double,val right:Double,val bottom:Double) {
    val width get()=right-left
    val height get()=bottom-top
}
data class Placement(val safe:MmRect,val image:MmRect,val clip:Boolean)
enum class LayoutProblem { MARGINS, UNKNOWN_SIZE, ASPECT_MISMATCH, TOO_LARGE, PAPER_CHANGED }
/** [pixelAspect]/[targetAspect] are width÷height and only set for ASPECT_MISMATCH. */
class LayoutException(val problem:LayoutProblem,val pixelAspect:Double?=null,val targetAspect:Double?=null):IllegalArgumentException(problem.name){
    /** Signed deviation of the requested physical aspect from the pixel aspect (0.019 = +1.9 %). */
    val deviation get()=if(pixelAspect!=null&&targetAspect!=null)targetAspect/pixelAspect-1.0 else null
    /** Swapping the target width/height would bring the page within 5 % and improve the mismatch. */
    val swapExplains get()=if(pixelAspect!=null&&targetAspect!=null){
        val now=abs(targetAspect/pixelAspect-1.0);val swapped=abs(1.0/targetAspect/pixelAspect-1.0)
        now>SizeOrientation.TOLERANCE&&swapped<now&&swapped<=.05
    }else false
}

/** Orientation helpers: physical size metadata must follow the pixel orientation of each page. */
object SizeOrientation {
    const val TOLERANCE=.005
    /** Swaps [size] when its orientation is opposite to the pixels'. Near-square pages keep the entered size. */
    fun matching(size:MmSize,pixelWidth:Int,pixelHeight:Int):MmSize{
        val pagePortrait=pixelHeight>pixelWidth;val pageLandscape=pixelWidth>pixelHeight
        val nearSquare=abs(pixelWidth.toDouble()/pixelHeight-1.0)<.02
        return if(nearSquare||size.width==size.height)size
        else if((pagePortrait&&size.width>size.height)||(pageLandscape&&size.height>size.width))size.landscape() else size
    }
    fun deviation(size:MmSize,pixelAspect:Double)=size.aspect/pixelAspect-1.0
    fun deviation(size:MmSize,pixelWidth:Int,pixelHeight:Int)=deviation(size,pixelWidth.toDouble()/pixelHeight)
    fun matching(size:MmSize,pixelAspect:Double):MmSize=matching(size,(pixelAspect*10000).toInt().coerceAtLeast(1),10000)
    /** True only when swapping clearly explains a mismatch (within 5 % after swap and better than before). */
    fun swapExplains(size:MmSize,pixelWidth:Int,pixelHeight:Int)=swapExplains(size,pixelWidth.toDouble()/pixelHeight)
    fun swapExplains(size:MmSize,pixelAspect:Double):Boolean{
        val now=abs(deviation(size,pixelAspect))
        val swapped=abs(deviation(size.landscape(),pixelAspect))
        return now>TOLERANCE&&swapped<now&&swapped<=.05
    }
}

/** Physical coordinates only. Pixel density does not set the print size. */
object PrintLayout {
    fun points(mm:Double)=mm*72.0/25.4
    fun millimeters(points:Double)=points*25.4/72.0
    fun solve(rules:LayoutRules,pixelWidth:Int,pixelHeight:Int,original:MmSize?,
        systemMargins:Margins=Margins(0.0,0.0,0.0,0.0)):Placement {
        require(pixelWidth>0 && pixelHeight>0)
        val m=rules.margins.atLeast(systemMargins)
        val safe=MmRect(m.left,m.top,rules.paper.width-m.right,rules.paper.height-m.bottom)
        if(safe.width<=0||safe.height<=0)throw LayoutException(LayoutProblem.MARGINS)
        val aspect=pixelWidth.toDouble()/pixelHeight
        val strict=rules.mode==PrintMode.ORIGINAL_SIZE||rules.mode==PrintMode.CUSTOM_SIZE
        val target=when(rules.mode){
            PrintMode.ORIGINAL_SIZE->original?:throw LayoutException(LayoutProblem.UNKNOWN_SIZE)
            PrintMode.CUSTOM_SIZE->rules.custom
            else->null
        }
        val (w,h)=if(strict) {
            val size=checkNotNull(target)
            // Strict modes must preserve both requested dimensions, never silently shrink.
            if(rules.keepAspect && abs(size.aspect/aspect-1.0)>SizeOrientation.TOLERANCE)
                throw LayoutException(LayoutProblem.ASPECT_MISMATCH,aspect,size.aspect)
            size.width to size.height
        } else if(!rules.keepAspect) safe.width to safe.height
        else {
            val scale=if(rules.mode==PrintMode.FIT)min(safe.width/pixelWidth,safe.height/pixelHeight)
                else max(safe.width/pixelWidth,safe.height/pixelHeight)
            pixelWidth*scale to pixelHeight*scale
        }
        if(strict && (w>safe.width+1e-7||h>safe.height+1e-7))
            throw LayoutException(LayoutProblem.TOO_LARGE)
        val x=safe.left+(safe.width-w)*rules.horizontal
        val y=safe.top+(safe.height-h)*rules.vertical
        return Placement(safe,MmRect(x,y,x+w,y+h),rules.mode==PrintMode.FILL)
    }
}
