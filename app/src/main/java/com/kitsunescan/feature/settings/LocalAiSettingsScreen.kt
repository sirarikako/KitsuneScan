package com.kitsunescan.feature.settings

import android.app.Activity
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.R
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
import com.kitsunescan.core.designsystem.SettingsEntry
import com.kitsunescan.core.designsystem.SettingsGroup
import com.kitsunescan.engine.ai.LocalBackendChoice
import com.kitsunescan.restoration.Backend
import com.kitsunescan.restoration.BackendCapability
import com.kitsunescan.restoration.EngineIdentity
import com.kitsunescan.restoration.ModelCapabilities
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
internal fun LocalAiSettingsContent(
    data: ScanData,
    openModels: () -> Unit,
    onMessage: (String) -> Unit,
    openPresets: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val params by data.aiPreferences.state.collectAsStateWithLifecycle()
    val models by data.models.observeModels().collectAsStateWithLifecycle(initialValue = emptyList())
    var capabilities by remember { mutableStateOf<List<BackendCapability>>(emptyList()) }
    var sessionCached by remember { mutableStateOf(false) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(data) {
        capabilities = runCatching { data.localEngine.availableBackends() }.getOrDefault(emptyList())
        sessionCached = runCatching { data.localEngine.hasCachedSession() }.getOrDefault(false)
    }

    val defaultModel = models.firstOrNull { it.isDefault } ?: models.firstOrNull()
    val npuAvailable = capabilities.firstOrNull { it.backend == Backend.NPU }?.available == true
    val releasedMessage = stringResource(R.string.ai_session_released)

    SettingsGroup(stringResource(R.string.ai_default_model))
    SettingsEntry(
        icon = ScanIcon.AI,
        title = stringResource(R.string.ai_default_model),
        onClick = openModels,
        modifier = Modifier.testTag("local-ai-default-model"),
        summary = defaultModel?.displayName ?: stringResource(R.string.ai_no_model_installed)
    )

    SettingsGroup(stringResource(R.string.paper_detail))
    com.kitsunescan.feature.quality.PaperSettings(data.aiPreferences)

    SettingsGroup(stringResource(R.string.ai_backend_section))
    Column(Modifier.selectableGroup()) {
        BackendOptionRow(
            title = stringResource(R.string.ai_backend_auto),
            description = stringResource(R.string.ai_backend_auto_desc),
            selected = params.backend == LocalBackendChoice.AUTO,
            onSelect = { data.aiPreferences.update { it.copy(backend = LocalBackendChoice.AUTO) } },
            modifier = Modifier.testTag("choice-backend-AUTO")
        )
        BackendOptionRow(
            title = stringResource(R.string.ai_backend_npu),
            description = stringResource(
                if (npuAvailable) R.string.ai_backend_npu_available else R.string.ai_backend_npu_unavailable
            ),
            selected = params.backend == LocalBackendChoice.NPU,
            enabled = npuAvailable,
            onSelect = { data.aiPreferences.update { it.copy(backend = LocalBackendChoice.NPU) } },
            modifier = Modifier.testTag("choice-backend-NPU")
        )
        BackendOptionRow(
            title = stringResource(R.string.ai_backend_cpu),
            description = stringResource(R.string.ai_backend_cpu_desc),
            selected = params.backend == LocalBackendChoice.CPU,
            onSelect = { data.aiPreferences.update { it.copy(backend = LocalBackendChoice.CPU) } },
            modifier = Modifier.testTag("choice-backend-CPU")
        )
    }

    SettingsGroup(stringResource(R.string.ai_profile_section))
    SettingsEntry(
        icon = ScanIcon.ADJUST,
        title = stringResource(R.string.quality_settings_title),
        onClick = openPresets,
        modifier = Modifier.testTag("local-ai-quality-presets"),
        summary = stringResource(R.string.quality_future_only)
    )

    SettingsGroup(stringResource(R.string.ai_advanced_section))
    ListItem(
        headlineContent = { Text(stringResource(R.string.ai_advanced_toggle)) },
        trailingContent = {
            Switch(
                checked = showAdvanced,
                onCheckedChange = { showAdvanced = it },
                modifier = Modifier.testTag("local-ai-advanced-switch")
            )
        },
        modifier = Modifier
            .fillMaxWidth()
            .clickable { showAdvanced = !showAdvanced }
            .testTag("local-ai-advanced-toggle"),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    )
    if (showAdvanced) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ScanSpacing.page),
            verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)
        ) {
            Text(
                stringResource(R.string.ai_threads) + " · " + stringResource(R.string.ai_threads_value, params.threads),
                style = MaterialTheme.typography.labelLarge
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)
            ) {
                listOf(1, 2, 4, 6, 8).forEach { count ->
                    FilterChip(
                        selected = params.threads == count,
                        onClick = { data.aiPreferences.update { it.copy(threads = count) } },
                        label = { Text(count.toString()) },
                        modifier = Modifier.testTag("ai-threads-$count")
                    )
                }
            }
        }
        ListItem(
            headlineContent = { Text(stringResource(R.string.ai_strict_mode)) },
            supportingContent = { Text(stringResource(R.string.ai_strict_mode_desc)) },
            trailingContent = {
                Switch(
                    checked = params.strict,
                    onCheckedChange = { checked -> data.aiPreferences.update { it.copy(strict = checked) } },
                    modifier = Modifier.testTag("ai-strict-switch")
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent)
        )
        ListItem(
            headlineContent = { Text(stringResource(R.string.ai_reuse_session)) },
            supportingContent = { Text(stringResource(R.string.ai_reuse_session_desc)) },
            trailingContent = {
                Switch(
                    checked = params.reuseSession,
                    onCheckedChange = { checked -> data.aiPreferences.update { it.copy(reuseSession = checked) } },
                    modifier = Modifier.testTag("ai-reuse-switch")
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent)
        )
        OutlinedButton(
            onClick = { data.aiPreferences.resetDefaults() },
            modifier = Modifier
                .padding(horizontal = ScanSpacing.page, vertical = ScanSpacing.small)
                .testTag("ai-reset-defaults")
        ) {
            Text(stringResource(R.string.ai_reset_defaults))
        }
    }

    SettingsGroup(stringResource(R.string.ai_diagnostics_section))
    ListItem(
        headlineContent = { Text(stringResource(R.string.ai_engine_identity)) },
        supportingContent = { Text("${EngineIdentity.ID} · ${EngineIdentity.version}") },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    )
    ListItem(
        headlineContent = { Text(stringResource(R.string.ai_pipeline_variant)) },
        supportingContent = {
            val suffix = if (EngineIdentity.EXPERIMENTAL) " (candidate)" else ""
            Text("${EngineIdentity.PIPELINE_VARIANT}$suffix")
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    )
    ListItem(
        headlineContent = { Text(stringResource(R.string.ai_session_state)) },
        supportingContent = {
            Text(stringResource(if (sessionCached) R.string.ai_session_cached else R.string.ai_session_empty))
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    )
    OutlinedButton(
        onClick = {
            scope.launch {
                runCatching { data.localEngine.release() }
                sessionCached = runCatching { data.localEngine.hasCachedSession() }.getOrDefault(false)
                onMessage(releasedMessage)
            }
        },
        modifier = Modifier
            .padding(horizontal = ScanSpacing.page, vertical = ScanSpacing.small)
            .testTag("ai-release-session")
    ) {
        Text(stringResource(R.string.ai_release_session))
    }
}

@Composable
private fun BackendOptionRow(
    title: String,
    description: String,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .selectable(
                selected = selected,
                enabled = enabled,
                onClick = onSelect,
                role = Role.RadioButton
            )
            .padding(horizontal = ScanSpacing.page, vertical = 12.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(ScanSpacing.page)
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            )
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
            )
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
                        scope.launch { data.models.deleteModel(id) }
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
                    onSetDefault = { scope.launch { data.models.setDefault(model.id) } },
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
    onDeleted: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val loadedModels by data.models.observeModels().collectAsStateWithLifecycle(initialValue = null)
    var showTechnical by rememberSaveable(modelId) { mutableStateOf(false) }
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
                        scope.launch {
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
    ListItem(
        headlineContent = { Text(stringResource(R.string.ai_advanced_toggle)) },
        trailingContent = { Switch(checked = showTechnical, onCheckedChange = { showTechnical = it }) },
        modifier = Modifier
            .fillMaxWidth()
            .clickable { showTechnical = !showTechnical }
            .testTag("model-detail-advanced-toggle"),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    )
    if (showTechnical) {
        DetailRow(stringResource(R.string.model_detail_color_space), ModelCapabilities.SUPPORTED_INPUT_COLOR_SPACE)
        ListItem(
            headlineContent = { Text(stringResource(R.string.model_detail_htp)) },
            supportingContent = {
                Text(
                    stringResource(
                        if (model.supportsHtp) R.string.model_detail_htp_supported
                        else R.string.model_detail_htp_unverified
                    )
                )
            },
            trailingContent = {
                Switch(
                    checked = model.supportsHtp,
                    onCheckedChange = { enabled ->
                        scope.launch { data.models.setSupportsHtp(model.id, enabled) }
                    },
                    modifier = Modifier.testTag("model-detail-htp-switch")
                )
            },
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    scope.launch { data.models.setSupportsHtp(model.id, !model.supportsHtp) }
                },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent)
        )
        DetailRow(stringResource(R.string.model_detail_storage), model.fileName)
    }

    Spacer(Modifier.height(ScanSpacing.page))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ScanSpacing.page),
        horizontalArrangement = Arrangement.spacedBy(ScanSpacing.grid)
    ) {
        if (!model.isDefault) {
            Button(
                onClick = { scope.launch { data.models.setDefault(model.id) } },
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
