package com.kitsunescan.engine.ai

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.kitsunescan.KitsuneScanApplication
import java.io.File
import java.util.Timer
import kotlin.concurrent.schedule

/** Relative times only. Never retain a job, page, document name, image, path or exception. */
internal class BatchSamples {
    private val recent = ArrayDeque<String>()
    private val events = ArrayDeque<String>()
    private var lastBeat = 0L

    fun add(elapsed: Long, uptime: Long, cpu: Long, event: String, state: String) {
        val gap = elapsed - lastBeat
        val line = "$elapsed $uptime $cpu $event $state"
        if (event == "tick") {
            lastBeat = elapsed
            if (gap >= 3000) keep("gap=${gap}ms $line")
        } else keep(line)
        recent.addLast(line)
        if (recent.size > 90) recent.removeFirst()
    }

    private fun keep(line: String) {
        events.addLast(line)
        if (events.size > 20) events.removeFirst()
    }

    fun report() = buildString {
        appendLine("Batch v2 | elapsed uptime processCPU (ms) event state | memory in KiB")
        events.filterNot { it in recent }.forEach { appendLine(it) }
        recent.forEach { appendLine(it) }
    }
}

// Read only numeric counters. Never copy raw proc lines into the report.
internal fun batchMemory(lines: Sequence<String>): String {
    var rss: Long? = null
    var anon: Long? = null
    var swap: Long? = null
    fun kb(line: String) = line.substringAfter(':').trim().removeSuffix(" kB").toLongOrNull()
        ?.takeIf { it >= 0 }
    for (line in lines) {
        when {
            line.startsWith("VmRSS:") -> rss = kb(line)
            line.startsWith("RssAnon:") -> anon = kb(line)
            line.startsWith("VmSwap:") -> swap = kb(line)
        }
    }
    val total = if (anon != null && swap != null) anon + swap else null
    return "rss=${rss ?: "?"} anonSwap=${total ?: "?"}"
}

private inline fun <T> probe(read: () -> T): T? = try {
    read()
} catch (_: Exception) {
    null
}

// Only called by the sampler, outside the lock shared with lifecycle callbacks.
private fun processState(app: Context): String {
    val importance = probe {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        info.importance.takeIf { it > 0 }
    }
    val memory = probe { File("/proc/self/status").useLines { batchMemory(it) } }
    val restricted = probe { app.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted }
    val exempt = probe {
        app.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(app.packageName)
    }
    return "imp=${importance ?: "?"} ${memory ?: "rss=? anonSwap=?"} " +
        "bgRestricted=${restricted ?: "?"} batteryExempt=${exempt ?: "?"}"
}

/** One independent thread so stalled coroutine dispatchers still leave evidence. */
internal class BatchTrace private constructor(private val backend: String) {
    private val start = SystemClock.elapsedRealtime()
    private val up = SystemClock.uptimeMillis()
    private val cpu = Process.getElapsedCpuTime()
    private val samples = BatchSamples()
    private val timer = Timer("batch-sampler", true)
    @Volatile private var page = 0
    @Volatile private var step = "start"
    @Volatile private var engine = "-"
    @Volatile private var posted = "-"
    @Volatile private var closed = false

    fun progress(value: BatchLiveProgress) {
        if (page != value.currentIndex) engine = "-"
        page = value.currentIndex
        step = "${value.stage}:${value.tileCompleted}/${value.tileTotal}"
    }

    fun worker(value: String) { engine = value }
    fun stage(value: String) { step = value }
    fun notified(value: BatchLiveProgress) { posted = "${value.currentIndex}:${value.notificationValue}" }

    @Synchronized
    fun record(event: String, diagnostics: String = "") {
        if (closed) return
        val visibility = if (KitsuneScanApplication.isInBackground) "BG" else "FG"
        samples.add(SystemClock.elapsedRealtime() - start, SystemClock.uptimeMillis() - up,
            Process.getElapsedCpuTime() - cpu, event, "$visibility p$page $step worker=$engine notify=$posted$diagnostics")
    }

    @Synchronized
    fun finish() {
        record("end")
        closed = true
        timer.cancel()
        if (active === this) active = null
    }

    @Synchronized private fun snapshot() = "requested=$backend\n" + samples.report()

    companion object {
        @Volatile var active: BatchTrace? = null
            private set
        @Volatile private var latest: BatchTrace? = null
        fun available(): Boolean = latest != null
        fun report(): String? = latest?.snapshot()
        fun start(context: Context, backend: String): BatchTrace {
            val app = context.applicationContext
            val label = backend.uppercase().takeIf { it in setOf("CPU", "NPU", "AUTO") } ?: "other"
            val trace = BatchTrace(label)
            active = trace
            latest = trace
            trace.record("start")
            trace.timer.schedule(0L, 1000L) {
                val before = SystemClock.elapsedRealtime()
                val state = processState(app)
                trace.record("tick", " $state probeMs=${SystemClock.elapsedRealtime() - before}")
            }
            return trace
        }
    }
}
