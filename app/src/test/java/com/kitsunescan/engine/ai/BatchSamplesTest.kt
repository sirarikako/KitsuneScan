package com.kitsunescan.engine.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchSamplesTest {
    @Test fun aLongPauseRetainsTimingEvenAfterRecentSamplesRollOver() {
        val samples = BatchSamples()
        samples.add(0, 0, 0, "start", "FG")
        samples.add(1000, 1000, 700, "tick", "FG")
        samples.add(1500, 1500, 800, "home", "BG")
        samples.add(22000, 1600, 820, "tick", "BG")
        repeat(150) {
            val now = 23000L + it * 1000L
            samples.add(now, now - 20400, 820, "tick", "BG")
        }
        val report = samples.report()
        assertTrue(report.contains("1500 1500 800 home BG"))
        assertTrue(report.contains("gap=21000ms 22000 1600 820"))
        assertFalse(report.contains("1000 1000 700 tick"))
        assertTrue(report.lines().size <= 112)
    }
}
