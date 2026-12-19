package com.kitsunescan.feature.output

import com.kitsunescan.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OutputProgressTest {
    @Test fun formatElapsedTimeHandlesSecondsMinutesHoursAndNegatives() {
        assertEquals("00:00", formatElapsedTime(-500L))
        assertEquals("00:00", formatElapsedTime(0L))
        assertEquals("00:13", formatElapsedTime(13_400L))
        assertEquals("00:59", formatElapsedTime(59_999L))
        assertEquals("01:00", formatElapsedTime(60_000L))
        assertEquals("59:59", formatElapsedTime(3_599_999L))
        assertEquals("01:00:00", formatElapsedTime(3_600_000L))
        assertEquals("01:01:01", formatElapsedTime(3_661_500L))
    }

    @Test fun progressPercentCapsAt99AndAvoidsRoundingArtifacts() {
        assertEquals(0, outputProgressPercent(0, 0))
        assertEquals(0, outputProgressPercent(0, 27))
        assertEquals(40, outputProgressPercent(11, 27))
        assertEquals(44, outputProgressPercent(12, 27))
        assertEquals(96, outputProgressPercent(26, 27))
        assertEquals(99, outputProgressPercent(27, 27))
        assertEquals(99, outputProgressPercent(999, 1000))
        assertEquals(0, outputProgressPercent(-10, 27))
    }

    @Test fun remainingProgressDelayRespectsMonotonicStart() {
        val start = 1_000_000_000L
        assertEquals(300L, remainingProgressDelayMs(start, start))
        assertEquals(180L, remainingProgressDelayMs(start, start + 120_000_000L))
        assertEquals(0L, remainingProgressDelayMs(start, start + 300_000_000L))
        assertEquals(0L, remainingProgressDelayMs(start, start + 5_000_000_000L))
        assertEquals(300L, remainingProgressDelayMs(start, start - 50_000_000L))
    }

    @Test fun stateDeterminateValuesFollowRealStageRules() {
        val preparing = OutputProgressState(
            taskId = 1L,
            titleRes = R.string.output_progress_export_pdf,
            stage = OutputProgressStage.PREPARING,
            totalPages = 27
        )
        assertNull(preparing.determinateFraction)
        assertNull(preparing.determinatePercent)

        val processing = preparing.copy(
            stage = OutputProgressStage.PROCESSING_PAGES,
            activePage = 12,
            completedPages = 11
        )
        assertEquals(40, processing.determinatePercent)
        assertEquals(11f / 27f, processing.determinateFraction!!, 1e-4f)

        val finalizingPdf = preparing.copy(stage = OutputProgressStage.FINALIZING_PDF, completedPages = 27)
        assertNull(finalizingPdf.determinateFraction)
        assertNull(finalizingPdf.determinatePercent)

        val finalizingZip = preparing.copy(stage = OutputProgressStage.FINALIZING_ZIP, completedPages = 27)
        assertNull(finalizingZip.determinateFraction)
        assertNull(finalizingZip.determinatePercent)

        val copyingUnknown = preparing.copy(stage = OutputProgressStage.SAVING_FILE, bytesCopied = 0L, totalBytes = 0L)
        assertNull(copyingUnknown.determinateFraction)

        val copyingHalf = preparing.copy(stage = OutputProgressStage.SAVING_FILE, bytesCopied = 500L, totalBytes = 1000L)
        assertEquals(50, copyingHalf.determinatePercent)
        assertEquals(0.5f, copyingHalf.determinateFraction!!, 1e-4f)

        val copyingDone = preparing.copy(stage = OutputProgressStage.SAVING_FILE, bytesCopied = 1000L, totalBytes = 1000L)
        assertNull(copyingDone.determinateFraction)
    }
}
