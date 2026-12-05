package com.kitsunescan.engine.renderer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MaskRegionsTest {

    @Test
    fun roundTripJsonPreservesNormalizedCoordinates() {
        val input = listOf(
            MaskRect(0.1f, 0.2f, 0.45f, 0.6f),
            MaskRect(0.5f, 0.5f, 0.9f, 0.95f)
        )
        val json = MaskRegions.toJson(input)
        val parsed = MaskRegions.parse(json)
        assertEquals(2, parsed.size)
        assertEquals(0.1f, parsed[0].left, 1e-5f)
        assertEquals(0.2f, parsed[0].top, 1e-5f)
        assertEquals(0.45f, parsed[0].right, 1e-5f)
        assertEquals(0.6f, parsed[0].bottom, 1e-5f)
        assertEquals(0.5f, parsed[1].left, 1e-5f)
        assertEquals(0.95f, parsed[1].bottom, 1e-5f)
    }

    @Test
    fun parseEmptyAndNullReturnEmptyList() {
        assertTrue(MaskRegions.parse(null).isEmpty())
        assertTrue(MaskRegions.parse("").isEmpty())
        assertTrue(MaskRegions.parse("  []  ").isEmpty())
        assertNull(MaskRegions.toMaskRowOrNull("geo-1", emptyList()))
        val row = MaskRegions.toMaskRowOrNull("geo-1", listOf(MaskRect(0.1f, 0.1f, 0.4f, 0.4f)), id = "mask-1")
        assertNotNull(row)
        assertEquals("geo-1", row!!.geometryId)
        assertEquals("mask-1", row.id)
    }

    @Test(expected = IllegalArgumentException::class)
    fun parseRejectsMalformedArray() {
        MaskRegions.parse("[[0.1, 0.2, 0.5]]")
    }

    @Test(expected = IllegalArgumentException::class)
    fun parseRejectsInvertedCoordinates() {
        MaskRegions.parse("[[0.6, 0.2, 0.4, 0.8]]")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rectRejectsOutOfRangeCoordinates() {
        MaskRect(-0.1f, 0f, 0.5f, 0.5f)
    }

    @Test
    fun moveClampsWithinUnitBoundsAndPreservesSize() {
        val rect = MaskRect(0.2f, 0.3f, 0.5f, 0.6f)
        val movedTopLeft = rect.move(-0.8f, -0.8f)
        assertEquals(0f, movedTopLeft.left, 1e-5f)
        assertEquals(0f, movedTopLeft.top, 1e-5f)
        assertEquals(0.3f, movedTopLeft.width, 1e-5f)
        assertEquals(0.3f, movedTopLeft.height, 1e-5f)

        val movedBottomRight = rect.move(0.9f, 0.9f)
        assertEquals(1f, movedBottomRight.right, 1e-5f)
        assertEquals(1f, movedBottomRight.bottom, 1e-5f)
        assertEquals(0.3f, movedBottomRight.width, 1e-5f)
        assertEquals(0.3f, movedBottomRight.height, 1e-5f)
    }

    @Test
    fun resizeCornerRespectsMinSpanAndBounds() {
        val rect = MaskRect(0.2f, 0.2f, 0.6f, 0.6f)
        // Drag TL past BR -> clamped to right - MIN_SPAN, bottom - MIN_SPAN
        val tl = rect.resizeCorner(0, 0.9f, 0.9f)
        assertEquals(0.6f - MaskRect.MIN_SPAN, tl.left, 1e-5f)
        assertEquals(0.6f - MaskRect.MIN_SPAN, tl.top, 1e-5f)
        assertEquals(0.6f, tl.right, 1e-5f)
        assertEquals(0.6f, tl.bottom, 1e-5f)

        // Drag BR beyond [1, 1] -> clamped to 1
        val br = rect.resizeCorner(2, 1.5f, 1.5f)
        assertEquals(1f, br.right, 1e-5f)
        assertEquals(1f, br.bottom, 1e-5f)

        assertTrue(rect.contains(0.4f, 0.4f))
        assertFalse(rect.contains(0.1f, 0.4f))
    }

    @Test
    fun defaultNewRegionAlwaysProducesValidCascadedRectangles() {
        val existing = mutableListOf<MaskRect>()
        repeat(6) {
            val next = MaskRegions.defaultNewRegion(existing)
            assertTrue(next.left in 0f..1f && next.right in 0f..1f)
            assertTrue(next.top in 0f..1f && next.bottom in 0f..1f)
            assertTrue(next.width >= MaskRect.MIN_SPAN && next.height >= MaskRect.MIN_SPAN)
            existing.add(next)
        }
    }
}
