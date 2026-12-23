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
/** BOTH keeps the legacy width×height pair; the others store one length and derive the other edge per page. */
enum class CustomBasis { BOTH, WIDTH, HEIGHT, LONG_EDGE }
data class LayoutRules(
    val paper:MmSize=Paper.A4.mm,val mode:PrintMode=PrintMode.FIT,
    val custom:MmSize=MmSize(100.0,100.0),val margins:Margins=Margins(),
    val keepAspect:Boolean=true,val horizontal:Double=.5,val vertical:Double=.5,
    val basis:CustomBasis=CustomBasis.BOTH,val length:Double=100.0,
    val perSheet:PagesPerSheet=PagesPerSheet.ONE,val order:SheetOrder=SheetOrder.ROWS,
    val gutter:Double=5.0,val dividers:Boolean=false,val autoOrientation:Boolean=false
) {
    val originalOnPaper get() = mode == PrintMode.ORIGINAL_SIZE && perSheet == PagesPerSheet.ONE
    init { require(horizontal in 0.0..1.0 && vertical in 0.0..1.0 && length.isFinite() && length in 1.0..2000.0 && gutter.isFinite() && gutter in 0.0..30.0) }
}
data class MmRect(val left:Double,val top:Double,val right:Double,val bottom:Double) {
    val width get()=right-left
    val height get()=bottom-top
}
/** [correction] is the signed aspect deviation absorbed by a trusted original size (null when none). */
data class Placement(val safe:MmRect,val image:MmRect,val clip:Boolean,val correction:Double?=null,
    val originalDeviation:Double?=null,val clockwise:Boolean=false) {
    /** Undo the sheet rotation for a readable one-up PDF, including asymmetric margins and crop. */
    fun upright(paper:MmSize):Placement {
        if(!clockwise)return this
        fun turn(r:MmRect)=MmRect(r.top,paper.width-r.right,r.bottom,paper.width-r.left)
        return copy(safe=turn(safe),image=turn(image),clockwise=false)
    }
}
enum class LayoutProblem { MARGINS, UNKNOWN_SIZE, ASPECT_MISMATCH, TOO_LARGE, PAPER_OVERFLOW, PAPER_CHANGED }
/** [pixelAspect]/[targetAspect] are width÷height and only set for ASPECT_MISMATCH. */
class LayoutException(val problem:LayoutProblem,val pixelAspect:Double?=null,val targetAspect:Double?=null):IllegalArgumentException(problem.name){
    /** Signed deviation of the requested physical aspect from the pixel aspect (0.019 = +1.9 %). */
    val deviation get()=if(pixelAspect!=null&&targetAspect!=null)targetAspect/pixelAspect-1.0 else null
    /** Swapping the target width/height would bring the page within 5 % and improve the mismatch. */
    val swapExplains get()=if(pixelAspect!=null&&targetAspect!=null)
        SizeOrientation.swapExplains(pixelAspect,targetAspect)
    else false
}

/** Orientation helpers: physical size metadata must follow the pixel orientation of each page. */
object SizeOrientation {
    const val TOLERANCE=.005
    /** Absorbs IEEE-754 rounding drift at exact 0.5 % / 5 % boundaries without relaxing validation. */
    const val EPSILON=1e-12
    fun exceedsTolerance(deviation:Double)=abs(deviation)>TOLERANCE+EPSILON
    fun withinCorrectionLimit(deviation:Double)=abs(deviation)<=PrintLayout.CORRECTION_LIMIT+EPSILON
    internal fun swapExplains(pixelAspect:Double,targetAspect:Double):Boolean{
        val now=abs(targetAspect/pixelAspect-1.0);val swapped=abs(1.0/targetAspect/pixelAspect-1.0)
        return exceedsTolerance(now)&&swapped<now-EPSILON&&withinCorrectionLimit(swapped)
    }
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
        return exceedsTolerance(now)&&swapped<now-EPSILON&&withinCorrectionLimit(swapped)
    }
}

