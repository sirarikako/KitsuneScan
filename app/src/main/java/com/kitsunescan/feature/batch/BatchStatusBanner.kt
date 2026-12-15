package com.kitsunescan.feature.batch

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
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

/** Read tile ticks here, not in the screen that also hosts the document grid. */
@Composable
internal fun BatchStatusBanner(
    job: ProcessingJobRow,
    progress: StateFlow<BatchLiveProgress?>,
    onOpen: () -> Unit,
    onDismiss: () -> Unit
) {
    val running = job.status == BatchJobStatus.RUNNING || job.status == BatchJobStatus.QUEUED
    val status = if (running) {
        val live by progress.collectAsStateWithLifecycle()
        val fraction = rememberBatchProgress(job, live)
        "${(fraction * 100).toInt()}%"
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
                val style = MaterialTheme.typography.labelLarge
                Text(job.documentName, Modifier.weight(1f).testTag("batch-banner-name"),
                    style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // Measure the trailing value first. Only the name yields width.
                Text(status, Modifier.testTag("batch-banner-value"),
                    autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = style.fontSize),
                    style = style, maxLines = 1, softWrap = false)
            }
            if (!running) {
                ScanIconButton(ScanIcon.CLOSE, stringResource(R.string.close), onDismiss,
                    modifier = Modifier.testTag("batch-banner-dismiss"))
            }
        }
    }
}
