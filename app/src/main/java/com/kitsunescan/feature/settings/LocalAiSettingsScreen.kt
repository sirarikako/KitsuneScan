package com.kitsunescan.feature.settings

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.ui.platform.LocalContext
import com.kitsunescan.engine.ai.BatchTrace
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.R
import com.kitsunescan.core.data.AiSettingsGroup
import com.kitsunescan.feature.quality.Hint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import com.kitsunescan.core.data.BatchJobStatus
import com.kitsunescan.core.data.ModelImportException
import com.kitsunescan.core.data.ModelImportFailure
import com.kitsunescan.core.data.ModelPackageRow
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.core.designsystem.ScanDialog
import com.kitsunescan.core.designsystem.ScanDialogAction
import com.kitsunescan.core.designsystem.ScanDialogActionRole
import com.kitsunescan.core.designsystem.ScanGlyph
import com.kitsunescan.core.designsystem.ScanIcon
import com.kitsunescan.core.designsystem.ScanIconButton
import com.kitsunescan.core.designsystem.ScanSpacing
import com.kitsunescan.core.designsystem.SettingsGroup
import com.kitsunescan.engine.ai.LocalBackendChoice
import com.kitsunescan.restoration.Backend
import com.kitsunescan.restoration.EngineIdentity
import com.kitsunescan.restoration.ModelCapabilities
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
private fun backendName(value: LocalBackendChoice) = stringResource(when (value) {
    LocalBackendChoice.AUTO -> R.string.ai_backend_auto
    LocalBackendChoice.NPU -> R.string.ai_backend_npu
    LocalBackendChoice.CPU -> R.string.ai_backend_cpu
})

@Composable
internal fun EnginePage(
    page: SettingsPage, data: ScanData, navigate: (SettingsPage) -> Unit, onMessage: (String) -> Unit
) {
    val params by data.aiPreferences.state.collectAsStateWithLifecycle()
    val save = settingsWriter(data.aiPreferences, onMessage)
    if (page == SettingsPage.DIAGNOSTICS) {
        EngineDiagnostics(data, onMessage)
        return
    }
    if (page == SettingsPage.BACKEND) {
        var available by remember(data) { mutableStateOf<Boolean?>(null) }
        var failed by remember(data) { mutableStateOf(false) }
        LaunchedEffect(data) {
            try {
                available = data.localEngine.availableBackends().any { it.backend == Backend.NPU && it.available }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            }
        }
        if (failed) Hint(R.string.settings_backend_failed)
        SettingsRadioGroup(LocalBackendChoice.entries, params.backend,
            { backendName(it) }, { value -> save { update { it.copy(backend = value) } } },
            "choice-backend", description = { backend ->
                stringResource(when (backend) {
                    LocalBackendChoice.AUTO -> R.string.ai_backend_auto_desc
                    LocalBackendChoice.CPU -> R.string.ai_backend_cpu_desc
                    LocalBackendChoice.NPU -> when (available) {
                        true -> R.string.ai_backend_npu_available
                        false -> R.string.ai_backend_npu_unavailable
                        null -> if (failed) R.string.settings_unknown else R.string.settings_checking
                    }
                })
            }, enabled = { it != LocalBackendChoice.NPU || available == true })
        return
    }

    val models by remember(data) { data.models.observeModels() }.collectAsStateWithLifecycle(initialValue = null)
    val defaultModel = models?.firstOrNull { it.isDefault } ?: models?.firstOrNull()
    SettingsSection {
        item {
            SettingsLink(stringResource(R.string.settings_models), { navigate(SettingsPage.MODELS) },
                Modifier.testTag("settings-models"), defaultModel?.displayName ?: stringResource(
                    if (models == null) R.string.settings_checking else R.string.ai_no_model_installed))
        }
        item {
            SettingsLink(stringResource(R.string.ai_backend_section), { navigate(SettingsPage.BACKEND) },
                Modifier.testTag("settings-backend"), backendName(params.backend))
        }
        item {
            // Keep any valid legacy thread count visible without broadening the choices on fresh installs.
            SettingsChoice(stringResource(R.string.ai_threads), (listOf(1, 2, 4, 6, 8) + params.threads).distinct().sorted(),
                params.threads, { it.toString() }, { value -> save { update { it.copy(threads = value) } } }, "ai-threads")
        }
        item {
            SegmentedToggle(stringResource(R.string.ai_reuse_session), params.reuseSession,
                { value -> save { update { it.copy(reuseSession = value) } } },
                "ai-reuse-switch", stringResource(R.string.ai_reuse_session_desc))
        }
        item {
            SegmentedToggle(stringResource(R.string.ai_strict_mode), params.strict,
                { value -> save { update { it.copy(strict = value) } } },
                "ai-strict-switch", stringResource(R.string.ai_strict_mode_desc))
        }
        item {
            SettingsLink(stringResource(R.string.ai_diagnostics_section),
                { navigate(SettingsPage.DIAGNOSTICS) }, Modifier.testTag("settings-diagnostics"),
                stringResource(R.string.settings_diagnostics_summary))
        }
    }
    SettingsReset(stringResource(R.string.settings_reset_engine),
        stringResource(R.string.settings_reset_engine_scope), "ai-reset-defaults") {
        save { reset(AiSettingsGroup.ENGINE) }
    }
    Hint(R.string.quality_future_only)
}

