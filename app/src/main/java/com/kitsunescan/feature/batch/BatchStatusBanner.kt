package com.kitsunescan.feature.batch

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.sp
import com.kitsunescan.R
import com.kitsunescan.core.data.BatchJobStatus
import com.kitsunescan.core.data.ProcessingJobRow
import com.kitsunescan.core.designsystem.*

/** Only settled pages count here. Detailed tile progress belongs to S12. */
@Composable
internal fun BatchStatusBanner(
    job: ProcessingJobRow,
    onOpen: () -> Unit,
    onDismiss: () -> Unit
) {
    val running = job.status == BatchJobStatus.RUNNING || job.status == BatchJobStatus.QUEUED
    val status = if (running) {
        // failedItems already includes pages skipped due to a conflict.
        pluralStringResource(R.plurals.batch_banner_pages, job.totalItems,
            job.completedItems + job.failedItems, job.totalItems)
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
                    .clickable(role = Role.Button, onClick = onOpen)
                    .testTag("batch-status-banner")
                    .padding(horizontal = ScanSpacing.grid),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)
            ) {
                ScanGlyph(ScanIcon.AI, stringResource(R.string.editor_tool_ai))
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
                    modifier = Modifier.testTag("batch-banner-dismiss"))
            }
        }
    }
}
