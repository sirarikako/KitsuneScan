package com.kitsunescan.engine.output

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF

/** One physical-coordinate drawing for the on-screen preview and actual PDF page.
 * Canvas coordinates are PDF points; preview applies a uniform scale externally.
 */
internal object CalibrationArtwork {
    private fun pt(mm:Double)=PrintLayout.points(mm).toFloat()
    private fun rect(r:MmRect)=RectF(pt(r.left),pt(r.top),pt(r.right),pt(r.bottom))
    fun safeArea(rules:LayoutRules,systemMargins:Margins=Margins(0.0,0.0,0.0,0.0)):MmRect {
        val m=rules.margins.atLeast(systemMargins)
        return MmRect(m.left,m.top,rules.paper.width-m.right,rules.paper.height-m.bottom)
    }
    fun canDraw(rules:LayoutRules):Boolean=safeArea(rules).let{it.width>=115&&it.height>=115}
    fun draw(c:Canvas,rules:LayoutRules,systemMargins:Margins=Margins(0.0,0.0,0.0,0.0)){
        val safe=safeArea(rules,systemMargins)
        require(safe.width>=115&&safe.height>=115)
        c.save()
        try {
            c.clipRect(0f,0f,pt(rules.paper.width),pt(rules.paper.height))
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
        }finally{c.restore()}
    }
}
