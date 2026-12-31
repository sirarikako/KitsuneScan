package com.kitsunescan.feature.batch

import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.data.BatchJobStatus
import com.kitsunescan.core.data.ProcessingJobRow
import com.kitsunescan.engine.ai.BatchLiveProgress
import com.kitsunescan.engine.ai.BatchStage
import java.util.Locale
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

    @Test fun returningFromDetailsUsesLivePageOnFirstComposition() {
        val live = MutableStateFlow<BatchLiveProgress?>(BatchLiveProgress(
            jobId = job.id, documentName = job.documentName, currentItemId = "second",
            currentPageNumber = 40, currentIndex = 2, totalItems = 2, completedItems = 1, failedItems = 0
        ))
        val frames = mutableListOf<Int>()
        ui.setContent {
            val page = currentBatchPage(job, live)
            SideEffect { frames.add(page) }
        }
        ui.runOnIdle { assertEquals(2, frames.first()) }
    }

    @Test fun narrowBannerKeepsCurrentPageVisibleAtDoubleFontScale() = checkLayout(2f)

    @Test fun documentAndCountShareBaselineAtNormalFontScale() = checkLayout(1f)

    @Test fun chinesePageSuffixAtNormalFontScale() = checkLayout(1f, Locale.SIMPLIFIED_CHINESE)

    @Test fun chinesePageSuffixAtDoubleFontScale() = checkLayout(2f, Locale.SIMPLIFIED_CHINESE)

    private fun checkLayout(scale: Float, locale: Locale = Locale.ENGLISH) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
        val localized = context.createConfigurationContext(config)
        val unit = if (locale == Locale.ENGLISH) " pages" else "页"
        val current = mutableStateOf(job.copy(status = BatchJobStatus.QUEUED, totalItems = 20))
        val live = MutableStateFlow<BatchLiveProgress?>(null)
        fun tick(index: Int, row: ProcessingJobRow = current.value) = BatchLiveProgress(
            jobId = row.id, documentName = row.documentName, currentItemId = "item-$index",
            currentPageNumber = index * 2, currentIndex = index, totalItems = row.totalItems,
            completedItems = row.completedItems, failedItems = row.failedItems
        )
        ui.setContent {
            CompositionLocalProvider(
                LocalConfiguration provides config,
                LocalContext provides localized,
                LocalDensity provides Density(LocalDensity.current.density, scale)
            ) {
                Box(Modifier.width(280.dp)) {
                    BatchStatusBanner(current.value, live, onOpen = {}, onDismiss = {})
                }
            }
        }
        val banner = ui.onNodeWithTag("batch-status-banner")
        val name = ui.onNodeWithTag("batch-banner-name", useUnmergedTree = true)
        val value = ui.onNodeWithTag("batch-banner-value", useUnmergedTree = true)
        val right = value.fetchSemanticsNode().boundsInRoot.right
        banner.assertHeightIsEqualTo(48.dp)
        val spinner = ui.onNodeWithTag("batch-banner-spinner", useUnmergedTree = true)
        spinner.assertDoesNotExist()
        val icon = ui.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription),
            useUnmergedTree = true)
        icon.assertWidthIsEqualTo(24.dp)
        fun layout(node: SemanticsNodeInteraction): TextLayoutResult {
            val results = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            return results.single()
        }
        fun verify(text: String) {
            ui.waitUntil(10_000) {
                ui.onAllNodes(hasTestTag("batch-banner-value") and hasText(text), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            value.assertTextEquals(text)
            val title = layout(name)
            val count = layout(value)
            assertEquals(1, title.lineCount)
            assertTrue(title.isLineEllipsized(0))
            assertFalse("$text at scale=$scale, size=${count.size}, " +
                "paragraph=${count.multiParagraph.width}x${count.multiParagraph.height}, " +
                "constraints=${count.layoutInput.constraints}", count.hasVisualOverflow)
            assertEquals(text.length, count.getLineEnd(0, visibleEnd = true))
            assertEquals(title.layoutInput.style.fontSize, count.layoutInput.style.fontSize)
            assertEquals(title.layoutInput.style.fontWeight, count.layoutInput.style.fontWeight)
            val row = banner.fetchSemanticsNode().boundsInRoot
            assertEquals(row.center.y, icon.fetchSemanticsNode().boundsInRoot.center.y, 1f)
            assertEquals(name.fetchSemanticsNode().boundsInRoot.top + title.firstBaseline,
                value.fetchSemanticsNode().boundsInRoot.top + count.firstBaseline, 1f)
            val bounds = value.fetchSemanticsNode().boundsInRoot
            assertTrue(bounds.left >= name.fetchSemanticsNode().boundsInRoot.right)
            assertEquals(right, bounds.right, 1f)
        }
        verify("0/20$unit")
        ui.runOnIdle {
            current.value = job.copy(totalItems = 1)
            live.value = tick(1)
        }
        verify(if (locale == Locale.ENGLISH) "1/1 page" else "1/1页")
        ui.runOnIdle {
            current.value = job.copy(totalItems = 7)
            live.value = tick(1)
        }
        verify("1/7$unit")
        spinner.assertIsDisplayed()
        icon.assertWidthIsEqualTo(18.dp)
        ui.runOnIdle {
            current.value = job.copy(documentName = "扫描文档".repeat(20),
                totalItems = 20, completedItems = 9, failedItems = 3)
            live.value = tick(13)
        }
        verify("13/20$unit")
        ui.runOnIdle { live.value = tick(13).copy(stage = BatchStage.INFERRING, tileCompleted = 8, tileTotal = 10) }
        verify("13/20$unit")
        ui.runOnIdle {
            current.value = job.copy(documentName = "Scanned document ".repeat(10),
                totalItems = 1000, completedItems = 999)
            live.value = tick(1000)
        }
        verify("1000/1000$unit")
        // Retry of item 2, not item 1000. Ignore the old tick while queued and unrelated jobs.
        ui.runOnIdle { current.value = current.value.copy(status = BatchJobStatus.QUEUED) }
        verify("0/1000$unit")
        spinner.assertDoesNotExist()
        ui.runOnIdle {
            live.value = tick(5).copy(jobId = "other")
            current.value = current.value.copy(status = BatchJobStatus.RUNNING)
        }
        verify("0/1000$unit")
        ui.runOnIdle { live.value = tick(2) }
        verify("2/1000$unit")
        ui.runOnIdle { live.value = null }
        verify("2/1000$unit")
    }
}
