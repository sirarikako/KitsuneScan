package com.kitsunescan.engine.renderer

import org.junit.Assert.assertEquals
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
        assertEquals("[]", MaskRegions.toJson(emptyList()))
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
    fun legacyRegionsAllowEdgesWhitespaceAndScientificNotation() {
        val json = " [ [0, 2.5e-1, 1, 1], [0.1, 0.2, 0.101, 0.201] ] "
        val regions = MaskRegions.parse(json)
        assertEquals(MaskRect(0f, .25f, 1f, 1f), regions.first())
        assertEquals(regions, MaskRegions.parse(MaskRegions.toJson(regions)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsTrailingContent() {
        MaskRegions.parse("[[0,0,1,1]][]")
    }

    @Test(expected = IllegalArgumentException::class)
    fun clipRejectsNonFiniteCoordinates() {
        MaskRect(0f, 0f, Float.NaN, 1f)
    }
}
