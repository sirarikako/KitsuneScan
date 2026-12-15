package com.kitsunescan.feature.batch

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kitsunescan.core.data.BatchJobStatus
import com.kitsunescan.core.data.ProcessingJobRow
import com.kitsunescan.engine.ai.BatchLiveProgress
import com.kitsunescan.engine.ai.BatchStage
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BatchBannerTest {
    @get:Rule val ui = createComposeRule()

    private val job = ProcessingJobRow(
        id = "job", documentId = "doc", documentName = "Long document 扫描页 ".repeat(10),
        modelId = "id", modelName = "model", modelVersion = "1", modelSha256 = "",
        backend = "CPU", serializedParameters = "{}", status = BatchJobStatus.RUNNING,
        totalItems = 2, completedItems = 0, failedItems = 0, createdAt = 0, updatedAt = 0
    )
    private val tick = BatchLiveProgress(job.id, job.documentName, "item", 8, 1, 2, 0, 0,
        tileCompleted = 1, tileTotal = 2, stage = BatchStage.INFERRING)

    @Test fun narrowBannerKeepsLivePercentVisibleAtDoubleFontScale() {
        val flow = MutableStateFlow<BatchLiveProgress?>(tick)
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                Box(Modifier.width(280.dp)) {
                    BatchStatusBanner(job, flow, onOpen = {}, onDismiss = {})
                }
            }
        }
        val banner = ui.onNodeWithTag("batch-status-banner")
        val name = ui.onNodeWithTag("batch-banner-name", useUnmergedTree = true)
        val value = ui.onNodeWithTag("batch-banner-value", useUnmergedTree = true)
        val right = value.fetchSemanticsNode().boundsInRoot.right
        banner.assertHeightIsEqualTo(48.dp)
        fun verify(text: String) {
            value.assertTextEquals(text)
            val results = mutableListOf<TextLayoutResult>()
            value.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            assertFalse(results.single().hasVisualOverflow)
            val bounds = value.fetchSemanticsNode().boundsInRoot
            assertTrue(bounds.left >= name.fetchSemanticsNode().boundsInRoot.right)
            assertEquals(right, bounds.right, 1f)
        }
        verify("25%")
        ui.runOnIdle { flow.value = tick.copy(jobId = "other", completedItems = 1) }
        verify("25%")
        ui.runOnIdle { flow.value = tick.copy(completedItems = 1, stage = BatchStage.SAVING) }
        verify("100%")
        ui.runOnIdle { flow.value = null }
        verify("100%")
    }
}
