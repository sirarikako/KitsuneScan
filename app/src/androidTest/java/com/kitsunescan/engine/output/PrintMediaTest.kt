package com.kitsunescan.engine.output

import android.print.PrintAttributes.MediaSize
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.roundToInt

class PrintMediaTest {
    @Test fun standardAndMetricDriverSizesWorkInBothOrientations() {
        val standards = mapOf(
            Paper.A3 to MediaSize.ISO_A3, Paper.A4 to MediaSize.ISO_A4,
            Paper.A5 to MediaSize.ISO_A5, Paper.A6 to MediaSize.ISO_A6,
            Paper.JIS_B4 to MediaSize.JIS_B4, Paper.JIS_B5 to MediaSize.JIS_B5,
            Paper.JIS_B6 to MediaSize.JIS_B6, Paper.ISO_B4 to MediaSize.ISO_B4,
            Paper.ISO_B5 to MediaSize.ISO_B5, Paper.ISO_B6 to MediaSize.ISO_B6
        )
        assertEquals(Paper.entries.size, standards.size)
        for ((paper, original) in standards) {
            for (landscape in listOf(false, true)) {
                val mm = if (landscape) paper.mm.landscape() else paper.mm
                val system = if (landscape) original.asLandscape() else original
                val request = checkNotNull(ScanPrintAdapter.attributes(mm).mediaSize)
                assertEquals(system.id, request.id)
                assertEquals(system.widthMils, request.widthMils)
                assertEquals(system.heightMils, request.heightMils)
                assertTrue(PrintMedia.matches(mm, system))
                assertTrue(PrintMedia.matches(mm, MediaSize("driver", "driver",
                    (mm.width * 1000 / 25.4).roundToInt(), (mm.height * 1000 / 25.4).roundToInt())))
                assertFalse(PrintMedia.matches(mm.landscape(), system))
            }
        }
    }

    @Test fun mediaNamesDoNotOverridePhysicalDimensions() {
        assertTrue(PrintMedia.matches(Paper.A4.mm, MediaSize("vendor", "A4", 8270, 11690)))
        assertFalse(PrintMedia.matches(Paper.A4.mm, MediaSize.NA_LETTER))
        assertFalse(PrintMedia.matches(Paper.A4.mm, MediaSize("ISO_A4", "A4", 8270, 11680)))
        assertFalse(PrintMedia.matches(Paper.JIS_B5.mm, MediaSize.ISO_B5))
    }

    @Test fun customPaperKeepsItsDimensionsAndTolerance() {
        val custom = MmSize(172.2, 103.5)
        val requested = checkNotNull(ScanPrintAdapter.attributes(custom).mediaSize)
        assertEquals("KITSUNE_CUSTOM", requested.id)
        assertEquals(custom.width, requested.widthMils * 0.0254, 0.013)
        assertEquals(custom.height, requested.heightMils * 0.0254, 0.013)
        assertTrue(PrintMedia.matches(custom, requested))
        assertFalse(PrintMedia.matches(custom, MediaSize("driver", "driver",
            requested.widthMils + 4, requested.heightMils)))
        assertFalse(PrintMedia.matches(MmSize(210.0, 297.1), MediaSize.ISO_A4))
    }
}
