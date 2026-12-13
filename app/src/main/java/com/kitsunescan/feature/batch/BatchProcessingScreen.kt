package com.kitsunescan.feature.batch

import com.kitsunescan.engine.ai.choice
import com.kitsunescan.engine.ai.ProcessingChoice
import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.R
import com.kitsunescan.core.data.*
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.ai.BatchLiveProgress
import com.kitsunescan.engine.ai.BatchStage
import com.kitsunescan.engine.ai.overallProgress
import com.kitsunescan.engine.ai.LocalBackendChoice
import com.kitsunescan.engine.ai.LocalRestorationParameters
import com.kitsunescan.engine.ai.RestorationScalePlanner
import com.kitsunescan.feature.quality.QualitySheetControls
import com.kitsunescan.feature.settings.SettingsStart
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * S11 Batch Mode Sheet invoked from S04 Document Detail (all pages or multi-selected pages).
 */
@Composable
internal fun BatchAiSheet(
    source: ScanData,
    totalTargetPages: Int,
    isSelectionScope: Boolean,
    draftCountInScope: Int,
    hasActiveBatchJob: Boolean,
    launching: Boolean = false,
    importChoice: ProcessingChoice?,
    onChoiceChanged: (ProcessingChoice) -> Unit,
    onDismiss: () -> Unit,
    onOpenSettings: (SettingsStart) -> Unit,
    onStartBatch: (LocalRestorationParameters) -> Unit
) {
    val models by remember(source) { source.models.observeModels() }.collectAsStateWithLifecycle(emptyList())
    val aiParams by remember(source) { source.aiPreferences.state }.collectAsStateWithLifecycle(source.aiPreferences.current)
    val defaultModel = remember(models) { models.firstOrNull { it.isDefault } ?: models.firstOrNull() }
    var autoApplyConfirmed by remember { mutableStateOf(true) }

    val backendLabel = when (aiParams.backend) {
        LocalBackendChoice.AUTO -> stringResource(R.string.ai_backend_auto)
        LocalBackendChoice.NPU -> stringResource(R.string.ai_backend_npu)
        LocalBackendChoice.CPU -> stringResource(R.string.ai_backend_cpu)
    }

    ScanSheet(onDismissRequest = { if (!launching) onDismiss() }, skipPartiallyExpanded = true) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ScanSpacing.section, vertical = 4.dp)
                .padding(bottom = ScanSpacing.page),
            verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(R.string.ai_sheet_title), style = MaterialTheme.typography.titleLarge)
                Text(
                    text = stringResource(
                        if (isSelectionScope) R.string.batch_scope_selected else R.string.batch_scope_all,
                        totalTargetPages
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("batch-scope-label")
                )
            }

            if (defaultModel != null) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                    ),
                    modifier = Modifier.fillMaxWidth().testTag("batch-ai-local-card")
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = ScanSpacing.page, vertical = ScanSpacing.grid),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(ScanSpacing.grid)
                    ) {
                        ScanGlyph(ScanIcon.AI)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(stringResource(R.string.ai_local_title), style = MaterialTheme.typography.titleMedium)
                            Text(
                                stringResource(R.string.ai_local_offline_summary, defaultModel.displayName),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        ScanGlyph(ScanIcon.CHECK)
                    }
                }
            } else {
                OutlinedCard(modifier = Modifier.fillMaxWidth().testTag("batch-ai-no-model-card")) {
                    Column(
                        Modifier.fillMaxWidth().padding(ScanSpacing.grid),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(stringResource(R.string.models_empty_title), style = MaterialTheme.typography.titleSmall)
                        Text(
                            stringResource(R.string.ai_no_model_sheet_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FilledTonalButton(
                            enabled = !launching,
                            onClick = { onOpenSettings(SettingsStart.MODELS) },
                            modifier = Modifier.testTag("batch-ai-import-model")
                        ) {
                            Text(stringResource(R.string.ai_import_model_cta))
                        }
                    }
                }
            }

            val taskParams = QualitySheetControls(aiParams,
                importChoice ?: aiParams.choice, onChoiceChanged, enabled = !launching)
            SettingsEntry(
                icon = ScanIcon.SETTINGS,
                title = stringResource(R.string.ai_processing_settings),
                summary = stringResource(R.string.ai_processing_summary, backendLabel),
                onClick = { if (!launching) onOpenSettings(SettingsStart.LOCAL_AI) },
                modifier = Modifier.testTag("batch-ai-open-settings")
            )

            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !launching, role = Role.Checkbox) { autoApplyConfirmed = !autoApplyConfirmed }
                    .padding(vertical = 4.dp)
                    .testTag("batch-auto-apply-row"),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)
            ) {
                Checkbox(
                    checked = autoApplyConfirmed,
                    onCheckedChange = null,
                    enabled = !launching,
                    modifier = Modifier.testTag("batch-auto-apply-checkbox")
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.batch_auto_apply_label), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(R.string.batch_auto_apply_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (draftCountInScope > 0) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth().testTag("batch-draft-warning")
                ) {
                    Text(
                        stringResource(R.string.batch_draft_warning, draftCountInScope),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(ScanSpacing.grid)
                    )
                }
            }

            if (hasActiveBatchJob) {
                Text(
                    stringResource(R.string.batch_active_conflict),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Button(
                enabled = !launching && defaultModel != null && totalTargetPages > 0 && autoApplyConfirmed && !hasActiveBatchJob,
                onClick = { onStartBatch(taskParams) },
                modifier = Modifier.fillMaxWidth().testTag("batch-ai-start")
            ) {
                if (launching) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp).testTag("batch-ai-launching"),
                        strokeWidth = 2.dp
                    )
                    Spacer(Modifier.width(ScanSpacing.small))
                }
                Text(stringResource(R.string.batch_start_button, totalTargetPages))
            }
        }
    }
}

