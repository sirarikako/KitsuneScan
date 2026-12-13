package com.kitsunescan.feature.batch

import com.kitsunescan.core.data.BatchItemStatus
import com.kitsunescan.core.data.BatchJobStatus
import com.kitsunescan.core.data.ProcessingJobItemRow
import com.kitsunescan.core.data.ProcessingJobRow
import com.kitsunescan.engine.ai.BatchLiveProgress
import com.kitsunescan.engine.ai.BatchStage
import org.junit.Assert.*
import org.junit.Test

class BatchUiSnapshotCacheTest {

    private fun job(
        id: String = "job-1",
        status: String = BatchJobStatus.RUNNING,
        completed: Int = 1,
        failed: Int = 0,
        updatedAt: Long = 100L
    ) = ProcessingJobRow(
        id = id,
        documentId = "doc-1",
        documentName = "Doc",
        modelId = "m1",
        modelName = "Model",
        modelVersion = "1",
        modelSha256 = "abc",
        backend = "CPU",
        serializedParameters = "{}",
        status = status,
        totalItems = 3,
        completedItems = completed,
        failedItems = failed,
        createdAt = 10L,
        updatedAt = updatedAt
    )

    private fun item(id: String, jobId: String = "job-1", pageId: String = "p1", status: String = BatchItemStatus.PENDING) =
        ProcessingJobItemRow(
            id = id,
            jobId = jobId,
            pageId = pageId,
            position = 0,
            pageNumber = 1,
            expectedHeadRevisionId = "r1",
            expectedHeadGeneration = 1L,
            expectedGeometryId = "g1",
            status = status,
            updatedAt = 100L
        )

    @Test
    fun retainsLatestSnapshotAndRejectsStaleUpdates() {
        val cache = BatchUiSnapshotCache()
        val j1 = job(completed = 1, updatedAt = 200L)
        val items1 = listOf(item("i1", status = BatchItemStatus.COMPLETED))
        val live1 = BatchLiveProgress("job-1", "Doc", "i2", 2, 2, 3, 1, 0, 2, 4, BatchStage.INFERRING)

        cache.update(j1, items1, live1)
        val snap = cache.get("job-1")
        assertNotNull(snap)
        assertEquals(1, snap!!.job.completedItems)
        assertEquals(1, snap.items.size)
        assertEquals(live1, snap.liveProgress)

        // Older updatedAt must be ignored.
        val stale = job(completed = 0, updatedAt = 150L)
        cache.update(stale, emptyList(), null)
        assertEquals(1, cache.get("job-1")!!.job.completedItems)
        assertEquals(1, cache.get("job-1")!!.items.size)
    }

    @Test
    fun rejectsCrossJobItemsAndStaleLiveProgress() {
        val cache = BatchUiSnapshotCache()
        val j1 = job(id = "job-1", completed = 2, updatedAt = 300L)
        val wrongItems = listOf(item("i1", jobId = "job-other"))
        val staleLive = BatchLiveProgress("job-1", "Doc", "i1", 1, 1, 3, 0, 0, 1, 4, BatchStage.INFERRING)
        val otherLive = BatchLiveProgress("job-other", "Other", "i1", 1, 1, 3, 2, 0, 1, 4, BatchStage.INFERRING)

        cache.update(j1, wrongItems, staleLive)
        assertTrue(cache.get("job-1")!!.items.isEmpty())
        assertNull(cache.get("job-1")!!.liveProgress)

        cache.update(j1, listOf(item("i1", jobId = "job-1")), otherLive)
        assertEquals(1, cache.get("job-1")!!.items.size)
        assertNull(cache.get("job-1")!!.liveProgress)
    }
}