/** Physical coordinates only. Pixel density does not set the print size. */
object PrintLayout {
    fun points(mm:Double)=mm*72.0/25.4
    fun millimeters(points:Double)=points*25.4/72.0
    /** Largest deviation a user-confirmed N-up original size may absorb by mapping the image onto the confirmed rectangle. */
    const val CORRECTION_LIMIT=.05
    /** Per-page target of CUSTOM_SIZE; null when the derived edge leaves the supported range. */
    fun customTarget(rules:LayoutRules,pixelWidth:Int,pixelHeight:Int):MmSize?{
        val aspect=pixelWidth.toDouble()/pixelHeight;val l=rules.length
        return runCatching{when(rules.basis){
            CustomBasis.BOTH->rules.custom
            CustomBasis.WIDTH->MmSize(l,l/aspect)
            CustomBasis.HEIGHT->MmSize(l*aspect,l)
            CustomBasis.LONG_EDGE->if(aspect>=1.0)MmSize(l,l/aspect) else MmSize(l*aspect,l)
        }}.getOrNull()
    }
    fun solve(rules:LayoutRules,pixelWidth:Int,pixelHeight:Int,original:MmSize?,
        systemMargins:Margins=Margins(0.0,0.0,0.0,0.0),trustedOriginal:Boolean=false,
        region:MmRect?=null,allowPaperCrop:Boolean=false):Placement {
        require(pixelWidth>0 && pixelHeight>0)
        // A one-up original is registered to the physical sheet. Printer margins must
        // never shift its centre or remove image data from the PDF.
        val onPaper=rules.originalOnPaper && region==null
        if(onPaper && (systemMargins.left+systemMargins.right>=rules.paper.width ||
                systemMargins.top+systemMargins.bottom>=rules.paper.height))throw LayoutException(LayoutProblem.MARGINS)
        val m=if(onPaper) Margins(0.0,0.0,0.0,0.0) else rules.margins.atLeast(systemMargins)
        // With [region] (an N-up cell) margins are already applied by [SheetLayout].
        val safe=region?:MmRect(m.left,m.top,rules.paper.width-m.right,rules.paper.height-m.bottom)
        if(safe.width<=0||safe.height<=0)throw LayoutException(LayoutProblem.MARGINS)
        val aspect=pixelWidth.toDouble()/pixelHeight
        val strict=rules.mode==PrintMode.ORIGINAL_SIZE||rules.mode==PrintMode.CUSTOM_SIZE
        val target=when(rules.mode){
            PrintMode.ORIGINAL_SIZE->original?:throw LayoutException(LayoutProblem.UNKNOWN_SIZE)
            PrintMode.CUSTOM_SIZE->customTarget(rules,pixelWidth,pixelHeight)?:throw LayoutException(LayoutProblem.TOO_LARGE)
            else->null
        }
        val derived=rules.mode==PrintMode.CUSTOM_SIZE&&rules.basis!=CustomBasis.BOTH
        var correction:Double?=null
        var originalDeviation:Double?=null
        val (sourceW,sourceH)=if(onPaper) {
            // Fit inside the original, never inside the paper. Paper overflow still needs consent.
            val size=checkNotNull(original)
            originalDeviation=SizeOrientation.deviation(size,aspect).takeIf { SizeOrientation.exceedsTolerance(it) }
            val scale=min(size.width/pixelWidth,size.height/pixelHeight)
            pixelWidth*scale to pixelHeight*scale
        } else if(strict) {
            val size=checkNotNull(target)
            // Strict modes must preserve both requested dimensions, never silently shrink.
            val dev=SizeOrientation.deviation(size,aspect)
            if(!derived && rules.keepAspect && SizeOrientation.exceedsTolerance(dev)){
                // A user-confirmed/PDF original is the truth; small pixel-ratio estimation errors are absorbed.
                if(rules.mode==PrintMode.ORIGINAL_SIZE&&trustedOriginal&&SizeOrientation.withinCorrectionLimit(dev))correction=dev
                else throw LayoutException(LayoutProblem.ASPECT_MISMATCH,aspect,size.aspect)
            }
            size.width to size.height
        } else {
            pixelWidth.toDouble() to pixelHeight.toDouble()
        }
        // Solve strict dimensions in source coordinates first (including WIDTH/HEIGHT basis).
        // Matching long edges maximizes FIT scale and minimizes FILL clipping.
        val clockwise=rules.autoOrientation && abs(aspect-1.0)>=.02 &&
            ((sourceW>sourceH && safe.width<safe.height) || (sourceW<sourceH && safe.width>safe.height))
        val orientedW=if(clockwise)sourceH else sourceW
        val orientedH=if(clockwise)sourceW else sourceH
        val (w,h)=when {
            strict -> orientedW to orientedH
            !rules.keepAspect -> safe.width to safe.height
            else -> {
                val sx=safe.width/orientedW
                val sy=safe.height/orientedH
                val scale=if(rules.mode==PrintMode.FIT)min(sx,sy) else max(sx,sy)
                orientedW*scale to orientedH*scale
            }
        }
        val overflow=strict && (w>safe.width+1e-7||h>safe.height+1e-7)
        if(overflow && !onPaper)throw LayoutException(LayoutProblem.TOO_LARGE)
        if(overflow && !allowPaperCrop)throw LayoutException(LayoutProblem.PAPER_OVERFLOW)
        val x=safe.left+(safe.width-w)*rules.horizontal
        val y=safe.top+(safe.height-h)*rules.vertical
        return Placement(safe,MmRect(x,y,x+w,y+h),rules.mode==PrintMode.FILL || overflow,correction,originalDeviation,clockwise)
    }
}
