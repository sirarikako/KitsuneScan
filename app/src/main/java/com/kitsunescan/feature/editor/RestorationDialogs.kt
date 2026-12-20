package com.kitsunescan.feature.editor

import com.kitsunescan.engine.ai.choice
import com.kitsunescan.engine.ai.ProcessingChoice
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.ai.LocalBackendChoice
import com.kitsunescan.engine.ai.LocalRestorationParameters
import com.kitsunescan.engine.ai.RestorationScalePlanner
import com.kitsunescan.feature.quality.QualitySheetControls
import com.kitsunescan.feature.settings.HandwritingSheet
import com.kitsunescan.feature.settings.SettingsStart
import com.kitsunescan.engine.ai.RestorationEvent
import com.kitsunescan.engine.renderer.*

@Composable
internal fun AiMethodSheet(
    feedback: EditorMessage?,
    onShown: (EditorMessage) -> Unit,
    state: EditorState,
    snapshot: RenderSnapshot,
    enabled: Boolean,
    mockAvailable: Boolean,
    hasActiveBatchJob: Boolean,
    onDismiss: () -> Unit,
    onStartLocalAi: (LocalRestorationParameters) -> Unit,
    onChoiceChanged: (ProcessingChoice) -> Unit,
    onStartMock: (Boolean) -> Unit
) {
    val defaultModel = state.defaultModel
    val backendLabel = when (state.aiParams.backend) {
        LocalBackendChoice.AUTO -> stringResource(R.string.ai_backend_auto)
        LocalBackendChoice.NPU -> stringResource(R.string.ai_backend_npu)
        LocalBackendChoice.CPU -> stringResource(R.string.ai_backend_cpu)
    }
    HandwritingSheet(onDismiss) { onOpenSettings ->
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ScanSpacing.section, vertical = 4.dp)
                .padding(bottom = ScanSpacing.page),
            verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)
        ) {
            feedback?.let { notice ->
                Text(
                    notice.reason?.let { stringResource(R.string.ai_failed_reason, it) } ?: stringResource(notice.text),
                    Modifier.testTag("ai-feedback").semantics { liveRegion = LiveRegionMode.Polite }
                        .onVisibilityChanged(minFractionVisible = 0.5f) { if (it) onShown(notice) },
                    color = if (state.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(R.string.ai_sheet_title), style = MaterialTheme.typography.titleLarge)
                Text(
                    stringResource(R.string.ai_sheet_scope_current),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (defaultModel != null) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                    ),
                    modifier = Modifier.fillMaxWidth().testTag("ai-local-card")
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = ScanSpacing.page, vertical = ScanSpacing.grid),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(ScanSpacing.grid)
                    ) {
                        ScanGlyph(ScanIcon.AI)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                stringResource(R.string.ai_local_title),
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                stringResource(R.string.ai_local_offline_summary, defaultModel.displayName),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        ScanGlyph(ScanIcon.CHECK)
                    }
                }
            } else {
                OutlinedCard(modifier = Modifier.fillMaxWidth().testTag("ai-no-model-card")) {
                    Column(
                        Modifier.fillMaxWidth().padding(ScanSpacing.grid),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            stringResource(R.string.models_empty_title),
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            stringResource(R.string.ai_no_model_sheet_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FilledTonalButton(
                            onClick = { onOpenSettings(SettingsStart.MODELS) },
                            enabled = enabled,
                            modifier = Modifier.testTag("ai-import-model")
                        ) {
                            Text(stringResource(R.string.ai_import_model_cta))
                        }
                    }
                }
            }

            val taskParams = QualitySheetControls(state.aiParams,
                state.importChoice ?: state.aiParams.choice, onChoiceChanged,
                snapshot.geometry.width, snapshot.geometry.height, enabled)
            val scaleValid = runCatching {
                RestorationScalePlanner.plan(snapshot.geometry.width, snapshot.geometry.height, taskParams.effectiveQuality.scaleMode)
            }.isSuccess
            SettingsEntry(
                icon = ScanIcon.SETTINGS,
                title = stringResource(R.string.ai_processing_settings),
                summary = stringResource(R.string.ai_processing_summary, backendLabel),
                onClick = { onOpenSettings(SettingsStart.LOCAL_AI) },
                modifier = Modifier.testTag("ai-open-settings")
            )

            if (hasActiveBatchJob) {
                Text(
                    stringResource(R.string.batch_active_conflict),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Button(
                enabled = enabled && defaultModel != null && !hasActiveBatchJob && scaleValid,
                onClick = { onStartLocalAi(taskParams) },
                modifier = Modifier.fillMaxWidth().testTag("ai-run")
            ) {
                Text(stringResource(R.string.ai_start_processing))
            }

            if (mockAvailable) {
                HorizontalDivider()
                Text(
                    stringResource(R.string.ai_debug_simulation_section),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error
                )
                Text(
                    stringResource(R.string.mock_notice),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)
                ) {
                    OutlinedButton(
                        enabled = enabled,
                        onClick = { onStartMock(false) },
                        modifier = Modifier.weight(1f).testTag("mock-run")
                    ) {
                        Text(stringResource(R.string.mock_run))
                    }
                    TextButton(
                        enabled = enabled,
                        onClick = { onStartMock(true) },
                        modifier = Modifier.weight(1f).testTag("mock-fail")
                    ) {
                        Text(stringResource(R.string.mock_fail))
                    }
                }
            }
        }
    }
}

@Composable
internal fun RestorationProgressDialog(
    event: RestorationEvent?,
    isMock: Boolean,
    modelName: String?,
    cancel: () -> Unit
) {
    ScanDialog(
        onDismissRequest = cancel,
        title = {
            Text(stringResource(if (isMock) R.string.mock_title else R.string.ai_progress_title))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (isMock) {
                    Text(stringResource(R.string.mock_notice), color = MaterialTheme.colorScheme.error)
                } else if (!modelName.isNullOrBlank()) {
                    Text(
                        stringResource(R.string.ai_progress_page, modelName),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                when (event) {
                    is RestorationEvent.Progress -> {
                        val total = event.total.coerceAtLeast(1)
                        val fraction = (event.completed.toFloat() / total).coerceIn(0f, 1f)
                        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                        Text(
                            stringResource(
                                if (isMock) R.string.mock_progress else R.string.ai_progress_tiles,
                                event.completed,
                                event.total
                            )
                        )
                    }
                    else -> {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            stringResource(
                                when (event) {
                                    RestorationEvent.LoadingModel ->
                                        if (isMock) R.string.mock_loading else R.string.ai_progress_loading
                                    RestorationEvent.Saving ->
                                        if (isMock) R.string.mock_saving else R.string.ai_progress_saving
                                    else ->
                                        if (isMock) R.string.mock_preparing else R.string.ai_progress_preparing
                                }
                            )
                        )
                    }
                }
            }
        },
        confirmButton = {
            ScanDialogAction(ScanDialogActionRole.Neutral, onClick = cancel, modifier = Modifier.testTag("ai-cancel")) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}