@Composable
private fun ListItemShapes.StatusRow(label: String, value: String) {
    SegmentedListItem(
        verticalAlignment = Alignment.CenterVertically,
        shapes = this, colors = settingsSegmentColors(), supportingContent = { Text(value) }
    ) { Text(label) }
}

@Composable
private fun EngineDiagnostics(data: ScanData, onMessage: (String) -> Unit) {
    val engine = data.localEngine
    val scope = rememberCoroutineScope()
    var cached by remember(engine) { mutableStateOf<Boolean?>(null) }
    var busy by remember(engine) { mutableStateOf(true) }
    val failed = stringResource(R.string.settings_session_failed)
    val processing = stringResource(R.string.settings_processing)
    val success = stringResource(R.string.ai_session_released)
    val empty = stringResource(R.string.ai_session_empty)

    suspend fun refresh(release: Boolean) {
        try {
            if (release && !engine.hasCachedSession()) {
                cached = false
                onMessage(empty)
                return
            }
            val released = release && engine.releaseSettingsSession()
            val current = engine.hasCachedSession()
            cached = current
            if (release) onMessage(when {
                released && !current -> success
                engine.isProcessing -> processing
                else -> failed
            })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            cached = null
            onMessage(failed)
        } finally {
            busy = false
        }
    }

    LaunchedEffect(engine) { refresh(false) }
    val suffix = if (EngineIdentity.EXPERIMENTAL) " (candidate)" else ""
    SettingsSection {
        item {
            StatusRow(stringResource(R.string.ai_engine_identity), "${EngineIdentity.ID} · ${EngineIdentity.version}")
        }
        item {
            StatusRow(stringResource(R.string.ai_pipeline_variant), "${EngineIdentity.PIPELINE_VARIANT}$suffix")
        }
        item {
            StatusRow(stringResource(R.string.ai_session_state), stringResource(when {
                busy -> R.string.settings_checking
                cached == true -> R.string.ai_session_cached
                cached == false -> R.string.ai_session_empty
                else -> R.string.settings_unknown
            }))
        }
    }
    TextButton(enabled = !busy, onClick = {
        if (engine.isProcessing) {
            onMessage(processing)
        } else {
            busy = true
            scope.launch { refresh(true) }
        }
    }, modifier = Modifier.padding(horizontal = ScanSpacing.small).heightIn(min = ScanSpacing.touch)
        .testTag("ai-release-session")) {
        Text(stringResource(R.string.ai_release_session))
    }
    val context = LocalContext.current
    val label = stringResource(R.string.batch_copy_trace)
    if (BatchTrace.available()) {
        TextButton(onClick = {
            BatchTrace.report()?.let { report ->
                context.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText(label, report))
            }
        }, modifier = Modifier.padding(horizontal = ScanSpacing.small).testTag("batch-copy-trace")) {
            Text(label)
        }
    }
}

