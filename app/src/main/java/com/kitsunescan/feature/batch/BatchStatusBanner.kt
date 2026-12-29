package com.kitsunescan.feature.batch

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.R
import com.kitsunescan.core.data.BatchJobStatus
import com.kitsunescan.core.data.ProcessingJobRow
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.ai.BatchLiveProgress
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull

// currentIndex is the one-based position in this frozen selection, even on sparse retries.
// currentPageNumber refers to the original document; processedItems is not an ordinal.
private class BannerPages(private val job: ProcessingJobRow, progress: StateFlow<BatchLiveProgress?>) {
    private fun page(tick: BatchLiveProgress?): Int? = tick?.takeIf {
        it.jobId == job.id && it.totalItems == job.totalItems && !it.currentItemId.isNullOrBlank() &&
            it.currentIndex in 1..job.totalItems
    }?.currentIndex

    // Reopening from S12 must have the current page even before the collector starts.
    val initial = page(progress.value) ?: 0
    // Keep the last real page when the worker clears the flow before Room delivers the result.
    val updates = progress.mapNotNull(::page).distinctUntilChanged()
}

@Composable
internal fun currentBatchPage(job: ProcessingJobRow, progress: StateFlow<BatchLiveProgress?>): Int {
    if (job.status != BatchJobStatus.RUNNING) return 0
    return key(job.id, job.totalItems, progress) {
        val pages = remember { BannerPages(job, progress) }
        val current by pages.updates.collectAsStateWithLifecycle(initialValue = pages.initial)
        current
    }
}

@Composable
internal fun BatchStatusBanner(
    job: ProcessingJobRow,
    progress: StateFlow<BatchLiveProgress?>,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    enabled: Boolean = true
) {
    val running = job.status == BatchJobStatus.RUNNING || job.status == BatchJobStatus.QUEUED
    val status = if (running) {
        pluralStringResource(R.plurals.batch_banner_pages, job.totalItems,
            currentBatchPage(job, progress), job.totalItems)
    } else if (job.status == BatchJobStatus.PARTIAL_FAILED) {
        stringResource(R.string.batch_banner_partial)
    } else batchStatusLabel(job.status)
    val colors = MaterialTheme.colorScheme
    val container = when (job.status) {
        BatchJobStatus.COMPLETED -> colors.primaryContainer
        BatchJobStatus.PARTIAL_FAILED -> colors.tertiaryContainer
        BatchJobStatus.FAILED -> colors.errorContainer
        BatchJobStatus.CANCELLED -> colors.surfaceVariant
        else -> colors.secondaryContainer
    }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(bottom = ScanSpacing.small),
        shape = MaterialTheme.shapes.extraLarge,
        color = container
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).height(ScanSpacing.touch)
                    .clickable(enabled = enabled, role = Role.Button, onClick = onOpen)
                    .testTag("batch-status-banner")
                    .padding(horizontal = ScanSpacing.grid),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)
            ) {
                Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                    val glyphSize = if (job.status == BatchJobStatus.RUNNING) 18.dp else 24.dp
                    Box(Modifier.size(glyphSize)) {
                        ScanGlyph(ScanIcon.AI, stringResource(R.string.editor_tool_ai))
                    }
                    if (job.status == BatchJobStatus.RUNNING) {
                        CircularProgressIndicator(
                            modifier = Modifier.requiredSize(28.dp).testTag("batch-banner-spinner"),
                            strokeWidth = 2.dp,
                            color = colors.primary
                        )
                    }
                }
                // The icon stays centered independently of the text's font metrics.
                BoxWithConstraints(Modifier.weight(1f)) {
                    val measurer = rememberTextMeasurer()
                    val gap = with(LocalDensity.current) { ScanSpacing.small.roundToPx() }
                    val available = constraints.maxWidth - gap
                    var style = MaterialTheme.typography.labelLarge
                    // Reserve the full value plus an ellipsis. If space is tight,
                    // shrink both labels together, never the page count alone.
                    while (style.fontSize.value > 10f &&
                        measurer.measure(status + "…", style, softWrap = false).size.width > available
                    ) {
                        style = style.copy(fontSize = (style.fontSize.value - 1f).coerceAtLeast(10f).sp)
                    }
                    // Keep measurement and rendering on the same text layout path.
                    val value = AnnotatedString(status)
                    val valueWidth = with(LocalDensity.current) {
                        measurer.measure(value, style, maxLines = 1).size.width.toDp()
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
                        Text(AnnotatedString(job.documentName), Modifier.weight(1f).alignByBaseline().testTag("batch-banner-name"),
                            style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(value, Modifier.widthIn(min = valueWidth).alignByBaseline().testTag("batch-banner-value"),
                            style = style, maxLines = 1, textAlign = TextAlign.End)
                    }
                }
            }
            if (!running) {
                ScanIconButton(ScanIcon.CLOSE, stringResource(R.string.close), onDismiss,
                    modifier = Modifier.testTag("batch-banner-dismiss"), enabled = enabled)
            }
        }
    }
}
