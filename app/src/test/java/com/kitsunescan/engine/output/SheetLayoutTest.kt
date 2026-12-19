package com.kitsunescan.engine.output

import org.junit.Assert.*
import org.junit.Test

class SheetLayoutTest {
    private val landscape=Paper.A4.mm.landscape()

    @Test fun twoUpSplitsLongSideOfSafeArea(){
        val g=SheetLayout.grid(LayoutRules(paper=landscape,perSheet=PagesPerSheet.TWO))
        assertEquals(2,g.cols);assertEquals(1,g.rows)
        assertEquals(MmRect(5.0,5.0,146.0,205.0),g.rects[0]);assertEquals(MmRect(151.0,5.0,292.0,205.0),g.rects[1])
        val p=SheetLayout.grid(LayoutRules(paper=Paper.A4.mm,perSheet=PagesPerSheet.TWO))
        assertEquals(1,p.cols);assertEquals(2,p.rows)
        assertEquals(141.0,p.rects[0].height,1e-9);assertEquals(200.0,p.rects[0].width,1e-9)
        assertEquals(146.0,p.rects[0].bottom,1e-9);assertEquals(151.0,p.rects[1].top,1e-9)
    }
    @Test fun fourUpOrdersAndDividers(){
        val g=SheetLayout.grid(LayoutRules(perSheet=PagesPerSheet.FOUR,gutter=10.0))
        assertEquals(4,g.rects.size)
        assertEquals(g.rects[1],g.cell(1,SheetOrder.ROWS));assertEquals(g.rects[2],g.cell(1,SheetOrder.COLUMNS))
        assertEquals(g.rects[1],g.cell(2,SheetOrder.COLUMNS));assertEquals(g.rects[3],g.cell(3,SheetOrder.COLUMNS))
        // Equal cells, equal gutters.
        assertEquals(g.rects[0].width,g.rects[1].width,1e-9);assertEquals(10.0,g.rects[1].left-g.rects[0].right,1e-9)
        assertEquals(2,g.dividers.size)
        val v=g.dividers.first{it.left==it.right};assertEquals(g.rects[0].right+5.0,v.left,1e-9)
        assertEquals(5.0,v.top,1e-9);assertEquals(292.0,v.bottom,1e-9)
    }
    @Test fun oneUpIsTheLegacySafeArea(){
        val g=SheetLayout.grid(LayoutRules())
        assertEquals(listOf(MmRect(5.0,5.0,205.0,292.0)),g.rects);assertTrue(g.dividers.isEmpty())
    }
    @Test fun zeroGutterStillProducesBoundaryDividers(){
        val g=SheetLayout.grid(LayoutRules(paper=landscape,perSheet=PagesPerSheet.TWO,gutter=0.0,dividers=true))
        assertEquals(148.5,g.rects[0].right,1e-9);assertEquals(148.5,g.rects[1].left,1e-9)
        assertEquals(1,g.dividers.size)
        assertEquals(148.5,g.dividers[0].left,1e-9);assertEquals(148.5,g.dividers[0].right,1e-9)
    }
    @Test fun systemMarginsShrinkCellsAndImpossibleGapsFail(){
        val r=LayoutRules(paper=landscape,perSheet=PagesPerSheet.TWO)
        assertEquals(12.0,SheetLayout.grid(r,Margins(12.0,0.0,0.0,0.0)).rects[0].left,1e-9)
        try{SheetLayout.grid(LayoutRules(margins=Margins(40.0,5.0,40.0,5.0),paper=Paper.A6.mm,perSheet=PagesPerSheet.FOUR,gutter=30.0));fail()}
        catch(e:LayoutException){assertEquals(LayoutProblem.MARGINS,e.problem)}
        try{LayoutRules(gutter=31.0);fail()}catch(_:IllegalArgumentException){}
    }
    @Test fun sheetCountRoundsUp(){
        assertEquals(2,SheetLayout.sheetCount(5,LayoutRules(perSheet=PagesPerSheet.FOUR)))
        assertEquals(3,SheetLayout.sheetCount(5,LayoutRules(perSheet=PagesPerSheet.TWO)))
        assertEquals(5,SheetLayout.sheetCount(5,LayoutRules()))
    }
    @Test fun pagesAreSolvedInsideTheirCellWithStrictRules(){
        val cell=SheetLayout.grid(LayoutRules(paper=landscape,perSheet=PagesPerSheet.TWO)).rects[1]
        val fit=PrintLayout.solve(LayoutRules(paper=landscape),2100,2970,null,region=cell)
        assertEquals(cell,fit.safe);assertEquals(141.0,fit.image.width,1e-8);assertEquals(2970*141.0/2100,fit.image.height,1e-8)
        assertEquals(cell.left+(cell.width-fit.image.width)/2,fit.image.left,1e-8)
        // 1:1 A5 fits a 141 × 200 mm cell without shrinking; A4 does not.
        val a5=PrintLayout.solve(LayoutRules(paper=landscape,mode=PrintMode.ORIGINAL_SIZE),1480,2100,MmSize(148.0,210.0),region=cell.copy(right=cell.left+150.0,bottom=cell.top+212.0))
        assertEquals(148.0,a5.image.width,1e-8)
        try{PrintLayout.solve(LayoutRules(paper=landscape,mode=PrintMode.ORIGINAL_SIZE),2100,2970,MmSize(210.0,297.0),region=cell);fail()}
        catch(e:LayoutException){assertEquals(LayoutProblem.TOO_LARGE,e.problem)}
    }
    @Test fun nonContiguousPrintRangeSelectsExactSheetsIncludingPartialLastSheet(){
        val rules=LayoutRules(paper=Paper.A4.mm,perSheet=PagesPerSheet.FOUR)
        val pages=(0 until 27).map{i->
            val p=com.kitsunescan.core.data.PageRow("p$i","doc",i,"a$i")
            val r=com.kitsunescan.core.data.EditRevisionRow("r$i","p$i","g$i",null,null,null,0)
            val g=com.kitsunescan.core.data.GeometryRow("g$i","p$i",1000,1000,"{}",100.0,100.0,"USER_CONFIRMED")
            OutputPage(com.kitsunescan.core.data.RenderSnapshot(p,r,g,null,null,null),rules)
        }
        assertEquals(7,SheetLayout.sheetCount(pages.size,rules))
        // Sheets 0 (pages 0..3), 3 (pages 12..15), and partial last sheet 6 (pages 24..26).
        val chosen=selectedSheetPages(pages,listOf(6,0,3,3))
        assertEquals(listOf(0,1,2,3,12,13,14,15,24,25,26),chosen.map{it.snapshot.page.position})
        assertEquals(3,SheetLayout.sheetCount(chosen.size,rules))
        // Partial last sheet alone keeps 3 pages.
        assertEquals(listOf(24,25,26),selectedSheetPages(pages,listOf(6)).map{it.snapshot.page.position})
    }
}