@Composable
private fun modelWriter(data: ScanData, onMessage: (String) -> Unit): (String?, suspend () -> Unit) -> Unit {
    val scope = rememberCoroutineScope()
    val failure = stringResource(R.string.settings_model_failed)
    val busy = stringResource(R.string.settings_model_busy)
    return { deletingId, action ->
        scope.launch {
            try {
                if (deletingId != null && (data.localEngine.isProcessing ||
                        data.batch.observeActiveOrInterruptedJobs().first().any {
                            it.modelId == deletingId && (it.status == BatchJobStatus.QUEUED || it.status == BatchJobStatus.RUNNING)
                        })) {
                    onMessage(busy)
                } else {
                    action()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onMessage(failure)
            }
        }
    }
}

@Composable
internal fun ModelManagementContent(
    activity: Activity,
    data: ScanData,
    openDetail: (String) -> Unit,
    onMessage: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val loadedModels by data.models.observeModels().collectAsStateWithLifecycle(initialValue = null)
    val changeModel = modelWriter(data, onMessage)
    var importing by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<ModelPackageRow?>(null) }

    val msgDuplicate = stringResource(R.string.models_import_duplicate)
    val msgInvalidContract = stringResource(R.string.models_import_invalid_contract)
    val msgLoadFailed = stringResource(R.string.models_import_load_failed)
    val msgSizeError = stringResource(R.string.models_import_size_error)
    val msgIoError = stringResource(R.string.models_import_io_error)

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null || importing) return@rememberLauncherForActivityResult
        importing = true
        scope.launch {
            try {
                val rawName = queryDisplayName(activity, uri)
                val imported = data.models.importModel(rawName) {
                    checkNotNull(activity.contentResolver.openInputStream(uri)) { "Unable to open selected file" }
                }
                onMessage(activity.getString(R.string.models_import_success, imported.displayName, imported.tile))
            } catch (e: ModelImportException) {
                val text = when (e.failure) {
                    ModelImportFailure.DUPLICATE -> msgDuplicate
                    ModelImportFailure.INCOMPATIBLE_CONTRACT -> msgInvalidContract
                    ModelImportFailure.SESSION_LOAD_FAILED -> msgLoadFailed
                    ModelImportFailure.EMPTY_OR_TOO_LARGE -> msgSizeError
                    ModelImportFailure.IO_ERROR -> msgIoError
                }
                onMessage(text)
            } catch (_: Exception) {
                onMessage(msgIoError)
            } finally {
                importing = false
            }
        }
    }

    deleteTarget?.let { target ->
        ScanDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(stringResource(R.string.models_delete_title)) },
            text = { Text(stringResource(R.string.models_delete_message, target.displayName)) },
            confirmButton = {
                ScanDialogAction(ScanDialogActionRole.Destructive,
                    onClick = {
                        val id = target.id
                        deleteTarget = null
                        changeModel(id) { data.models.deleteModel(id) }
                    },
                    modifier = Modifier.testTag("model-delete-confirm")
                ) {
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = {
                ScanDialogAction(ScanDialogActionRole.Secondary, onClick = { deleteTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    SettingsGroup(stringResource(R.string.models_installed_group))
    if (importing) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ScanSpacing.page, vertical = ScanSpacing.small),
            verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)
        ) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(stringResource(R.string.models_importing), style = MaterialTheme.typography.bodySmall)
        }
    }

    val models = loadedModels
    if (models == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = ScanSpacing.page))
    } else if (models.isEmpty()) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ScanSpacing.page)
                .testTag("models-empty"),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(
                modifier = Modifier.padding(ScanSpacing.page),
                verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)
            ) {
                Text(stringResource(R.string.models_empty_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.models_empty_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ScanSpacing.page),
            verticalArrangement = Arrangement.spacedBy(ScanSpacing.grid)
        ) {
            models.forEach { model ->
                ModelCard(
                    model = model,
                    onOpenDetails = { openDetail(model.id) },
                    onSetDefault = { changeModel(null) { data.models.setDefault(model.id) } },
                    onDelete = { deleteTarget = model }
                )
            }
        }
    }

    Spacer(Modifier.height(ScanSpacing.page))
    Button(
        onClick = { picker.launch(arrayOf("*/*")) },
        enabled = !importing,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ScanSpacing.page)
            .heightIn(min = ScanSpacing.touch)
            .testTag("models-import-button")
    ) {
        Text(stringResource(R.string.models_import))
    }
}

@Composable
private fun ModelCard(
    model: ModelPackageRow,
    onOpenDetails: () -> Unit,
    onSetDefault: () -> Unit,
    onDelete: () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }
    val colors = if (model.isDefault) {
        CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        )
    } else {
        CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("model-card-${model.id}"),
        colors = colors
    ) {
        Column(Modifier.padding(ScanSpacing.page)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ScanGlyph(if (model.isDefault) ScanIcon.CHECK else ScanIcon.AI)
                Spacer(Modifier.width(ScanSpacing.grid))
                Column(Modifier.weight(1f)) {
                    Text(
                        model.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val summary = if (model.isDefault) {
                        stringResource(R.string.models_card_summary_default, model.format, model.precision, model.tile)
                    } else {
                        stringResource(R.string.models_card_summary, model.format, model.precision, model.tile)
                    }
                    Text(summary, style = MaterialTheme.typography.bodySmall)
                }
                Box {
                    ScanIconButton(
                        icon = ScanIcon.MORE,
                        description = stringResource(R.string.more_actions),
                        onClick = { menuOpen = true },
                        modifier = Modifier.testTag("model-more-${model.id}")
                    )
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        if (!model.isDefault) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.models_set_default)) },
                                onClick = { menuOpen = false; onSetDefault() },
                                modifier = Modifier.testTag("model-menu-default-${model.id}")
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.delete)) },
                            onClick = { menuOpen = false; onDelete() },
                            modifier = Modifier.testTag("model-menu-delete-${model.id}")
                        )
                    }
                }
            }
            TextButton(
                onClick = onOpenDetails,
                modifier = Modifier.testTag("model-detail-${model.id}")
            ) {
                Text(stringResource(R.string.models_details))
            }
        }
    }
}

