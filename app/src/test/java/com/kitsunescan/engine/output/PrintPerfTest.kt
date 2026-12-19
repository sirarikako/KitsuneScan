package com.kitsunescan.engine.output

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrintPerfTest {
    private fun PrintPerfSession.WriteHandle.onPage(i: Int, width: Int, height: Int, renderMs: Long, encodeMs: Long) {
        onRenderStarted(i)
        onRendered(i, width, height, renderMs)
        onEncodeFinished(i, encodeMs, completed = true)
    }

    @Test fun retriesDistinguishRequestsRendersAndCompletedPdfs() {
        val logs = mutableListOf<String>()
        val session = PrintPerfSession(1, 1, 1, 1, { 0L }, { logs.add(it) })
        fun request(active: Boolean = false) =
            session.beginWrite("[0]", listOf(0), listOf(0), layoutKey(), active)
        session.finishWrite(request(true), PrintWriteResult.REJECTED_ACTIVE)
        session.finishWrite(request(), PrintWriteResult.CANCELLED)
        val interrupted = request()
        interrupted.onRenderStarted(0)
        interrupted.onRendered(0, 3000, 4000, 30)
        interrupted.onEncodeFinished(0, 7, completed = false)
        session.finishWrite(interrupted, PrintWriteResult.CANCELLED)
        val copiedPartly = request()
        copiedPartly.onPage(0, 3000, 4000, 40, 15)
        session.finishWrite(copiedPartly, PrintWriteResult.CANCELLED, fileBytes = 123)
        val retry = request()
        retry.onPage(0, 3000, 4000, 20, 10)
        session.onFinish()
        assertFalse(logs.any { it.contains(" FINISH ") })
        session.finishWrite(retry, PrintWriteResult.SUCCESS, fileBytes = 123)
        val summary = logs.last()
        assertTrue(summary, summary.contains("writes=5 success=1 cancelled=3 failed=1"))
        assertTrue(summary, summary.contains("sameRequestRepeats=4 renderStarts=3 encoded=2"))
        assertTrue(summary, summary.contains("samePayloadRepeats=1 rendered=3 repeated=2"))
        assertTrue(summary, summary.contains("renderMs=90 encodeMs=32"))
        assertTrue(logs.any { it.contains("write=3 page=1 encodeMs=7 encoded=false") })
    }

    private fun attr(
        widthMm: Double = 210.0,
        heightMm: Double = 297.0,
        leftMils: Int = 0,
        hDpi: Int = 300,
        colorMode: String = "COLOR",
        duplexMode: String = "NONE"
    ) = PrintAttrSnapshot(
        widthMm = widthMm,
        heightMm = heightMm,
        orientation = if (widthMm > heightMm) "L" else "P",
        leftMils = leftMils,
        topMils = 0,
        rightMils = 0,
        bottomMils = 0,
        hDpi = hDpi,
        vDpi = hDpi,
        colorMode = colorMode,
        duplexMode = duplexMode
    )

    private fun layoutKey(
        widthMm: Double = 210.0,
        heightMm: Double = 297.0,
        systemLeftMm: Double = 0.0,
        perSheet: Int = 1,
        sheetCount: Int = 4,
        pageCount: Int = 4
    ) = PrintLayoutKey(
        paperWidthMm = widthMm,
        paperHeightMm = heightMm,
        systemLeftMm = systemLeftMm,
        systemTopMm = 0.0,
        systemRightMm = 0.0,
        systemBottomMm = 0.0,
        perSheet = perSheet,
        order = "ROWS",
        gutterMm = 5.0,
        dividers = perSheet > 1,
        mode = "FIT",
        pageCount = pageCount,
        sheetCount = sheetCount
    )

    @Test fun tracksRepeatedLayoutsAttributeDiffsDuplicateWritesAndDisjointTimings() {
        var nowMs = 0L
        val logs = mutableListOf<String>()
        val session = PrintPerfSession(
            sessionId = 7,
            pageCount = 4,
            perSheet = 1,
            sheetCount = 4,
            clockNanos = { nowMs * 1_000_000L },
            sink = { logs.add(it) },
            heapProvider = { "javaMB=12 nativeMB=4" }
        )

        session.onStart()
        val a1 = attr()
        val k1 = layoutKey()
        assertTrue(session.onLayout(null, a1, k1, returnedChanged = true, layoutMs = 2, status = "OK"))
        // Identical repeat layout: no write triggered, contentChanged=false.
        nowMs = 100
        assertFalse(session.onLayout(a1, a1, k1, returnedChanged = false, layoutMs = 1, status = "OK"))
        // Color & duplex change: attrDiff reports both, but PDF contentChanged is false!
        val aColor = attr(colorMode = "MONO", duplexMode = "LONG")
        nowMs = 200
        assertFalse(session.onLayout(a1, aColor, k1, returnedChanged = true, layoutMs = 1, status = "OK"))
        // Paper margin change: contentChanged=true.
        val aMargins = attr(leftMils = 197, colorMode = "MONO", duplexMode = "LONG")
        val kMargins = layoutKey(systemLeftMm = 5.0038)
        nowMs = 300
        assertTrue(session.onLayout(aColor, aMargins, kMargins, returnedChanged = true, layoutMs = 3, status = "OK"))

        // First write (pages 0..3)
        nowMs = 400
        val w1 = session.beginWrite("[ALL_PAGES]", listOf(0, 1, 2, 3), listOf(0, 1, 2, 3), kMargins, hadActiveWrite = false)
        w1.onPage(0, 3000, 4000, renderMs = 10, encodeMs = 20)
        w1.onPage(1, 3000, 4000, renderMs = 11, encodeMs = 21)
        w1.onPage(2, 3000, 4000, renderMs = 12, encodeMs = 22)
        w1.onPage(3, 3000, 4000, renderMs = 13, encodeMs = 23)
        w1.onFinalize(finalizeMs = 15)
        w1.recordCopy(copyMs = 25)
        nowMs = 566
        session.finishWrite(w1, PrintWriteResult.SUCCESS, "[0..3]", fileBytes = 123_456L)

        // Duplicate write with identical layout and range
        nowMs = 1000
        val w2 = session.beginWrite("[ALL_PAGES]", listOf(0, 1, 2, 3), listOf(0, 1, 2, 3), kMargins, hadActiveWrite = false)
        for (i in 0..3) w2.onPage(i, 3000, 4000, renderMs = 10, encodeMs = 20)
        w2.onFinalize(10)
        w2.recordCopy(20)
        nowMs = 1150
        session.finishWrite(w2, PrintWriteResult.SUCCESS, "[0..3]", fileBytes = 123_456L)

        // Concurrent overlap rejection while write 3 is active
        nowMs = 2000
        val w3 = session.beginWrite("[0,2]", listOf(0, 2), listOf(0, 2), kMargins, hadActiveWrite = false)
        val w4 = session.beginWrite("[1]", listOf(1), listOf(1), kMargins, hadActiveWrite = true)
        session.finishWrite(w4, PrintWriteResult.REJECTED_ACTIVE)
        w3.onPage(0, 3000, 4000, renderMs = 5, encodeMs = 8)
        nowMs = 2020
        session.finishWrite(w3, PrintWriteResult.CANCELLED)

        // Retry after cancel
        nowMs = 2100
        val w5 = session.beginWrite("[0,2]", listOf(0, 2), listOf(0, 2), kMargins, hadActiveWrite = false)
        w5.onPage(0, 3000, 4000, renderMs = 6, encodeMs = 9)
        w5.onPage(1, 3000, 4000, renderMs = 7, encodeMs = 10)
        w5.onFinalize(5)
        w5.recordCopy(5)
        nowMs = 2150
        session.finishWrite(w5, PrintWriteResult.SUCCESS, "[0,2]", fileBytes = 60_000L)

        nowMs = 5000
        session.onFinish()
        session.onFinish() // Idempotent

        assertTrue(logs.any { it.contains("layout=2 attrDiff=none") && it.contains("contentChanged=false") })
        assertTrue(logs.any { it.contains("layout=3 attrDiff=color,duplex") && it.contains("contentChanged=false changed=true") })
        assertTrue(logs.any { it.contains("layout=4 attrDiff=margins") && it.contains("contentChanged=true") })
        assertTrue(logs.any { it.contains("write=2 start") && it.contains("sameAsWrite=1") })
        assertTrue(logs.any { it.contains("write=4 start") && it.contains("overlap=true") })
        assertTrue(logs.any { it.contains("write=4 result=REJECTED_ACTIVE") })
        assertTrue(logs.any { it.contains("write=3 result=CANCELLED") })
        assertEquals(1, logs.count { it.contains(" FINISH ") })
        val finishLine = logs.last()
        assertTrue(finishLine, finishLine.contains("layouts=4 repeatLayouts=1"))
        assertTrue(finishLine, finishLine.contains("writes=5 success=3 cancelled=1 failed=1"))
        assertTrue(finishLine, finishLine.contains("samePayloadRepeats=1"))
        assertTrue(finishLine, finishLine.contains("rendered=11 repeated=7 repeatedPages=[1..4]"))
        assertTrue(finishLine, finishLine.contains("renderMs=104 encodeMs=193 finalizeMs=30 copyMs=50"))
        assertTrue(finishLine, finishLine.contains("sessionMs=5000"))
        assertTrue(finishLine, finishLine.contains("idleWaitMs="))
    }

    @Test fun isolatesMultipleSessionsAndFormatsNUpRangesWithoutSensitiveData() {
        val logsA = mutableListOf<String>()
        val logsB = mutableListOf<String>()
        val s1 = PrintPerfSession(1, pageCount = 10, perSheet = 4, sheetCount = 3, clockNanos = { 0L }, sink = { logsA.add(it) })
        val s2 = PrintPerfSession(2, pageCount = 2, perSheet = 2, sheetCount = 1, clockNanos = { 0L }, sink = { logsB.add(it) })

        val wA = s1.beginWrite("[0,2]", listOf(0, 2), listOf(0, 1, 2, 3, 8, 9), layoutKey(perSheet = 4, sheetCount = 3, pageCount = 10), false)
        wA.onPage(4, 1200, 1600, renderMs = 10, encodeMs = 12) // logical page 9 (0-based 8)
        s1.finishWrite(wA, PrintWriteResult.SUCCESS, "[0,2]", fileBytes = 1024L)
        s1.onFinish()

        val wB = s2.beginWrite("[ALL_PAGES]", listOf(0), listOf(0, 1), layoutKey(perSheet = 2, sheetCount = 1, pageCount = 2), false)
        wB.onPage(0, 1200, 1600, renderMs = 4, encodeMs = 5)
        s2.finishWrite(wB, PrintWriteResult.SUCCESS, "[0]", fileBytes = 512L)
        s2.onFinish()

        assertTrue(logsA.any { it.contains("page=9 px=1200x1600") && it.contains("repeated=false") })
        assertTrue(logsA.last().contains("session=1 FINISH") && logsA.last().contains("rendered=1 repeated=0"))
        assertTrue(logsB.any { it.contains("page=1 px=1200x1600") && it.contains("repeated=false") })
        assertTrue(logsB.last().contains("session=2 FINISH") && logsB.last().contains("rendered=1 repeated=0"))
        assertEquals("[]", PrintPerfSession.formatIndexRanges(emptyList()))
        assertEquals("[0..2,5,7..8]", PrintPerfSession.formatIndexRanges(listOf(8, 2, 0, 5, 1, 7, 2)))
    }
}
