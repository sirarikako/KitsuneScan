package com.kitsunescan.engine.ai

import com.kitsunescan.core.data.BatchJobStatus
import com.kitsunescan.core.data.ProcessingJobRow
import org.junit.Assert.assertEquals
import org.junit.Test

class BatchProgressTest {
    private val job = ProcessingJobRow(
        id = "job", documentId = "doc", documentName = "Scan",
        modelId = "id", modelName = "model", modelVersion = "1", modelSha256 = "",
        backend = "CPU", serializedParameters = "{}", status = BatchJobStatus.RUNNING,
        totalItems = 4, completedItems = 0, failedItems = 0, createdAt = 0, updatedAt = 0
    )
    private val first = BatchLiveProgress(
        job.id, job.documentName, "first", 3, 1, job.totalItems, 0, 0,
        tileCompleted = 3, tileTotal = 4, stage = BatchStage.INFERRING
    )

    @Test fun savingAndSwitchingPagesNeverDropOrDoubleCountTiles() {
        val saved = job.copy(completedItems = 1)
        val saving = first.copy(stage = BatchStage.SAVING, tileCompleted = 0, tileTotal = 0)
        val next = saving.copy(currentItemId = "next", currentPageNumber = 5,
            currentIndex = 2, completedItems = 1, stage = BatchStage.PREPARING)
        val half = next.copy(stage = BatchStage.INFERRING, tileCompleted = 5, tileTotal = 10)
        assertEquals(.1875f, first.overallFraction, 0f)
        assertEquals(.25f, saving.overallFraction, 0f)
        assertEquals(saving.overallFraction, next.overallFraction, 0f)
        assertEquals(.25f, saved.overallProgress(first, 0f), 0f)
        assertEquals(.25f, saved.overallProgress(saving, .25f), 0f)
        assertEquals(.375f, job.overallProgress(half, .25f), 0f)
        assertEquals(.375f, saved.overallProgress(null, .375f), 0f)
        assertEquals(1f, job.copy(completedItems = 4, status = BatchJobStatus.COMPLETED)
            .overallProgress(null, .95f), 0f)
    }

    @Test fun retriesCountProcessedItemsInsteadOfPageNumbersAndIgnoreOldProgress() {
        val retry = first.copy(completedItems = 2, failedItems = 1, tileCompleted = 1, tileTotal = 2)
        val resumed = job.copy(completedItems = 2, failedItems = 1)
        assertEquals(.875f, resumed.overallProgress(retry, 0f), 0f)
        assertEquals(.75f, resumed.overallProgress(retry.copy(jobId = "other"), 0f), 0f)
        for (status in listOf(BatchJobStatus.PAUSED_INTERRUPTED, BatchJobStatus.CANCELLED, BatchJobStatus.QUEUED)) {
            assertEquals(.75f, resumed.copy(status = status).overallProgress(retry, 1f), 0f)
        }
    }
}
