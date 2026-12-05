package com.kitsunescan.engine.ai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.kitsunescan.MainActivity
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * User-initiated Android mediaProcessing foreground service for multi-page local AI restoration.
 *
 * Publishes live page/tile progress notifications, supports notification cancel/re-entry, and handles
 * Android 15+ mediaProcessing timeout callbacks by pausing unfinished pages cleanly for S34 recovery.
 */
class BatchRestorationService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val queue = ConcurrentLinkedQueue<String>()
    private val draining = AtomicBoolean(false)
    @Volatile private var currentJobId: String? = null
    @Volatile private var activeBatchManager: BatchRestorationManager? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel()
        val action = intent?.action
        val jobId = intent?.getStringExtra(EXTRA_JOB_ID)

        if (action == ACTION_CANCEL_JOB && !jobId.isNullOrBlank()) {
            serviceScope.launch {
                runCatching { ScanData.get(applicationContext).batch.cancelJob(jobId) }
            }
            return START_NOT_STICKY
        }

        if (action == ACTION_RUN_JOB && !jobId.isNullOrBlank()) {
            promoteToForeground(buildStartingNotification(jobId))
            if (!queue.contains(jobId) && currentJobId != jobId) {
                queue.add(jobId)
            }
            drainQueue()
            return START_NOT_STICKY
        }

        if (currentJobId == null && queue.isEmpty()) {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        activeBatchManager?.interruptJobForTimeout(currentJobId)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun drainQueue() {
        if (!draining.compareAndSet(false, true)) return
        serviceScope.launch {
            try {
                val data = ScanData.get(applicationContext)
                activeBatchManager = data.batch
                while (true) {
                    val nextJobId = queue.poll() ?: break
                    currentJobId = nextJobId
                    try {
                        data.batch.runJob(nextJobId) { progress ->
                            updateNotification(progress)
                        }
                    } catch (_: CancellationException) {
                        // Job was cancelled or paused via timeout/onDestroy; ensure DB does not stay active.
                        runCatching { data.batch.ensureJobNotStuckActive(nextJobId) }
                    } catch (error: Exception) {
                        runCatching {
                            data.batch.ensureJobNotStuckActive(
                                nextJobId,
                                error.message ?: error.javaClass.simpleName
                            )
                        }
                    } finally {
                        currentJobId = null
                    }
                }
            } finally {
                draining.set(false)
                if (queue.isEmpty()) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    drainQueue()
                }
            }
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(NOTIFICATION_CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.batch_notification_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.batch_notification_channel_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun promoteToForeground(notification: Notification) {
        // Call platform API directly on minSdk 36+; androidx ServiceCompat Api34Impl masks out API 35+ mediaProcessing.
        startForeground(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        )
    }

    private fun updateNotification(progress: BatchLiveProgress) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildProgressNotification(progress))
    }

    private fun buildStartingNotification(jobId: String): Notification {
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_scan_ai)
            .setContentTitle(getString(R.string.batch_notification_title))
            .setContentText(getString(R.string.ai_progress_preparing))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
            .setContentIntent(openJobPendingIntent(jobId))
            .addAction(0, getString(R.string.cancel), cancelJobPendingIntent(jobId))
            .build()
    }

    private fun buildProgressNotification(progress: BatchLiveProgress): Notification {
        val processed = progress.completedItems + progress.failedItems
        val text = if (progress.stage == BatchStage.INFERRING && progress.tileTotal > 0) {
            getString(
                R.string.batch_notification_page_tile,
                progress.currentIndex,
                progress.totalItems,
                progress.tileCompleted,
                progress.tileTotal
            )
        } else {
            getString(R.string.batch_notification_page, progress.currentIndex, progress.totalItems)
        }
        val indeterminate = progress.totalItems <= 0 || (processed == 0 && progress.tileTotal <= 0)
        val max = if (progress.tileTotal > 0) progress.totalItems * 100 else progress.totalItems.coerceAtLeast(1)
        val current = if (progress.tileTotal > 0) {
            (processed * 100 + (progress.tileCompleted * 100 / progress.tileTotal.coerceAtLeast(1))).coerceIn(0, max)
        } else {
            processed.coerceIn(0, max)
        }
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_scan_ai)
            .setContentTitle(getString(R.string.batch_notification_title_doc, progress.documentName))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(max, current, indeterminate)
            .setContentIntent(openJobPendingIntent(progress.jobId))
            .addAction(0, getString(R.string.cancel), cancelJobPendingIntent(progress.jobId))
            .build()
    }

    private fun openJobPendingIntent(jobId: String): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_JOB_ID, jobId)
        }
        return PendingIntent.getActivity(
            this,
            jobId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun cancelJobPendingIntent(jobId: String): PendingIntent {
        val intent = Intent(this, BatchRestorationService::class.java).apply {
            action = ACTION_CANCEL_JOB
            putExtra(EXTRA_JOB_ID, jobId)
        }
        return PendingIntent.getService(
            this,
            jobId.hashCode() xor 0x5A5A,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        const val NOTIFICATION_CHANNEL_ID = "kitsunescan_batch_restoration"
        const val NOTIFICATION_ID = 3040
        const val ACTION_RUN_JOB = "com.kitsunescan.action.RUN_BATCH_RESTORATION"
        const val ACTION_CANCEL_JOB = "com.kitsunescan.action.CANCEL_BATCH_RESTORATION"
        const val EXTRA_JOB_ID = "extra_job_id"
        const val EXTRA_OPEN_JOB_ID = "extra_open_job_id"
    }
}