@Composable
internal fun ModelDetailsContent(
    data: ScanData,
    modelId: String,
    onMessage: (String) -> Unit,
    onDeleted: () -> Unit
) {
    val changeModel = modelWriter(data, onMessage)
    val loadedModels by data.models.observeModels().collectAsStateWithLifecycle(initialValue = null)
    var confirmDelete by remember { mutableStateOf(false) }

    val models = loadedModels
    if (models == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth().padding(ScanSpacing.page))
        return
    }
    val model = models.firstOrNull { it.id == modelId }
    if (model == null) {
        LaunchedEffect(modelId, models) { onDeleted() }
        return
    }

    if (confirmDelete) {
        ScanDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.models_delete_title)) },
            text = { Text(stringResource(R.string.models_delete_message, model.displayName)) },
            confirmButton = {
                ScanDialogAction(ScanDialogActionRole.Destructive,
                    onClick = {
                        confirmDelete = false
                        changeModel(model.id) {
                            data.models.deleteModel(model.id)
                            onDeleted()
                        }
                    },
                    modifier = Modifier.testTag("model-detail-delete-confirm")
                ) {
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = {
                ScanDialogAction(ScanDialogActionRole.Secondary, onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    SettingsGroup(stringResource(R.string.model_detail_basic))
    DetailRow(stringResource(R.string.model_detail_name), model.displayName)
    DetailRow(stringResource(R.string.model_detail_version), model.version)
    DetailRow(stringResource(R.string.model_detail_format), "${model.format} · ${model.precision}")
    DetailRow(
        stringResource(R.string.model_detail_tile),
        stringResource(R.string.model_detail_tile_value, model.tile)
    )
    DetailRow(stringResource(R.string.model_detail_size), formatBytes(model.byteCount))
    DetailRow(stringResource(R.string.model_detail_sha256), model.sha256)
    DetailRow(stringResource(R.string.model_detail_source), stringResource(R.string.model_detail_source_local))
    DetailRow(stringResource(R.string.model_detail_license), stringResource(R.string.model_detail_license_unverified))

    SettingsGroup(stringResource(R.string.model_detail_advanced))
    DetailRow(stringResource(R.string.model_detail_color_space), ModelCapabilities.SUPPORTED_INPUT_COLOR_SPACE)
    SettingsToggle(stringResource(R.string.model_detail_htp), model.supportsHtp,
        { enabled -> changeModel(null) { data.models.setSupportsHtp(model.id, enabled) } },
        "model-detail-htp-switch", stringResource(
            if (model.supportsHtp) R.string.model_detail_htp_supported else R.string.model_detail_htp_unverified
        ))
    DetailRow(stringResource(R.string.model_detail_storage), model.fileName)

    Spacer(Modifier.height(ScanSpacing.page))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ScanSpacing.page),
        horizontalArrangement = Arrangement.spacedBy(ScanSpacing.grid)
    ) {
        if (!model.isDefault) {
            Button(
                onClick = { changeModel(null) { data.models.setDefault(model.id) } },
                modifier = Modifier
                    .weight(1f)
                    .testTag("model-detail-set-default")
            ) {
                Text(stringResource(R.string.models_set_default))
            }
        }
        OutlinedButton(
            onClick = { confirmDelete = true },
            modifier = Modifier
                .weight(1f)
                .testTag("model-detail-delete")
        ) {
            Text(stringResource(R.string.delete))
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    ListItem(
        headlineContent = { Text(label) },
        supportingContent = { Text(value) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    )
}

private fun queryDisplayName(activity: Activity, uri: Uri): String {
    val queried = runCatching {
        activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
    return queried ?: uri.lastPathSegment.orEmpty()
}

internal fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kib = bytes / 1024.0
    if (kib < 1024.0) return String.format(Locale.US, "%.1f KiB", kib)
    val mib = kib / 1024.0
    return String.format(Locale.US, "%.2f MiB", mib)
}
