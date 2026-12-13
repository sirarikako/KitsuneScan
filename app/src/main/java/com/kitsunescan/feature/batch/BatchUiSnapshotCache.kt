package com.kitsunescan.feature.batch

import com.kitsunescan.core.data.ProcessingJobItemRow
import com.kitsunescan.core.data.ProcessingJobRow
import com.kitsunescan.engine.ai.BatchLiveProgress

internal data class BatchUiSnapshot(
    val job: ProcessingJobRow,
    val items: List<ProcessingJobItemRow>,
    val liveProgress: BatchLiveProgress? = null
)

/**
 * In-memory snapshot cache for S12 batch progress restoration when returning from background.
 *
 * Live Room subscriptions remain the authoritative source of truth. This cache only seeds
 * initial frames so re-opening S12 does not flash a loading spinner or 0% progress bar,
 * while rejecting stale updates or cross-job contamination.
 */
internal class BatchUiSnapshotCache(private val maxEntries: Int = 8) {
    private val lock = Any()
    private val snapshots = LinkedHashMap<String, BatchUiSnapshot>(maxEntries, 0.75f, true)

    fun get(jobId: String): BatchUiSnapshot? = synchronized(lock) {
        snapshots[jobId]
    }

    fun update(
        job: ProcessingJobRow,
        items: List<ProcessingJobItemRow>? = null,
        liveProgress: BatchLiveProgress? = null
    ): BatchUiSnapshot = synchronized(lock) {
        val existing = snapshots[job.id]
        // Reject out-of-order / stale job snapshots.
        if (existing != null && job.updatedAt < existing.job.updatedAt) {
            return existing
        }
        val validItems = items
            ?.takeIf { list -> list.all { it.jobId == job.id } }
            ?.takeIf { it.isNotEmpty() || existing == null }
            ?: existing?.items.orEmpty()

        val validLive = liveProgress
            ?.takeIf { it.jobId == job.id && it.processedItems >= job.completedItems + job.failedItems }
            ?: existing?.liveProgress?.takeIf {
                it.jobId == job.id && it.processedItems >= job.completedItems + job.failedItems
            }

        val next = BatchUiSnapshot(job = job, items = validItems, liveProgress = validLive)
        snapshots[job.id] = next
        while (snapshots.size > maxEntries) {
            snapshots.remove(snapshots.keys.first())
        }
        next
    }

    fun remove(jobId: String) = synchronized(lock) {
        snapshots.remove(jobId)
    }

    fun clear() = synchronized(lock) {
        snapshots.clear()
    }
}