/**
 * S12 Batch Processing Progress & Task Status screen.
 * Allows leaving to run in background (mediaProcessing FGS continues), cancelling remaining pages,
 * resuming interrupted tasks, or retrying failed pages without re-running completed pages.
 */
@Composable
internal fun BatchProgressScreen(
    activity: Activity,
    source: ScanData,
    jobId: String,
    interactionEnabled: Boolean = true,
    snapshotCache: BatchUiSnapshotCache? = null,
    initialJob: ProcessingJobRow? = null,
    initialNotice: String? = null,
    onNoticeConsumed: () -> Unit = {},
    onPrepareClose: (suspend (ProcessingJobRow?, List<ProcessingJobItemRow>) -> Unit)? = null,
    onClose: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val fgsStartFailedText = stringResource(R.string.batch_fgs_start_failed)
    val cachedSnapshot = remember(snapshotCache, jobId) { snapshotCache?.get(jobId) }
    val seededJob = cachedSnapshot?.job ?: initialJob?.takeIf { it.id == jobId }
    val seededItems = cachedSnapshot?.items.orEmpty()
    val liveJob by remember(source, jobId) { source.batch.observeJob(jobId) }.collectAsStateWithLifecycle(seededJob)
    val liveItems by remember(source, jobId) { source.batch.observeItems(jobId) }.collectAsStateWithLifecycle(seededItems)
    val liveProgress by remember(source) { source.batch.liveProgress }.collectAsStateWithLifecycle(cachedSnapshot?.liveProgress)
    val job = liveJob ?: seededJob
    val items = if (liveItems.isNotEmpty()) liveItems else seededItems
    var askCancel by remember(jobId) { mutableStateOf(false) }
    var actionBusy by remember(jobId) { mutableStateOf(false) }
    var closing by remember(jobId) { mutableStateOf(false) }

    LaunchedEffect(snapshotCache, job, items, liveProgress) {
        val current = job ?: return@LaunchedEffect
        snapshotCache?.update(current, items, liveProgress)
    }

    LaunchedEffect(initialNotice) {
        if (!initialNotice.isNullOrBlank()) {
            onNoticeConsumed()
            snackbarHostState.showSnackbar(initialNotice)
        }
    }

    fun requestClose() {
        if (closing || !interactionEnabled) return
        val prepare = onPrepareClose
        if (prepare == null) {
            onClose()
            return
        }
        closing = true
        scope.launch {
            try {
                runCatching { prepare(job, items) }
            } finally {
                onClose()
            }
        }
    }

    BackHandler(enabled = interactionEnabled && !closing) { requestClose() }

    if (askCancel && job != null) {
        ScanDialog(
            onDismissRequest = { askCancel = false },
            title = { Text(stringResource(R.string.batch_cancel_confirm_title)) },
            text = { Text(stringResource(R.string.batch_cancel_confirm_message)) },
            confirmButton = {
                ScanDialogAction(ScanDialogActionRole.Destructive,
                    onClick = {
                        askCancel = false
                        actionBusy = true
                        scope.launch {
                            try {
                                source.batch.cancelJob(jobId)
                            } finally {
                                actionBusy = false
                            }
                        }
                    },
                    modifier = Modifier.testTag("batch-cancel-confirm")
                ) {
                    Text(stringResource(R.string.batch_cancel_remaining))
                }
            },
            dismissButton = {
                ScanDialogAction(ScanDialogActionRole.Secondary, onClick = { askCancel = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            ScanTopBar(
                title = { Text(stringResource(R.string.batch_progress_title), maxLines = 1) },
                navigationIcon = {
                    ScanIconButton(
                        ScanIcon.BACK,
                        stringResource(R.string.back),
                        ::requestClose,
                        Modifier.testTag("batch-back"),
                        enabled = interactionEnabled && !closing
                    )
                }
            )
        }
    ) { padding ->
        val currentJob = job
        if (currentJob == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }

        val activeLive = liveProgress?.takeIf {
            it.jobId == currentJob.id && currentJob.status == BatchJobStatus.RUNNING &&
                it.processedItems >= currentJob.completedItems + currentJob.failedItems
        }
        val isRunning = currentJob.status == BatchJobStatus.RUNNING || currentJob.status == BatchJobStatus.QUEUED
        val isPaused = currentJob.status == BatchJobStatus.PAUSED_INTERRUPTED
        val isRetryable = (currentJob.status == BatchJobStatus.PARTIAL_FAILED || currentJob.status == BatchJobStatus.FAILED) &&
            items.any { it.status == BatchItemStatus.FAILED || it.status == BatchItemStatus.SKIPPED_CONFLICT }

        Column(Modifier.fillMaxSize().padding(padding)) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ScanSpacing.page, vertical = ScanSpacing.small)
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(ScanSpacing.page),
                    verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            currentJob.documentName,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            batchStatusLabel(currentJob.status),
                            style = MaterialTheme.typography.labelMedium,
                            color = when (currentJob.status) {
                                BatchJobStatus.COMPLETED -> MaterialTheme.colorScheme.primary
                                BatchJobStatus.FAILED, BatchJobStatus.PARTIAL_FAILED -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.testTag("batch-job-status")
                        )
                    }

                    Text(
                        "${currentJob.modelName} · ${currentJob.backend}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    BatchOverallProgressBar(currentJob, activeLive)

                    Text(
                        stringResource(
                            R.string.batch_summary_counts,
                            activeLive?.completedItems ?: currentJob.completedItems,
                            currentJob.totalItems,
                            activeLive?.failedItems ?: currentJob.failedItems
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("batch-summary-counts")
                    )

                    if (isRunning) {
                        val liveText = if (activeLive == null) {
                            stringResource(R.string.ai_progress_preparing)
                        } else if (activeLive.stage == BatchStage.INFERRING && activeLive.tileTotal > 0) {
                            stringResource(
                                R.string.batch_live_page_tile,
                                activeLive.currentPageNumber,
                                activeLive.currentIndex,
                                activeLive.totalItems,
                                activeLive.tileCompleted,
                                activeLive.tileTotal
                            )
                        } else {
                            stringResource(
                                R.string.batch_live_page_stage,
                                activeLive.currentPageNumber,
                                activeLive.currentIndex,
                                activeLive.totalItems
                            )
                        }
                        Text(
                            liveText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.testTag("batch-live-detail")
                        )
                    }

                    if (!currentJob.errorMessage.isNullOrBlank()) {
                        Text(
                            currentJob.errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth().testTag("batch-items-list"),
                contentPadding = PaddingValues(horizontal = ScanSpacing.page, vertical = ScanSpacing.small),
                verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)
            ) {
                items(items, key = { it.id }) { item ->
                    val statusText = when (item.status) {
                        BatchItemStatus.PENDING -> stringResource(R.string.batch_item_pending)
                        BatchItemStatus.RUNNING -> stringResource(R.string.batch_item_running)
                        BatchItemStatus.COMPLETED -> stringResource(
                            R.string.batch_item_completed,
                            item.actualBackend ?: currentJob.backend
                        )
                        BatchItemStatus.FAILED -> stringResource(R.string.batch_item_failed)
                        BatchItemStatus.SKIPPED_CONFLICT -> stringResource(R.string.batch_item_conflict)
                        BatchItemStatus.CANCELLED -> stringResource(R.string.batch_item_cancelled)
                        else -> item.status
                    }
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        tonalElevation = 1.dp,
                        modifier = Modifier.fillMaxWidth().testTag("batch-item-${item.pageId}")
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = ScanSpacing.page, vertical = ScanSpacing.grid),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    stringResource(R.string.page_number, item.pageNumber),
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    statusText,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = when (item.status) {
                                        BatchItemStatus.COMPLETED -> MaterialTheme.colorScheme.primary
                                        BatchItemStatus.FAILED, BatchItemStatus.SKIPPED_CONFLICT -> MaterialTheme.colorScheme.error
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                            if (!item.errorMessage.isNullOrBlank()) {
                                Text(
                                    item.errorMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            HorizontalDivider()
            Row(
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(ScanSpacing.page),
                horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)
            ) {
                when {
                    isRunning -> {
                        OutlinedButton(
                            enabled = !closing,
                            onClick = ::requestClose,
                            modifier = Modifier.weight(1f).testTag("batch-background")
                        ) {
                            Text(stringResource(R.string.batch_run_background))
                        }
                        Button(
                            enabled = !actionBusy && !closing,
                            onClick = { askCancel = true },
                            modifier = Modifier.weight(1f).testTag("batch-cancel")
                        ) {
                            Text(stringResource(R.string.cancel))
                        }
                    }
                    isPaused -> {
                        OutlinedButton(
                            enabled = !actionBusy && !closing,
                            onClick = { askCancel = true },
                            modifier = Modifier.weight(1f).testTag("batch-cancel")
                        ) {
                            Text(stringResource(R.string.batch_cancel_remaining))
                        }
                        Button(
                            enabled = !actionBusy && !closing,
                            onClick = {
                                actionBusy = true
                                scope.launch {
                                    try {
                                        if (source.batch.prepareResume(jobId)) {
                                            val launched = source.batch.launchJobInForeground(activity, jobId)
                                            if (launched.isFailure) {
                                                snackbarHostState.showSnackbar(fgsStartFailedText)
                                            }
                                        }
                                    } finally {
                                        actionBusy = false
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f).testTag("batch-resume")
                        ) {
                            Text(stringResource(R.string.batch_resume_unfinished))
                        }
                    }
                    isRetryable -> {
                        OutlinedButton(
                            enabled = !closing,
                            onClick = ::requestClose,
                            modifier = Modifier.weight(1f).testTag("batch-close")
                        ) {
                            Text(stringResource(R.string.close))
                        }
                        Button(
                            enabled = !actionBusy && !closing,
                            onClick = {
                                actionBusy = true
                                scope.launch {
                                    try {
                                        if (source.batch.prepareRetryFailed(jobId)) {
                                            val launched = source.batch.launchJobInForeground(activity, jobId)
                                            if (launched.isFailure) {
                                                snackbarHostState.showSnackbar(fgsStartFailedText)
                                            }
                                        }
                                    } finally {
                                        actionBusy = false
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f).testTag("batch-retry")
                        ) {
                            Text(stringResource(R.string.batch_retry_failed))
                        }
                    }
                    else -> {
                        Button(
                            enabled = !closing,
                            onClick = ::requestClose,
                            modifier = Modifier.fillMaxWidth().testTag("batch-close")
                        ) {
                            Text(stringResource(R.string.editor_done))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BatchOverallProgressBar(job: ProcessingJobRow, live: BatchLiveProgress?) {
    // Keep the last displayed fraction if the live stream clears before Room reports completion.
    // A new job, pause or retry starts from its own persisted counts.
    var previous by remember(job.id, job.status) { mutableFloatStateOf(0f) }
    val progress = job.overallProgress(live, previous)
    SideEffect { previous = progress }
    if (job.status == BatchJobStatus.QUEUED && progress == 0f) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    } else {
        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
internal fun batchStatusLabel(status: String): String = when (status) {
    BatchJobStatus.QUEUED -> stringResource(R.string.batch_status_queued)
    BatchJobStatus.RUNNING -> stringResource(R.string.batch_status_running)
    BatchJobStatus.PAUSED_INTERRUPTED -> stringResource(R.string.batch_status_paused)
    BatchJobStatus.COMPLETED -> stringResource(R.string.batch_status_completed)
    BatchJobStatus.PARTIAL_FAILED -> stringResource(R.string.batch_status_partial_failed)
    BatchJobStatus.CANCELLED -> stringResource(R.string.batch_status_cancelled)
    BatchJobStatus.FAILED -> stringResource(R.string.batch_status_failed)
    else -> status
}

/**
 * S34 Draft & Interrupted/Failed Batch Task Recovery dialog accessible from S01 Home and S04 Detail.
 */
@Composable
internal fun RecoveryCenterDialog(
    drafts: List<RecoverableDraft>,
    jobs: List<ProcessingJobRow>,
    onDismiss: () -> Unit,
    onOpenDraft: (RecoverableDraft) -> Unit,
    onOpenJob: (ProcessingJobRow) -> Unit,
    onResumeJob: (ProcessingJobRow) -> Unit,
    onCancelJob: (ProcessingJobRow) -> Unit,
    onDismissJob: (ProcessingJobRow) -> Unit
) {
    var confirmCancelJob by remember { mutableStateOf<ProcessingJobRow?>(null) }

    if (confirmCancelJob != null) {
        val target = checkNotNull(confirmCancelJob)
        ScanDialog(
            onDismissRequest = { confirmCancelJob = null },
            title = { Text(stringResource(R.string.batch_cancel_confirm_title)) },
            text = { Text(stringResource(R.string.batch_cancel_confirm_message)) },
            confirmButton = {
                ScanDialogAction(ScanDialogActionRole.Destructive,
                    onClick = {
                        confirmCancelJob = null
                        onCancelJob(target)
                    },
                    modifier = Modifier.testTag("batch-recover-cancel-confirm")
                ) {
                    Text(stringResource(R.string.batch_cancel_remaining))
                }
            },
            dismissButton = {
                ScanDialogAction(ScanDialogActionRole.Secondary, onClick = { confirmCancelJob = null }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    ScanDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.recover_center_title)) },
        text = {
            LazyColumn(
                Modifier.heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)
            ) {
                if (jobs.isNotEmpty()) {
                    item(key = "section-jobs") {
                        Text(
                            stringResource(R.string.recover_section_jobs),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    items(jobs, key = { "job-${it.id}" }) { job ->
                        Surface(
                            tonalElevation = 1.dp,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onOpenJob(job) }
                                .testTag("recover-job-${job.id}")
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(ScanSpacing.grid),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    job.documentName,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    "${batchStatusLabel(job.status)} · ${job.completedItems}/${job.totalItems} · ${
                                        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                                            .format(Date(job.updatedAt))
                                    }",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                when (job.status) {
                                    BatchJobStatus.PAUSED_INTERRUPTED -> {
                                        Row(horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
                                            FilledTonalButton(
                                                onClick = { onResumeJob(job) },
                                                modifier = Modifier.testTag("batch-recover-resume-${job.id}")
                                            ) {
                                                Text(stringResource(R.string.batch_resume_unfinished))
                                            }
                                            TextButton(
                                                onClick = { confirmCancelJob = job },
                                                modifier = Modifier.testTag("batch-recover-cancel-${job.id}")
                                            ) {
                                                Text(stringResource(R.string.batch_cancel_remaining))
                                            }
                                        }
                                    }
                                    BatchJobStatus.PARTIAL_FAILED, BatchJobStatus.FAILED -> {
                                        Row(horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
                                            FilledTonalButton(
                                                onClick = { onOpenJob(job) },
                                                modifier = Modifier.testTag("batch-recover-open-${job.id}")
                                            ) {
                                                Text(stringResource(R.string.batch_view_or_retry))
                                            }
                                            TextButton(
                                                onClick = { onDismissJob(job) },
                                                modifier = Modifier.testTag("batch-recover-dismiss-${job.id}")
                                            ) {
                                                Text(stringResource(R.string.batch_dismiss))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (drafts.isNotEmpty()) {
                    item(key = "section-drafts") {
                        Text(
                            stringResource(R.string.recover_section_drafts),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    items(drafts, key = { "draft-${it.pageId}" }) { item ->
                        TextButton(
                            onClick = { onOpenDraft(item) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(item.name + " · " + stringResource(R.string.page_number, item.position + 1))
                        }
                    }
                }
            }
        },
        confirmButton = {
            ScanDialogAction(ScanDialogActionRole.Neutral, onClick = onDismiss) { Text(stringResource(R.string.close)) }
        }
    )
}
