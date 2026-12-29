package com.kitsunescan.engine.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchSamplesTest {
    @Test fun limiterUsesAnonymousRssPlusSwapOnly() {
        assertEquals("rss=8192 anonSwap=2304", batchMemory(sequenceOf(
            "Name: private", "VmRSS:    8192 kB", "RssAnon:\t2048 kB", "VmSwap: 256 kB"
        )))
        assertEquals("rss=? anonSwap=0", batchMemory(sequenceOf("VmSwap: 0 kB", "RssAnon: 0 kB")))
    }

    @Test fun unavailableCountersAreNeverReportedAsZeroOrRawText() {
        assertEquals("rss=128 anonSwap=?", batchMemory(sequenceOf("VmRSS: 128 kB", "RssAnon: 40 kB")))
        assertEquals("rss=? anonSwap=?", batchMemory(sequenceOf(
            "VmRSS: private", "RssAnon: -1 kB", "VmSwap: 2 kB"
        )))
    }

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
