package com.kitsunescan.feature.idcard

import com.kitsunescan.engine.output.*
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class CardLayoutTest {
    private val a = Face("a", 856, 540)
    private val b = Face("b", 540, 856)
    private val both = Faces(a, b)
    private val a4 = CardPlan(both, Paper.A4.mm, emptyList())

    @Test fun orderAndSingleSelection() {
        val pages = listOf("a", "b", "c", "d")
        assertEquals(listOf("a", "b"), initialIds(pages, null))
        assertEquals(listOf("b", "c"), initialIds(pages, linkedSetOf("d", "c", "b")))
        assertEquals(listOf("b"), initialIds(pages, setOf("b")))
        assertEquals(listOf("a"), initialIds(listOf("a"), null))
        assertTrue(initialIds(pages, emptySet()).isEmpty())
    }

    @Test fun rotationTravelsWithPageAndNeverRunsTwice() {
        assertEquals(0, a.turns)
        assertEquals(1, b.turns)
        val changed = both.put(Side.BACK, b.rotate())
        assertEquals(2, changed.back!!.turns)
        assertEquals(changed.back, changed.swap().front)
        assertEquals(changed, changed.swap().swap())
        assertEquals(a, a.rotate().rotate().rotate().rotate())
        assertFalse(b.rotate().compatible)
        assertTrue(b.rotate().rotate().compatible)
        assertTrue(runCatching { both.put(Side.FRONT, b) }.isFailure)
        val replacement = Face("c", 1079, 1712)
        assertEquals(1, both.put(Side.FRONT, replacement).front!!.turns)
        assertNull(both.put(Side.FRONT, null).front)
    }

    @Test fun fixedPhysicalSlotsAndPrinterBoundaries() {
        val front = a4.slots.getValue(Side.FRONT)
        val back = a4.slots.getValue(Side.BACK)
        assertEquals(62.2, front.left, .000001)
        assertEquals(79.52, front.top, .000001)
        assertEquals(85.6, front.width, .000001)
        assertEquals(53.98, back.height, .000001)
        assertEquals(30.0, back.top - front.bottom, .000001)
        assertEquals(242.64567, PrintLayout.points(front.width), .00001)
        assertEquals(153.01417, PrintLayout.points(front.height), .00001)
        assertEquals(2480, rasterPixels(a4.paper.width))
        assertEquals(3508, rasterPixels(a4.paper.height))
        for (paper in Paper.entries) assertTrue(a4.copy(paper = paper.mm).fits())
        assertFalse(a4.copy(paper = MmSize(85.0, 297.0)).fits())
        assertFalse(a4.copy(paper = MmSize(210.0, 136.0)).fits())
        val a6 = a4.copy(paper = Paper.A6.mm)
        val margin = Margins(0.0, 6.0, 0.0, 4.0)
        assertFalse(a6.fits(margin))
        val onlyBack = a6.copy(faces = Faces(back = b))
        assertTrue(onlyBack.fits(margin))
        assertEquals(a6.slots[Side.BACK], onlyBack.slots[Side.BACK])
        assertFalse(onlyBack.fits(Margins(0.0, 0.0, 0.0, 6.0)))
    }

    @Test fun strictRatioToleranceAndNoEmptyOutput() {
        a4.validate()
        assertTrue(Face("crop", 1011, 638).compatible)
        assertTrue(Face("exact", 8560, 5398).compatible)
        assertTrue(Face("limit", 856000, 542499).compatible)
        assertFalse(Face("outside", 856000, 542500).compatible)
        assertTrue(runCatching { a4.copy(faces = Faces()).validate() }.isFailure)
        assertTrue(runCatching { a4.copy(faces = Faces(a.rotate())).validate() }.isFailure)
    }

    @Test fun independentWatermarkFieldsAndCalendarYear() {
        val date = LocalDate.of(2025, 12, 31)
        val off = Mark(restricted = true, purpose = "  测试  ")
        assertTrue(off.lines(date).isEmpty())
        val on = off.copy(enabled = true)
        assertEquals(listOf("2025-12-31", "仅限测试使用"), on.lines(date))
        assertEquals(listOf("仅限测试使用"), on.copy(date = false).lines(date))
        assertEquals(listOf("2025-12-31"), on.copy(restricted = false).lines(date))
        assertTrue(on.copy(date = false, purpose = " ").lines(date).isEmpty())
    }
}
