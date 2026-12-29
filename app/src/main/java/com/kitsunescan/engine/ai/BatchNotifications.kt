package com.kitsunescan.engine.ai

import android.app.NotificationManager
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Each page starts immediately. Only the newest fraction survives until the next tick. */
internal class BatchNotificationTicker(
    private val scope: CoroutineScope,
    publish: (BatchLiveProgress) -> Unit
) {
    // Never call Binder under the sampling lock or on the producer's page-transition path.
    private val updates = Channel<BatchLiveProgress>(Channel.CONFLATED)
    private val publisher = scope.launch {
        for (update in updates) publish(update)
    }
    private var latest: BatchLiveProgress? = null
    private var lastValue = -1
    private var timer: Job? = null

    @Synchronized
    fun offer(progress: BatchLiveProgress) {
        val newPage = latest?.currentIndex != progress.currentIndex
        latest = progress
        if (!newPage) return
        timer?.cancel()
        lastValue = -1
        flush()
        timer = scope.launch {
            while (isActive) {
                delay(500)
                synchronized(this@BatchNotificationTicker) {
                    if (isActive) flush()
                }
            }
        }
    }

    private fun flush() {
        val progress = latest ?: return
        val value = progress.notificationValue
        if (value != lastValue) {
            updates.trySend(progress)
            lastValue = value
        }
    }

    suspend fun close() {
        synchronized(this) {
            timer?.cancel()
            latest = null
            updates.cancel()
        }
        // No stale progress may be posted after stopForeground or the next job.
        withContext(NonCancellable) { publisher.cancelAndJoin() }
    }
}

internal val BatchLiveProgress.notificationValue get() = (overallFraction * 10_000).toInt()

/** Serialize acknowledgement with posting, including the gap after Room commits the result. */
internal class BatchResultGate {
    private val visible = mutableSetOf<String>()
    private val pending = mutableSetOf<String>()

    @Synchronized fun begin(id: String) { pending.add(id) }
    @Synchronized fun leave(id: String) { visible.remove(id) }
    @Synchronized fun enter(id: String) { visible.add(id) }
    @Synchronized fun acknowledge(id: String, clear: () -> Unit) {
        pending.remove(id)
        clear()
    }
    @Synchronized fun finish(id: String, post: () -> Unit) {
        if (pending.remove(id) && id !in visible) post()
    }
}

internal object BatchResults {
    const val NOTIFICATION_ID = 3041
    val gate = BatchResultGate()

    fun clear(context: Context, id: String) = gate.acknowledge(id) {
        context.getSystemService(NotificationManager::class.java).cancel(id, NOTIFICATION_ID)
    }
}
