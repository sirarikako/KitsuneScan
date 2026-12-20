package com.kitsunescan.engine.output

import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

internal object PrintPerfIds {
    private val counter = AtomicInteger(1)
    fun nextSessionId(): Int = counter.getAndIncrement()
}

/** Non-sensitive snapshot of Android PrintAttributes for diff diagnostics. */
internal data class PrintAttrSnapshot(
    val widthMm: Double?,
    val heightMm: Double?,
    val orientation: String,
    val leftMils: Int?,
    val topMils: Int?,
    val rightMils: Int?,
    val bottomMils: Int?,
    val hDpi: Int?,
    val vDpi: Int?,
    val colorMode: String,
    val duplexMode: String
) {
    fun diffFrom(previous: PrintAttrSnapshot?): String {
        if (previous == null) return "initial"
        val diffs = mutableListOf<String>()
        if (widthMm != previous.widthMm || heightMm != previous.heightMm) diffs.add("media")
        if (orientation != previous.orientation) diffs.add("orientation")
        if (leftMils != previous.leftMils || topMils != previous.topMils ||
            rightMils != previous.rightMils || bottomMils != previous.bottomMils
        ) diffs.add("margins")
        if (hDpi != previous.hDpi || vDpi != previous.vDpi) diffs.add("res")
        if (colorMode != previous.colorMode) diffs.add("color")
        if (duplexMode != previous.duplexMode) diffs.add("duplex")
        return if (diffs.isEmpty()) "none" else diffs.joinToString(",")
    }

    fun summary(): String {
        val media = if (widthMm != null && heightMm != null) {
            String.format(Locale.ROOT, "%.1fx%.1fmm(%s)", widthMm, heightMm, orientation)
        } else "none"
        val margins = if (leftMils != null && topMils != null && rightMils != null && bottomMils != null) {
            String.format(
                Locale.ROOT,
                "%.1f,%.1f,%.1f,%.1fmm",
                leftMils * 25.4 / 1000.0,
                topMils * 25.4 / 1000.0,
                rightMils * 25.4 / 1000.0,
                bottomMils * 25.4 / 1000.0
            )
        } else "none"
        val res = if (hDpi != null && vDpi != null) "${hDpi}x${vDpi}dpi" else "none"
        return "media=$media minMargins=$margins res=$res color=$colorMode duplex=$duplexMode"
    }
}

/** Pure layout parameters that actually affect rendered PDF output (no document/page identifiers). */
internal data class PrintLayoutKey(
    val paperWidthMm: Double,
    val paperHeightMm: Double,
    val systemLeftMm: Double,
    val systemTopMm: Double,
    val systemRightMm: Double,
    val systemBottomMm: Double,
    val perSheet: Int,
    val order: String,
    val gutterMm: Double,
    val dividers: Boolean,
    val mode: String,
    val pageCount: Int,
    val sheetCount: Int
)

internal enum class PrintWriteResult { SUCCESS, CANCELLED, FAILED, REJECTED_ACTIVE, REJECTED_INVALID }

internal interface PrintWritePerfSink {
    fun onRenderStarted(subsetIndex: Int)
    fun onRendered(subsetIndex: Int, widthPx: Int, heightPx: Int, renderMs: Long)
    fun onEncodeFinished(subsetIndex: Int, encodeMs: Long, completed: Boolean)
    fun onFinalize(finalizeMs: Long)
}

/**
 * Pure-Kotlin per-session diagnostic tracker for system print performance.
 * Contains no document names, filenames, URIs, file paths, or raw page IDs.
 */
