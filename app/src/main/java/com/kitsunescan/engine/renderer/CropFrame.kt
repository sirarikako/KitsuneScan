package com.kitsunescan.engine.renderer

import kotlin.math.abs

/** Rectangle in current output coordinates, with optional pixel aspect-ratio lock. */
data class CropFrame(val left:Float=0f,val top:Float=0f,val right:Float=1f,val bottom:Float=1f) {
    fun points():List<Float> = listOf(left,top,right,top,right,bottom,left,bottom)

    companion object {
        private const val MIN=.05f
        fun centered(imageAspect:Float,ratio:Float?):CropFrame {
            require(imageAspect.isFinite() && imageAspect>0)
            if(ratio==null)return CropFrame()
            require(ratio.isFinite() && ratio>0)
            val k=ratio/imageAspect
            val w=minOf(1f,k);val h=minOf(1f,1f/k)
            require(w>=MIN && h>=MIN)
            return CropFrame((1-w)/2,(1-h)/2,(1+w)/2,(1+h)/2)
        }
    }
    fun drag(corner:Int,x:Float,y:Float,imageAspect:Float,ratio:Float?):CropFrame {
        require(corner in 0..3)
        val west=corner==0||corner==3;val north=corner<2
        if(ratio==null)return CropFrame(
            if(west)x.coerceIn(0f,(right-MIN).coerceAtLeast(0f))else left,
            if(north)y.coerceIn(0f,(bottom-MIN).coerceAtLeast(0f))else top,
            if(west)right else x.coerceIn((left+MIN).coerceAtMost(1f),1f),
            if(north)bottom else y.coerceIn((top+MIN).coerceAtMost(1f),1f))
        val k=ratio/imageAspect
        val ax=if(west)right else left;val ay=if(north)bottom else top
        val maxW=if(west)ax else 1-ax;val maxH=if(north)ay else 1-ay
        val lower=maxOf(MIN,MIN*k);val upper=minOf(maxW,maxH*k)
        if(lower>upper)return this
        // Project the requested corner onto the ratio-locked diagonal.
        val dx=if(west)ax-x else x-ax;val dy=if(north)ay-y else y-ay
        val w=((dx+dy/k)/(1+1/(k*k))).coerceIn(lower,upper)
        val h=w/k
        return CropFrame(if(west)ax-w else ax,if(north)ay-h else ay,
            if(west)ax else ax+w,if(north)ay else ay+h)
    }
}
