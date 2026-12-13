package com.kitsunescan.feature.batch

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.kitsunescan.R
import com.kitsunescan.core.data.ProcessingJobRow
import com.kitsunescan.core.designsystem.ScanMotion
import com.kitsunescan.core.designsystem.ScanSpacing

@Composable
internal fun BatchStatusBanner(
    runningBatchJob: ProcessingJobRow?,
    visible: Boolean,
    interactionEnabled: Boolean,
    onOpenBatchJob: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var displayedJob by remember { mutableStateOf(runningBatchJob) }
    if (runningBatchJob != null) {
        displayedJob = runningBatchJob
    }

    AnimatedVisibility(
        visible = visible && runningBatchJob != null,
        enter = expandVertically(ScanMotion.bannerTween()) + fadeIn(ScanMotion.bannerTween()),
        exit = shrinkVertically(ScanMotion.bannerTween()) + fadeOut(ScanMotion.bannerTween()),
        modifier = modifier
    ) {
        val job = runningBatchJob ?: displayedJob
        if (job != null) {
            FilledTonalButton(
                onClick = { if (interactionEnabled) onOpenBatchJob(job.id) },
                enabled = interactionEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = ScanSpacing.small)
                    .testTag("batch-status-banner")
            ) {
                Text(
                    stringResource(
                        R.string.batch_banner_running,
                        job.documentName,
                        job.completedItems + job.failedItems,
                        job.totalItems
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
