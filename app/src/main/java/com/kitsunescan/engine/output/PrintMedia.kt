package com.kitsunescan.engine.output

import android.print.PrintAttributes.MediaSize
import kotlin.math.abs
import kotlin.math.roundToInt

/** Keep nominal millimeters for PDF geometry. Only the system print boundary uses mils. */
internal object PrintMedia {
    fun request(paper: MmSize): MediaSize {
        val landscape = paper.width > paper.height
        val portrait = if (landscape) paper.landscape() else paper
        val standard = Paper.entries.firstOrNull { it.mm == portrait }
        val media = when (standard) {
            Paper.A3 -> MediaSize.ISO_A3
            Paper.A4 -> MediaSize.ISO_A4
            Paper.A5 -> MediaSize.ISO_A5
            Paper.A6 -> MediaSize.ISO_A6
            Paper.JIS_B4 -> MediaSize.JIS_B4
            Paper.JIS_B5 -> MediaSize.JIS_B5
            Paper.JIS_B6 -> MediaSize.JIS_B6
            Paper.ISO_B4 -> MediaSize.ISO_B4
            Paper.ISO_B5 -> MediaSize.ISO_B5
            Paper.ISO_B6 -> MediaSize.ISO_B6
            null -> return MediaSize("KITSUNE_CUSTOM", "KitsuneScan",
                (paper.width * 1000 / 25.4).roundToInt(), (paper.height * 1000 / 25.4).roundToInt())
        }
        return if (landscape) media.asLandscape() else media
    }

    fun matches(paper: MmSize, actual: MediaSize): Boolean {
        // Android's ISO_A4 is 8270 x 11690 mils. Drivers can instead round exact mm to mils.
        // Compare ordered dimensions, since driver IDs vary and rotation changes the layout.
        val expected = request(paper)
        if (actual.widthMils == expected.widthMils && actual.heightMils == expected.heightMils) return true
        return abs(actual.widthMils * 25.4 / 1000 - paper.width) <= 0.06 &&
            abs(actual.heightMils * 25.4 / 1000 - paper.height) <= 0.06
    }
}
