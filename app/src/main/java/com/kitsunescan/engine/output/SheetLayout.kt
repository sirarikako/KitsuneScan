package com.kitsunescan.engine.output

import kotlin.math.ceil

enum class PagesPerSheet(val count:Int){ ONE(1), TWO(2), FOUR(4) }
enum class SheetOrder { ROWS, COLUMNS }

/** Cells of one sheet in row-major grid positions; [safe] is the area inside the paper margins. */
class SheetGrid(val cols:Int,val rows:Int,val safe:MmRect,val gutter:Double,val rects:List<MmRect>){
    fun position(slot:Int,order:SheetOrder):Int{
        require(slot in rects.indices)
        return if(order==SheetOrder.ROWS)slot else (slot%rows)*cols+slot/rows
    }
    fun cell(slot:Int,order:SheetOrder)=rects[position(slot,order)]
    /** Optional cut guides in the middle of each gutter, as degenerate rectangles (zero width or height). */
    val dividers:List<MmRect> get()=
        (1 until cols).map{c->val x=rects[c].left-gutter/2;MmRect(x,safe.top,x,safe.bottom)}+
        (1 until rows).map{r->val y=rects[r*cols].top-gutter/2;MmRect(safe.left,y,safe.right,y)}
}

/** N-up imposition in physical millimetres; each page is then solved by [PrintLayout] inside its own cell. */
object SheetLayout {
    fun sheetCount(pageCount:Int,rules:LayoutRules)=ceil(pageCount.toDouble()/rules.perSheet.count).toInt()

    fun grid(rules:LayoutRules,system:Margins=Margins(0.0,0.0,0.0,0.0)):SheetGrid{
        val m=rules.margins.atLeast(system)
        val safe=MmRect(m.left,m.top,rules.paper.width-m.right,rules.paper.height-m.bottom)
        if(safe.width<=0||safe.height<=0)throw LayoutException(LayoutProblem.MARGINS)
        val (cols,rows)=when(rules.perSheet){
            PagesPerSheet.ONE->1 to 1
            // Two-up splits the longer side so portrait originals sit upright on landscape paper.
            PagesPerSheet.TWO->if(safe.width>=safe.height)2 to 1 else 1 to 2
            PagesPerSheet.FOUR->2 to 2
        }
        val g=if(rules.perSheet==PagesPerSheet.ONE)0.0 else rules.gutter
        val w=(safe.width-g*(cols-1))/cols;val h=(safe.height-g*(rows-1))/rows
        if(w<=0||h<=0)throw LayoutException(LayoutProblem.MARGINS)
        val rects=(0 until rows).flatMap{r->(0 until cols).map{c->
            val l=safe.left+c*(w+g);val t=safe.top+r*(h+g);MmRect(l,t,l+w,t+h)}}
        return SheetGrid(cols,rows,safe,g,rects)
    }

    /** Placement of page [index] of [pages]; groups of [LayoutRules.perSheet] consecutive pages share a sheet. */
    fun placement(pages:List<OutputPage>,index:Int,system:Margins=Margins(0.0,0.0,0.0,0.0)):Placement{
        val rules=pages[index].rules
        if(rules.perSheet==PagesPerSheet.ONE)return pages[index].placement(system)
        val grid=grid(rules,system)
        return pages[index].placement(system,grid.cell(index%rules.perSheet.count,rules.order))
    }
}
