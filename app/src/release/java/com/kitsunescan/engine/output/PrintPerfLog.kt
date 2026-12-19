package com.kitsunescan.engine.output

/** Release stub: disables print diagnostic logging, timing, and heap queries completely. */
internal object PrintPerfLog {
    const val ENABLED = false
    const val TAG = "KitsunePrintPerf"

    @Suppress("UNUSED_PARAMETER")
    fun log(message: String) {}

    fun nowNanos(): Long = 0L

    fun heapSnapshot(): String = ""

    @Suppress("UNUSED_PARAMETER")
    fun createSession(pageCount: Int, perSheet: Int, sheetCount: Int): PrintPerfSession? = null
}
