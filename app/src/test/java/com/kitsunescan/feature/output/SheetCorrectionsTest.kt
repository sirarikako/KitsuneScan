package com.kitsunescan.feature.output

import com.kitsunescan.core.data.EditRevisionRow
import com.kitsunescan.core.data.GeometryRow
import com.kitsunescan.core.data.PageRow
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.engine.output.LayoutRules
import com.kitsunescan.engine.output.MmSize
import com.kitsunescan.engine.output.OutputPage
import com.kitsunescan.engine.output.PagesPerSheet
import com.kitsunescan.engine.output.Paper
import com.kitsunescan.engine.output.PrintMode
import com.kitsunescan.engine.output.SheetLayout
import com.kitsunescan.engine.output.SheetOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SheetCorrectionsTest {
    private fun outputPage(
        position: Int,
        pixelWidth: Int,
        pixelHeight: Int,
        physical: MmSize,
        rules: LayoutRules,
        source: String = "USER_CONFIRMED"
    ): OutputPage {
        val page = PageRow("p$position", "doc", position, "a$position")
        val rev = EditRevisionRow("r$position", "p$position", "g$position", null, null, null, 0)
        val geo = GeometryRow("g$position", "p$position", pixelWidth, pixelHeight, "{}", physical.width, physical.height, source)
        return OutputPage(RenderSnapshot(page, rev, geo, null, null, null), rules)
    }

    @Test fun twoUpSummarizesNonFirstCellAndPartialLastSheet() {
        val rules = LayoutRules(paper = Paper.A4.mm.landscape(), mode = PrintMode.ORIGINAL_SIZE, perSheet = PagesPerSheet.TWO)
        val pages = listOf(
            outputPage(0, 1000, 1000, MmSize(50.0, 50.0), rules),
            outputPage(1, 1000, 1000, MmSize(52.5, 50.0), rules), // +5.0% exact boundary
            outputPage(2, 1000, 1000, MmSize(49.0, 50.0), rules, source = "PDF") // -2.0% on partial last sheet
        )

        val firstSheet = sheetCorrections(pages, 0)
        assertEquals(listOf(2), firstSheet.map { it.pageNumber })
        assertEquals(0.05, firstSheet.single().correction, 1e-12)
        // Any index within the sheet returns the same sheet summary.
        assertEquals(firstSheet, sheetCorrections(pages, 1))

        val lastSheet = sheetCorrections(pages, 2)
        assertEquals(listOf(3), lastSheet.map { it.pageNumber })
        assertEquals(-0.02, lastSheet.single().correction, 1e-12)
    }

    @Test fun fourUpReportsMultipleCellsWithSignsForRowsAndColumnsOrder() {
        val base = LayoutRules(paper = Paper.A4.mm, mode = PrintMode.ORIGINAL_SIZE, perSheet = PagesPerSheet.FOUR)
        fun pagesFor(order: SheetOrder): List<OutputPage> {
            val rules = base.copy(order = order)
            return listOf(
                outputPage(0, 1000, 1000, MmSize(50.25, 50.0), rules), // +0.5% exact: omitted
                outputPage(1, 1000, 1000, MmSize(51.5, 50.0), rules),  // +3.0%
                outputPage(2, 1000, 1000, MmSize(47.5, 50.0), rules, source = "PDF"), // -5.0% exact
                outputPage(3, 1000, 1000, MmSize(50.0, 50.0), rules),  // 0.0%: omitted
                outputPage(4, 1000, 1000, MmSize(50.0, 50.0), rules),  // partial last sheet, 0.0%
                outputPage(5, 1000, 1000, MmSize(48.5, 50.0), rules)   // partial last sheet, -3.0%
            )
        }

        for (order in listOf(SheetOrder.ROWS, SheetOrder.COLUMNS)) {
            val pages = pagesFor(order)
            val sheet0 = sheetCorrections(pages, 0)
            assertEquals(listOf(2, 3), sheet0.map { it.pageNumber })
            assertEquals(0.03, sheet0[0].correction, 1e-12)
            assertEquals(-0.05, sheet0[1].correction, 1e-12)

            val sheet1 = sheetCorrections(pages, 4)
            assertEquals(listOf(6), sheet1.map { it.pageNumber })
            assertEquals(-0.03, sheet1.single().correction, 1e-12)
        }

        // Verify COLUMNS placement actually uses the bottom-left cell for page 6 (slot 1 on sheet 1).
        val columnPages = pagesFor(SheetOrder.COLUMNS)
        val grid = SheetLayout.grid(base.copy(order = SheetOrder.COLUMNS))
        assertEquals(grid.rects[2], SheetLayout.placement(columnPages, 5).safe)
    }

    @Test fun oneUpAndFailingSiblingCellAndEmptyInputsBehaveSafely() {
        val oneUpRules = LayoutRules(paper = Paper.A4.mm, mode = PrintMode.ORIGINAL_SIZE, perSheet = PagesPerSheet.ONE)
        val oneUpPages = listOf(
            outputPage(0, 1000, 1000, MmSize(50.0, 50.0), oneUpRules),
            outputPage(1, 1000, 1000, MmSize(51.0, 50.0), oneUpRules)
        )
        assertTrue(sheetCorrections(oneUpPages, 0).isEmpty())
        assertEquals(listOf(2), sheetCorrections(oneUpPages, 1).map { it.pageNumber })
        assertTrue(sheetCorrections(emptyList(), 0).isEmpty())
        assertTrue(sheetCorrections(oneUpPages, 5).isEmpty())

        val twoUpRules = oneUpRules.copy(perSheet = PagesPerSheet.TWO)
        val withFailure = listOf(
            outputPage(0, 1000, 1000, MmSize(55.0, 50.0), twoUpRules), // +10%: rejected
            outputPage(1, 1000, 1000, MmSize(49.0, 50.0), twoUpRules)  // -2%: still reported
        )
        val summary = sheetCorrections(withFailure, 0)
        assertEquals(listOf(2), summary.map { it.pageNumber })
        assertEquals(-0.02, summary.single().correction, 1e-12)
    }
}
