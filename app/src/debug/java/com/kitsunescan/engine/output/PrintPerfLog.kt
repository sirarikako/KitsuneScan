package com.kitsunescan.engine.output

import android.os.Debug
import android.os.SystemClock
import android.util.Log

/** Debug-only print performance diagnostic sink (enabled in standardDebug and qnnDebug). */
internal object PrintPerfLog {
    const val ENABLED = true
    const val TAG = "KitsunePrintPerf"

    fun log(message: String) {
        Log.i(TAG, message)
    }

    fun nowNanos(): Long = SystemClock.elapsedRealtimeNanos()

    fun heapSnapshot(): String {
        val rt = Runtime.getRuntime()
        val javaMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val nativeMb = Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)
        return "javaMB=$javaMb nativeMB=$nativeMb"
    }

    fun createSession(pageCount: Int, perSheet: Int, sheetCount: Int): PrintPerfSession =
        PrintPerfSession(
            sessionId = PrintPerfIds.nextSessionId(),
            pageCount = pageCount,
            perSheet = perSheet,
            sheetCount = sheetCount,
            clockNanos = ::nowNanos,
            sink = ::log,
            heapProvider = ::heapSnapshot
        )
}