internal class PrintPerfSession(
    val sessionId: Int,
    private val pageCount: Int,
    private val perSheet: Int,
    private val sheetCount: Int,
    private val clockNanos: () -> Long,
    private val sink: (String) -> Unit,
    private val heapProvider: () -> String = { "" }
) {
    private val lock = Any()
    private var finishRequested = false
    private var finished = false
    private var started = false
    private var startNanos = 0L

    private var layoutCount = 0
    private var repeatLayoutCount = 0
    private var lastAttr: PrintAttrSnapshot? = null
    private var lastLayoutKey: PrintLayoutKey? = null

    private var writeCount = 0
    private var successWrites = 0
    private var cancelledWrites = 0
    private var failedWrites = 0
    private var sameRequestRepeats = 0
    private var totalRenderStarts = 0
    private var totalEncodedPages = 0
    private val generatedPayloads = mutableSetOf<Pair<PrintLayoutKey?, List<Int>>>()
    private var samePayloadRepeatWrites = 0
    private var activeWriteCount = 0

    private val previousWritePayloads = mutableMapOf<Pair<PrintLayoutKey?, List<Int>>, Int>()
    private val renderedLogicalPages = mutableSetOf<Int>()
    private val repeatedLogicalPages = linkedSetOf<Int>()
    private var totalRenderedPages = 0
    private var totalRepeatedPages = 0

    private var totalLayoutMs = 0L
    private var totalRenderMs = 0L
    private var totalEncodeMs = 0L
    private var totalFinalizeMs = 0L
    private var totalCopyMs = 0L
    private var totalWriteWallMs = 0L

    private fun ensureStartedLocked(): Long {
        if (!started) {
            started = true
            startNanos = clockNanos()
            val heap = heapSuffix()
            sink("session=$sessionId START pages=$pageCount perSheet=$perSheet sheets=$sheetCount$heap")
        }
        return startNanos
    }

    private fun heapSuffix(): String {
        val h = heapProvider()
        return if (h.isNotEmpty()) " $h" else ""
    }

    private fun elapsedMs(fromNanos: Long): Long = ((clockNanos() - fromNanos).coerceAtLeast(0L)) / 1_000_000L

    fun onStart() {
        synchronized(lock) { ensureStartedLocked() }
    }

    fun onLayout(
        oldAttr: PrintAttrSnapshot?,
        newAttr: PrintAttrSnapshot,
        layoutKey: PrintLayoutKey?,
        returnedChanged: Boolean,
        layoutMs: Long,
        status: String
    ): Boolean {
        val line: String
        val contentChanged: Boolean
        synchronized(lock) {
            ensureStartedLocked()
            layoutCount++
            totalLayoutMs += layoutMs.coerceAtLeast(0L)
            val prevAttr = oldAttr ?: lastAttr
            val attrDiff = newAttr.diffFrom(prevAttr)
            if (prevAttr != null && attrDiff == "none") repeatLayoutCount++
            contentChanged = when {
                lastLayoutKey == null -> true
                layoutKey == null -> true
                else -> lastLayoutKey != layoutKey
            }
            if (status == "OK" && layoutKey != null) lastLayoutKey = layoutKey
            lastAttr = newAttr
            line = "session=$sessionId layout=$layoutCount attrDiff=$attrDiff ${newAttr.summary()} " +
                "pages=$pageCount perSheet=$perSheet sheets=$sheetCount " +
                "contentChanged=$contentChanged changed=$returnedChanged status=$status layoutMs=$layoutMs"
        }
        sink(line)
        return contentChanged
    }

    internal inner class WriteHandle(
        val writeId: Int,
        val startNanos: Long,
        val payloadKey: Pair<PrintLayoutKey?, List<Int>>,
        private val calibration: Boolean
    ) : PrintWritePerfSink {
        var renderMs: Long = 0L
        var encodeMs: Long = 0L
        var finalizeMs: Long = 0L
        var copyMs: Long = 0L
        private val logicalPageIndices get() = payloadKey.second
        var renderStarts = 0
        var encodedCount = 0
        var renderedCount: Int = 0
        var repeatedCount: Int = 0
        private var closed = false

        private fun pageTag(index: Int) =
            if (calibration) "calibration=1" else "page=${logicalPageIndices[index] + 1}"

        override fun onRenderStarted(subsetIndex: Int) {
            synchronized(lock) { renderStarts++ }
            sink("session=$sessionId write=$writeId ${pageTag(subsetIndex)} render=START")
        }

        override fun onRendered(subsetIndex: Int, widthPx: Int, heightPx: Int, renderMs: Long) {
            val safeRender = renderMs.coerceAtLeast(0L)
            val logicalIndex = logicalPageIndices[subsetIndex]
            val isRepeat: Boolean
            synchronized(lock) {
                this.renderMs += safeRender
                this.renderedCount++
                isRepeat = !renderedLogicalPages.add(logicalIndex)
                if (isRepeat) {
                    this.repeatedCount++
                    repeatedLogicalPages.add(logicalIndex + 1)
                }
            }
            sink("session=$sessionId write=$writeId ${pageTag(subsetIndex)} px=${widthPx}x$heightPx " +
                "renderMs=$safeRender repeated=$isRepeat")
        }

        override fun onEncodeFinished(subsetIndex: Int, encodeMs: Long, completed: Boolean) {
            val elapsed = encodeMs.coerceAtLeast(0L)
            synchronized(lock) {
                this.encodeMs += elapsed
                if (completed) encodedCount++
            }
            sink("session=$sessionId write=$writeId ${pageTag(subsetIndex)} encodeMs=$elapsed encoded=$completed")
        }

        override fun onFinalize(finalizeMs: Long) {
            val safeFinalize = finalizeMs.coerceAtLeast(0L)
            synchronized(lock) {
                this.finalizeMs += safeFinalize
            }
        }

        fun recordCopy(copyMs: Long) {
            val safeCopy = copyMs.coerceAtLeast(0L)
            synchronized(lock) {
                this.copyMs += safeCopy
            }
        }

        fun markClosed(): Boolean = synchronized(lock) {
            if (closed) false else {
                closed = true
                true
            }
        }
    }

    fun beginWrite(
        rangesText: String,
        sheetIndices: List<Int>,
        logicalPageIndices: List<Int>,
        layoutKey: PrintLayoutKey?,
        hadActiveWrite: Boolean,
        calibration: Boolean = false
    ): WriteHandle {
        val handle: WriteHandle
        val line: String
        synchronized(lock) {
            ensureStartedLocked()
            val id = ++writeCount
            val overlap = hadActiveWrite || activeWriteCount > 0
            val payloadKey = layoutKey to logicalPageIndices
            val sameAsWrite = previousWritePayloads[payloadKey]
            if (sameAsWrite != null) {
                sameRequestRepeats++
            } else {
                previousWritePayloads[payloadKey] = id
            }
            val start = clockNanos()
            activeWriteCount++
            handle = WriteHandle(id, start, payloadKey, calibration)
            val sheetDesc = "${formatIndexRanges(sheetIndices)}(${sheetIndices.size})"
            line = "session=$sessionId write=$id start ranges=$rangesText sheets=$sheetDesc " +
                "pages=${logicalPageIndices.size} sameAsWrite=${sameAsWrite ?: "none"} " +
                "overlap=$overlap${heapSuffix()}"
        }
        sink(line)
        return handle
    }

    fun finishWrite(
        handle: WriteHandle,
        result: PrintWriteResult,
        callbackRangesText: String = "none",
        fileBytes: Long = 0L
    ) {
        if (!handle.markClosed()) return
        val totalMs: Long
        val statsLine: String
        val resultLine: String
        synchronized(lock) {
            activeWriteCount = (activeWriteCount - 1).coerceAtLeast(0)
            totalMs = elapsedMs(handle.startNanos)
            totalWriteWallMs += totalMs
            totalRenderMs += handle.renderMs
            totalEncodeMs += handle.encodeMs
            totalFinalizeMs += handle.finalizeMs
            totalCopyMs += handle.copyMs
            // The adapter captures fileBytes only after the exporter returns, before copying to Android.
            // A cancelled copy can still represent a fully generated PDF.
            if (fileBytes > 0 && !generatedPayloads.add(handle.payloadKey)) samePayloadRepeatWrites++
            totalRenderStarts += handle.renderStarts
            totalEncodedPages += handle.encodedCount
            totalRenderedPages += handle.renderedCount
            totalRepeatedPages += handle.repeatedCount
            when (result) {
                PrintWriteResult.SUCCESS -> successWrites++
                PrintWriteResult.CANCELLED -> cancelledWrites++
                PrintWriteResult.FAILED, PrintWriteResult.REJECTED_ACTIVE, PrintWriteResult.REJECTED_INVALID -> failedWrites++
            }
            statsLine = "session=$sessionId write=${handle.writeId} renderMs=${handle.renderMs} " +
                "encodeMs=${handle.encodeMs} finalizeMs=${handle.finalizeMs} copyMs=${handle.copyMs} " +
                "fileBytes=$fileBytes renderStarts=${handle.renderStarts} encoded=${handle.encodedCount} rendered=${handle.renderedCount} repeated=${handle.repeatedCount}${heapSuffix()}"
            resultLine = "session=$sessionId write=${handle.writeId} result=$result " +
                "callbackRanges=$callbackRangesText totalMs=$totalMs"
        }
        sink(statsLine)
        sink(resultLine)
        finishIfIdle()
    }

    fun onFinish() {
        synchronized(lock) { finishRequested = true }
        finishIfIdle()
    }

    // Android may finish the session before the cancelled writer reaches its finally block.
    private fun finishIfIdle() {
        val line: String
        synchronized(lock) {
            if (!finishRequested || finished || activeWriteCount > 0) return
            finished = true
            val start = ensureStartedLocked()
            val sessionMs = elapsedMs(start)
            val computeMs = (totalLayoutMs + totalWriteWallMs).coerceAtMost(sessionMs)
            val idleWaitMs = (sessionMs - computeMs).coerceAtLeast(0L)
            val repeatedDesc = if (repeatedLogicalPages.isEmpty()) "none" else formatIndexRanges(repeatedLogicalPages.toList())
            line = "session=$sessionId FINISH layouts=$layoutCount repeatLayouts=$repeatLayoutCount " +
                "writes=$writeCount success=$successWrites cancelled=$cancelledWrites failed=$failedWrites " +
                "sameRequestRepeats=$sameRequestRepeats renderStarts=$totalRenderStarts encoded=$totalEncodedPages " +
                "samePayloadRepeats=$samePayloadRepeatWrites rendered=$totalRenderedPages " +
                "repeated=$totalRepeatedPages repeatedPages=$repeatedDesc " +
                "renderMs=$totalRenderMs encodeMs=$totalEncodeMs finalizeMs=$totalFinalizeMs copyMs=$totalCopyMs " +
                "computeMs=$computeMs idleWaitMs=$idleWaitMs sessionMs=$sessionMs${heapSuffix()}"
        }
        sink(line)
    }

    companion object {
        fun formatIndexRanges(indices: List<Int>): String {
            if (indices.isEmpty()) return "[]"
            val sorted = indices.sorted().distinct()
            val parts = mutableListOf<String>()
            var start = sorted.first()
            var prev = start
            for (i in 1 until sorted.size) {
                val cur = sorted[i]
                if (cur == prev + 1) {
                    prev = cur
                } else {
                    parts.add(if (start == prev) "$start" else "$start..$prev")
                    start = cur
                    prev = cur
                }
            }
            parts.add(if (start == prev) "$start" else "$start..$prev")
            return "[${parts.joinToString(",")}]"
        }
    }
}
