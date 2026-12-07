package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.R
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.ai.LocalBackendChoice
import com.kitsunescan.engine.ai.RestorationCandidate
import com.kitsunescan.engine.ai.RestorationEvent
import com.kitsunescan.engine.output.MmSize
import com.kitsunescan.engine.renderer.*
import com.kitsunescan.feature.output.PhysicalSizeDialog
import com.kitsunescan.feature.settings.SettingsStart
import kotlinx.coroutines.CancellationException
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(
    pageId: String,
    session: String,
    close: (String?) -> Unit,
    openSettings: (SettingsStart) -> Unit = {},
    vm: EditorViewModel
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val brushes by vm.brushSession.collectAsStateWithLifecycle()
    val compareState = rememberSaveableStateHolder()
    LaunchedEffect(pageId, session) { vm.open(pageId, session) }
    var destination by rememberSaveable(session) { mutableStateOf<String?>(null) }
    LaunchedEffect(state.closed) { if (state.closed && vm.state.value.closed) close(destination) }
    var askExit by rememberSaveable(session) { mutableStateOf(false) }
    val panel = state.panel
    var sizeOpen by rememberSaveable(session) { mutableStateOf(false) }
    var pageMenu by remember { mutableStateOf(false) }
    val snapshot = state.snapshot
    val enabled = !state.busy && snapshot != null && !state.closed && state.candidate == null
    val snack = remember { SnackbarHostState() }
    val genericError = stringResource(R.string.editor_error)
    val recovered = stringResource(R.string.editor_recovered)
    val mockCancelledText = stringResource(R.string.mock_cancelled)
    val aiCancelledText = stringResource(R.string.ai_cancelled)
    val specificErrorText = state.errorMessage?.let { stringResource(R.string.ai_failed_reason, it) }
    LaunchedEffect(state.errorNonce) {
        if (state.errorNonce > 0L) {
            snack.showSnackbar(specificErrorText ?: genericError)
        }
    }
    LaunchedEffect(state.recovered) { if (state.recovered) snack.showSnackbar(recovered) }
    LaunchedEffect(state.cancelledNonce) {
        if (state.cancelledNonce > 0L) {
            snack.showSnackbar(if (state.cancelledIsMock) mockCancelledText else aiCancelledText)
        }
    }

    fun leave(target: String?) {
        if (state.busy) return
        destination = target
        if (snapshot == null) close(target)
        else if (state.dirty) askExit = true
        else vm.finish(false)
    }

    fun closePanel(cancel: Boolean) {
        if (state.busy) return
        if (panel == EditorPanel.ADJUST) {
            if (cancel) vm.cancelAdjustmentPanel() else vm.endAdjustmentPanel()
        }
        vm.setPanel(EditorPanel.MAIN)
    }

    fun back() {
        if (state.restorationRunning) { vm.cancelRestoration(); return }
        if (panel != EditorPanel.MAIN) { closePanel(true); return }
        leave(null)
    }

    BackHandler(enabled = state.candidate == null && brushes == null) { back() }

    if (state.restorationRunning) {
        RestorationProgressDialog(
            event = state.restorationProgress,
            isMock = state.restorationIsMock,
            modelName = state.restorationModelName,
            cancel = vm::cancelRestoration
        )
    }

    if (askExit) {
        ScanDialog(
            onDismissRequest = { askExit = false; destination = null },
            title = { Text(stringResource(R.string.editor_exit)) },
            text = { Text(stringResource(R.string.editor_exit_message)) },
            confirmButton = {
                TextButton(
                    onClick = { askExit = false; vm.finish(true) },
                    modifier = Modifier.testTag("editor-save")
                ) { Text(stringResource(R.string.save)) }
            },
            dismissButton = {
                Row {
                    TextButton(
                        onClick = { askExit = false; destination = null },
                        modifier = Modifier.testTag("editor-continue")
                    ) { Text(stringResource(R.string.editor_continue)) }
                    TextButton(
                        onClick = { askExit = false; vm.finish(false) },
                        modifier = Modifier.testTag("editor-discard")
                    ) { Text(stringResource(R.string.editor_discard)) }
                }
            }
        )
    }

    if (sizeOpen && snapshot != null) {
        val g = snapshot.geometry
        PhysicalSizeDialog(
            runCatching { g.physicalWidthMm?.let { MmSize(it, checkNotNull(g.physicalHeightMm)) } }.getOrNull(),
            g.width.toDouble() / g.height,
            stringResource(R.string.output_original_size),
            { sizeOpen = false }
        ) {
            sizeOpen = false
            vm.physicalSize(it)
        }
    }

    val candidate = state.candidate
    val editorBitmap = state.bitmap
    val brushSession = brushes
    if (brushSession != null) {
        BrushEditorScreen(brushSession, state.busy, vm, snack)
    } else if (candidate != null && snapshot != null) {
        if (panel == EditorPanel.REGION_RESTORE) {
            RegionRestoreScreen(
                snapshot = snapshot.copy(restoration = null, mask = null),
                restoration = candidate.row,
                initialRegions = state.candidateMaskRegions,
                initialBitmap = candidate.after,
                vm = vm,
                onClose = { vm.setPanel(EditorPanel.AI) },
                onApply = { updatedRegions ->
                    vm.updateCandidateMaskRegions(updatedRegions)
                    vm.setPanel(EditorPanel.AI)
                }
            )
        } else {
            compareState.SaveableStateProvider(candidate.row.id) {
                CompareScreen(
                    snapshot = snapshot,
                    candidate = candidate,
                    regions = state.candidateMaskRegions,
                    previewUpdating = state.candidatePreviewUpdating,
                    previewFailed = state.candidatePreviewFailed,
                    vm = vm,
                    reject = vm::rejectCandidate,
                    openBrush = vm::openBrush,
                    openRegionRestore = { vm.setPanel(EditorPanel.REGION_RESTORE) },
                    retryPreview = vm::retryCandidatePreview,
                    apply = vm::applyCandidate
                )
            }
        }
    } else if (panel == EditorPanel.REGION_RESTORE && snapshot != null && vm.hasAlignedRestoration(snapshot)) {
        val restoration = checkNotNull(snapshot.restoration)
        val initialRegions = remember(snapshot.mask?.id, snapshot.mask?.regionsJson) {
            runCatching { MaskRegions.parse(snapshot.mask?.regionsJson) }.getOrDefault(emptyList())
        }
        RegionRestoreScreen(
            snapshot = snapshot,
            restoration = restoration,
            initialRegions = initialRegions,
            initialBitmap = editorBitmap,
            vm = vm,
            onClose = { vm.setPanel(EditorPanel.MAIN) },
            onApply = { updatedRegions ->
                vm.setPanel(EditorPanel.MAIN)
                vm.applyEditorMaskRegions(updatedRegions)
            }
        )
    } else if (panel == EditorPanel.HISTORY && snapshot != null) {
        VersionHistoryScreen(
            snapshot = snapshot,
            vm = vm,
            onClose = { vm.setPanel(EditorPanel.MAIN) },
            onSwitchRevision = { revisionId ->
                vm.setPanel(EditorPanel.MAIN)
                vm.switchToRevision(revisionId)
            }
        )
    } else if (panel == EditorPanel.GEOMETRY && snapshot != null && editorBitmap != null) {
        GeometryScreen(snapshot, editorBitmap, vm, { vm.setPanel(EditorPanel.MAIN) }) { geometry ->
            vm.setPanel(EditorPanel.MAIN)
            vm.geometry { geometry }
        }
    } else {
        val index = state.pageIds.indexOf(pageId)
        Scaffold(
            snackbarHost = { SnackbarHost(snack) },
            topBar = {
                ScanTopBar(
                    title = { Text(stringResource(R.string.editor_title), maxLines = 1) },
                    navigationIcon = {
                        ScanIconButton(
                            ScanIcon.BACK,
                            stringResource(R.string.back),
                            { back() },
                            Modifier.testTag("editor-back"),
                            !state.busy
                        )
                    },
                    actions = {
                        ScanIconButton(
                            ScanIcon.UNDO,
                            stringResource(R.string.action_undo),
                            vm::undo,
                            Modifier.testTag("editor-undo"),
                            enabled && state.canUndo && panel == EditorPanel.MAIN
                        )
                        ScanIconButton(
                            ScanIcon.REDO,
                            stringResource(R.string.action_redo),
                            vm::redo,
                            Modifier.testTag("editor-redo"),
                            enabled && state.canRedo && panel == EditorPanel.MAIN
                        )
                        ScanIconButton(
                            ScanIcon.CHECK,
                            stringResource(R.string.editor_done),
                            { destination = null; vm.finish(true) },
                            Modifier.testTag("editor-done"),
                            enabled && panel == EditorPanel.MAIN
                        )
                    }
                )
            }
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                if (snapshot?.restoration?.actualBackend == "MOCK") {
                    Text(
                        stringResource(R.string.mock_applied),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 8.dp),
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                if (snapshot != null) {
                    ZoomCanvas(
                        snapshot.revision.id,
                        state.bitmap,
                        state.busy,
                        panel == EditorPanel.MAIN,
                        Modifier.weight(1f).fillMaxWidth()
                    ) { vm.renderNative(snapshot) }
                } else {
                    Box(
                        Modifier.weight(1f).fillMaxWidth().background(LocalCanvasTone.current.color),
                        contentAlignment = Alignment.Center
                    ) {
                        if (state.busy) CircularProgressIndicator()
                        else Surface { Text(stringResource(R.string.preview_failed), Modifier.padding(8.dp)) }
                    }
                }
                if (snapshot != null) {
                    when (panel) {
                        EditorPanel.ADJUST -> AdjustmentPanel(
                            Adjustment.parse(snapshot.adjustment?.parametersJson),
                            enabled,
                            vm,
                            { closePanel(true) },
                            { closePanel(false) }
                        )
                        EditorPanel.FILTER -> FilterPanel(snapshot, enabled, vm) { closePanel(false) }
                        else -> {
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                ScanIconButton(
                                    ScanIcon.PREVIOUS,
                                    stringResource(R.string.action_previous),
                                    { leave(state.pageIds.getOrNull(index - 1)) },
                                    Modifier.testTag("editor-previous"),
                                    enabled && index > 0
                                )
                                Box {
                                    TextButton(
                                        enabled = enabled,
                                        onClick = { pageMenu = true },
                                        modifier = Modifier.testTag("editor-page-count")
                                    ) {
                                        Text(
                                            stringResource(
                                                R.string.editor_page_count,
                                                (index + 1).coerceAtLeast(1),
                                                state.pageIds.size.coerceAtLeast(1)
                                            )
                                        )
                                    }
                                    DropdownMenu(expanded = pageMenu, onDismissRequest = { pageMenu = false }) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.output_original_size)) },
                                            onClick = { pageMenu = false; sizeOpen = true },
                                            modifier = Modifier.testTag("editor-size")
                                        )
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.history_title)) },
                                            onClick = { pageMenu = false; vm.setPanel(EditorPanel.HISTORY) },
                                            modifier = Modifier.testTag("editor-history")
                                        )
                                    }
                                }
                                ScanIconButton(
                                    ScanIcon.NEXT,
                                    stringResource(R.string.action_next),
                                    { leave(state.pageIds.getOrNull(index + 1)) },
                                    Modifier.testTag("editor-next"),
                                    enabled && index >= 0 && index < state.pageIds.lastIndex
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                ScanTool(
                                    ScanIcon.CROP,
                                    stringResource(R.string.editor_crop),
                                    { vm.setPanel(EditorPanel.GEOMETRY) },
                                    Modifier.weight(1f).testTag("editor-tab-0"),
                                    enabled && editorBitmap != null
                                )
                                ScanTool(
                                    ScanIcon.ADJUST,
                                    stringResource(R.string.editor_adjust),
                                    { vm.beginAdjustmentPanel(); vm.setPanel(EditorPanel.ADJUST) },
                                    Modifier.weight(1f).testTag("editor-tab-1"),
                                    enabled && editorBitmap != null
                                )
                                ScanTool(
                                    ScanIcon.PALETTE,
                                    stringResource(R.string.editor_filters),
                                    { vm.setPanel(EditorPanel.FILTER) },
                                    Modifier.weight(1f).testTag("editor-tab-2"),
                                    enabled && editorBitmap != null
                                )
                                ScanTool(
                                    ScanIcon.AI,
                                    stringResource(R.string.editor_tool_ai),
                                    { vm.setPanel(EditorPanel.AI) },
                                    Modifier.weight(1f).testTag("editor-tab-3"),
                                    enabled && editorBitmap != null
                                )
                            }
                        }
                    }
                }
            }
        }
        if (panel == EditorPanel.AI && !state.restorationRunning && state.candidate == null && snapshot != null) {
            AiMethodSheet(
                state = state,
                snapshot = snapshot,
                enabled = enabled,
                mockAvailable = vm.mockAvailable,
                canRegionRestore = vm.hasAlignedRestoration(snapshot),
                onDismiss = { vm.setPanel(EditorPanel.MAIN) },
                onStartLocalAi = vm::startLocalAi,
                onOpenModels = { openSettings(SettingsStart.MODELS) },
                onOpenLocalAiSettings = { openSettings(SettingsStart.LOCAL_AI) },
                onOpenBrush = { vm.openBrush() },
                onOpenRegionRestore = { vm.setPanel(EditorPanel.REGION_RESTORE) },
                onStartMock = { fail -> vm.startMock(fail) }
            )
        }
    }
}

@Composable
private fun AiMethodSheet(
    state: EditorState,
    snapshot: RenderSnapshot,
    enabled: Boolean,
    mockAvailable: Boolean,
    canRegionRestore: Boolean,
    onDismiss: () -> Unit,
    onStartLocalAi: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenLocalAiSettings: () -> Unit,
    onOpenBrush: () -> Unit,
    onOpenRegionRestore: () -> Unit,
    onStartMock: (Boolean) -> Unit
) {
    val defaultModel = state.defaultModel
    val backendLabel = when (state.aiParams.backend) {
        LocalBackendChoice.AUTO -> stringResource(R.string.ai_backend_auto)
        LocalBackendChoice.NPU -> stringResource(R.string.ai_backend_npu)
        LocalBackendChoice.CPU -> stringResource(R.string.ai_backend_cpu)
    }
    val existingRegionCount = remember(snapshot.mask?.id, snapshot.mask?.regionsJson) {
        runCatching { MaskRegions.parse(snapshot.mask?.regionsJson).size }.getOrDefault(0)
    }

    ScanSheet(onDismissRequest = onDismiss, skipPartiallyExpanded = true) {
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
                            onClick = onOpenModels,
                            enabled = enabled,
                            modifier = Modifier.testTag("ai-import-model")
                        ) {
                            Text(stringResource(R.string.ai_import_model_cta))
                        }
                    }
                }
            }

            SettingsEntry(
                icon = ScanIcon.SETTINGS,
                title = stringResource(R.string.ai_processing_settings),
                summary = stringResource(R.string.ai_processing_summary, backendLabel),
                onClick = onOpenLocalAiSettings,
                modifier = Modifier.testTag("ai-open-settings")
            )

            Button(
                enabled = enabled && defaultModel != null,
                onClick = onStartLocalAi,
                modifier = Modifier.fillMaxWidth().testTag("ai-run")
            ) {
                Text(stringResource(R.string.ai_start_processing))
            }

            val disabledColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            ListItem(
                headlineContent = { Text(stringResource(R.string.brush_title)) },
                supportingContent = {
                    Text(stringResource(if (canRegionRestore) R.string.brush_entry_summary else R.string.region_restore_disabled_reason))
                },
                leadingContent = {
                    ScanGlyph(ScanIcon.ADJUST, tint = if (canRegionRestore) LocalContentColor.current else disabledColor)
                },
                trailingContent = {
                    ScanGlyph(ScanIcon.NEXT, tint = if (canRegionRestore) LocalContentColor.current else disabledColor)
                },
                modifier = Modifier.fillMaxWidth()
                    .clickable(enabled = enabled && canRegionRestore, role = Role.Button, onClick = onOpenBrush)
                    .testTag("editor-local-brush"),
                colors = ListItemDefaults.colors(
                    containerColor = Color.Transparent,
                    headlineColor = if (canRegionRestore) MaterialTheme.colorScheme.onSurface else disabledColor,
                    supportingColor = if (canRegionRestore) MaterialTheme.colorScheme.onSurfaceVariant else disabledColor
                )
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.region_restore_title)) },
                supportingContent = {
                    Text(
                        when {
                            !canRegionRestore -> stringResource(R.string.region_restore_disabled_reason)
                            existingRegionCount > 0 -> stringResource(R.string.brush_region_summary_count, existingRegionCount)
                            else -> stringResource(R.string.brush_region_summary)
                        }
                    )
                },
                leadingContent = {
                    ScanGlyph(ScanIcon.CROP, tint = if (canRegionRestore) LocalContentColor.current else disabledColor)
                },
                trailingContent = {
                    ScanGlyph(ScanIcon.NEXT, tint = if (canRegionRestore) LocalContentColor.current else disabledColor)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = enabled && canRegionRestore, role = Role.Button, onClick = onOpenRegionRestore)
                    .testTag("editor-region-restore"),
                colors = ListItemDefaults.colors(
                    containerColor = Color.Transparent,
                    headlineColor = if (canRegionRestore) MaterialTheme.colorScheme.onSurface else disabledColor,
                    supportingColor = if (canRegionRestore) MaterialTheme.colorScheme.onSurfaceVariant else disabledColor
                )
            )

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

internal data class NativePreview(val bitmap: Bitmap? = null, val failed: Boolean = false)

@Composable
internal fun ZoomCanvas(
    identity: String,
    preview: Bitmap?,
    busy: Boolean,
    nativeEnabled: Boolean,
    modifier: Modifier = Modifier,
    render: suspend () -> Bitmap
) {
    var zoom by remember(identity) { mutableFloatStateOf(1f) }
    var offset by remember(identity) { mutableStateOf(Offset.Zero) }
    val detail by produceState(NativePreview(), identity, zoom > 1f && nativeEnabled, preview) {
        value = NativePreview()
        if (zoom > 1f && nativeEnabled && preview != null) {
            try { value = NativePreview(render()) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { value = NativePreview(failed = true) }
        }
    }
    Box(
        modifier
            .clipToBounds()
            .background(LocalCanvasTone.current.color)
            .pointerInput(identity) {
                detectTransformGestures { _, pan, scale, _ ->
                    zoom = (zoom * scale).coerceIn(1f, 8f)
                    offset = if (zoom == 1f) Offset.Zero else Offset(
                        (offset.x + pan.x).coerceIn(-size.width * zoom / 2, size.width * zoom / 2),
                        (offset.y + pan.y).coerceIn(-size.height * zoom / 2, size.height * zoom / 2)
                    )
                }
            }
            .pointerInput(identity) {
                detectTapGestures(onDoubleTap = { zoom = if (zoom > 1f) 1f else 2.5f; offset = Offset.Zero })
            }
            .testTag("editor-canvas"),
        contentAlignment = Alignment.Center
    ) {
        val bitmap = detail.bitmap ?: preview
        if (bitmap != null) {
            Image(
                bitmap.asImageBitmap(),
                stringResource(R.string.preview),
                Modifier
                    .fillMaxSize()
                    .padding(8.dp)
                    .testTag(if (detail.bitmap != null) "editor-native-${bitmap.width}x${bitmap.height}" else "editor-preview")
                    .graphicsLayer {
                        scaleX = zoom
                        scaleY = zoom
                        translationX = offset.x
                        translationY = offset.y
                    },
                contentScale = ContentScale.Fit
            )
        } else if (!busy) {
            Surface { Text(stringResource(R.string.preview_failed), Modifier.padding(8.dp)) }
        }
        if (busy) CircularProgressIndicator()
        if (zoom > 1f && nativeEnabled && detail.bitmap == null && preview != null) {
            Surface(Modifier.align(Alignment.BottomCenter).padding(8.dp), shape = MaterialTheme.shapes.small) {
                Text(
                    stringResource(if (detail.failed) R.string.editor_hd_unavailable else R.string.editor_hd_loading),
                    Modifier.padding(8.dp),
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }
    }
}

@Composable
private fun AdjustmentPanel(
    value: Adjustment,
    enabled: Boolean,
    vm: EditorViewModel,
    cancel: () -> Unit,
    done: () -> Unit
) {
    Column(Modifier.fillMaxWidth().heightIn(max = 300.dp).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.editor_adjust), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(enabled = enabled, onClick = { vm.adjustment(Adjustment(filter = value.filter)) }) {
                Text(stringResource(R.string.editor_reset))
            }
        }
        AdjustmentSlider(
            R.string.editor_brightness, value.brightness, -100..100, enabled,
            { vm.previewAdjustment(value.copy(brightness = it)) }
        ) { vm.adjustment(value.copy(brightness = it)) }
        AdjustmentSlider(
            R.string.editor_contrast, value.contrast, -100..100, enabled,
            { vm.previewAdjustment(value.copy(contrast = it)) }
        ) { vm.adjustment(value.copy(contrast = it)) }
        AdjustmentSlider(
            R.string.editor_sharpen, value.sharpen, 0..100, enabled,
            { vm.previewAdjustment(value.copy(sharpen = it)) }
        ) { vm.adjustment(value.copy(sharpen = it)) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(enabled = enabled, onClick = cancel, modifier = Modifier.testTag("adjust-cancel")) {
                Text(stringResource(R.string.cancel))
            }
            Button(enabled = enabled, onClick = done, modifier = Modifier.testTag("adjust-done")) {
                Text(stringResource(R.string.editor_apply))
            }
        }
    }
}

@Composable
private fun AdjustmentSlider(
    label: Int,
    value: Int,
    range: IntRange,
    enabled: Boolean,
    preview: (Int) -> Unit,
    save: (Int) -> Unit
) {
    var current by remember(value) { mutableFloatStateOf(value.toFloat()) }
    Text(stringResource(label) + "  " + current.toInt(), style = MaterialTheme.typography.labelMedium)
    Slider(
        current,
        { current = it; preview(it.toInt()) },
        enabled = enabled,
        modifier = Modifier.testTag("adjust-slider-$label"),
        valueRange = range.first.toFloat()..range.last.toFloat(),
        onValueChangeFinished = { save(current.toInt()) }
    )
}

@Composable
private fun FilterPanel(snapshot: RenderSnapshot, enabled: Boolean, vm: EditorViewModel, close: () -> Unit) {
    val value = Adjustment.parse(snapshot.adjustment?.parametersJson)
    val labels = listOf(R.string.editor_original, R.string.editor_enhance, R.string.editor_gray, R.string.editor_bw)
    Column(Modifier.fillMaxWidth().padding(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.editor_filters), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            ScanIconButton(ScanIcon.CHECK, stringResource(R.string.editor_done), close, enabled = enabled)
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            PageFilter.entries.forEachIndexed { i, filter ->
                val thumb by produceState<Bitmap?>(
                    null,
                    snapshot.geometry.id,
                    snapshot.restoration?.id,
                    snapshot.mask?.id,
                    value.copy(filter = filter)
                ) {
                    try { this.value = vm.renderFilter(snapshot, filter) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { this.value = null }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier.size(width = 72.dp, height = 84.dp).background(LocalCanvasTone.current.color),
                        contentAlignment = Alignment.Center
                    ) {
                        thumb?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                    }
                    FilterChip(
                        selected = value.filter == filter,
                        enabled = enabled,
                        onClick = { vm.adjustment(value.copy(filter = filter)) },
                        modifier = Modifier.testTag("filter-${filter.name}"),
                        label = { Text(stringResource(labels[i])) },
                        leadingIcon = if (value.filter == filter) { { ScanGlyph(ScanIcon.CHECK) } } else null
                    )
                }
            }
        }
    }
}

@Composable
private fun RestorationProgressDialog(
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
            TextButton(onClick = cancel, modifier = Modifier.testTag("ai-cancel")) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

@Composable
private fun CompareScreen(
    snapshot: RenderSnapshot,
    candidate: RestorationCandidate,
    regions: List<MaskRect>,
    previewUpdating: Boolean,
    previewFailed: Boolean,
    vm: EditorViewModel,
    reject: () -> Unit,
    openBrush: (BrushViewport) -> Unit,
    openRegionRestore: () -> Unit,
    retryPreview: () -> Unit,
    apply: () -> Unit
) {
    val isMock = candidate.row.actualBackend == "MOCK"
    var mode by rememberSaveable(candidate.row.id) { mutableStateOf(BrushView.SLIDE) }
    var split by rememberSaveable(candidate.row.id) { mutableFloatStateOf(.5f) }
    var zoom by rememberSaveable(candidate.row.id) { mutableFloatStateOf(1f) }
    var handlePosition by rememberSaveable(candidate.row.id) { mutableFloatStateOf(.5f) }
    var offset by rememberSaveable(candidate.row.id, stateSaver = listSaver<Offset, Float>(
        save = { listOf(it.x, it.y) },
        restore = { Offset(it[0], it[1]) }
    )) { mutableStateOf(Offset.Zero) }
    val editsEnabled = !previewUpdating && !previewFailed
    // Reset synchronously when the edited preview changes. The previous coroutine's
    // result may still exist until cancellation has reached the renderer.
    val native by key(candidate.after, regions, editsEnabled, zoom > 1f) {
        produceState<Pair<Bitmap, Bitmap>?>(null) {
            if (zoom > 1f && editsEnabled) {
                try {
                    value = vm.renderComparison(snapshot, candidate, regions)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: Exception) {
                    value = null
                } catch (_: OutOfMemoryError) {
                    value = null
                }
            }
        }
    }
    val before = (native?.first ?: candidate.before).asImageBitmap()
    val after = if (editsEnabled) (native?.second ?: candidate.after).asImageBitmap() else null
    val beforeLabel = stringResource(if (isMock) R.string.mock_before else R.string.brush_original)
    val afterLabel = stringResource(if (isMock) R.string.mock_after else R.string.brush_result)
    var moreOpen by remember { mutableStateOf(false) }
    var pendingExit by rememberSaveable(candidate.row.id) { mutableStateOf<CompareExit?>(null) }

    BackHandler { pendingExit = CompareExit.DISCARD }
    pendingExit?.let { exit ->
        val reprocess = exit == CompareExit.REPROCESS && !isMock
        val title = when {
            isMock -> R.string.compare_mock_discard_title
            reprocess -> R.string.compare_reprocess_title
            else -> R.string.compare_discard_title
        }
        val message = when {
            isMock -> R.string.compare_mock_discard_message
            reprocess -> R.string.compare_reprocess_message
            else -> R.string.compare_discard_message
        }
        ScanDialog(
            onDismissRequest = { pendingExit = null },
            title = { Text(stringResource(title)) },
            text = { Text(stringResource(message)) },
            confirmButton = {
                Button(onClick = { pendingExit = null }, modifier = Modifier.testTag("compare-continue")) {
                    Text(stringResource(R.string.editor_continue))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingExit = null
                        reject()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.testTag("compare-confirm-discard")
                ) {
                    Text(stringResource(if (reprocess) R.string.ai_compare_reprocess else R.string.compare_discard_action))
                }
            }
        )
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
        topBar = {
            ScanTopBar(
                title = {
                    Text(
                        stringResource(if (isMock) R.string.mock_compare else R.string.ai_compare_title),
                        maxLines = 1
                    )
                },
                navigationIcon = {
                    ScanIconButton(
                        ScanIcon.BACK,
                        stringResource(R.string.back),
                        { pendingExit = CompareExit.DISCARD },
                        Modifier.testTag("compare-back")
                    )
                },
                actions = {
                    Box {
                        ScanIconButton(ScanIcon.MORE, stringResource(R.string.more_actions),
                            { moreOpen = true }, Modifier.testTag("compare-more"), editsEnabled)
                        DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.region_restore_title)) },
                                onClick = { moreOpen = false; openRegionRestore() },
                                modifier = Modifier.testTag("compare-region-restore")
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            val panelHeight = maxHeight * .44f
            val wide = maxWidth >= 600.dp && LocalDensity.current.fontScale < 1.5f
            Column(Modifier.fillMaxSize()) {
                if (isMock) {
                    Text(
                        stringResource(R.string.mock_notice),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = ScanSpacing.page, vertical = ScanSpacing.small)
                            .testTag("compare-mock-banner"),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                ComparisonModes(mode, { mode = it }, "compare")
                BoxWithConstraints(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clipToBounds()
                        .background(LocalCanvasTone.current.color)
                        .pointerInput(candidate.row.id) {
                            detectTransformGestures { _, pan, scale, _ ->
                                zoom = (zoom * scale).coerceIn(1f, 8f)
                                offset = if (zoom == 1f) Offset.Zero else offset + pan
                            }
                        }
                        .pointerInput(candidate.row.id) {
                            detectTapGestures(onDoubleTap = { zoom = if (zoom > 1f) 1f else 2.5f; offset = Offset.Zero })
                        },
                    contentAlignment = Alignment.Center
                ) {
                    val transform = Modifier.fillMaxSize().graphicsLayer {
                        scaleX = zoom
                        scaleY = zoom
                        translationX = offset.x
                        translationY = offset.y
                    }
                    if (mode == BrushView.SIDE) {
                        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Box(Modifier.weight(1f).fillMaxHeight().clipToBounds()) {
                                Image(before, null, transform, contentScale = ContentScale.Fit)
                            }
                            Box(Modifier.weight(1f).fillMaxHeight().clipToBounds()) {
                                after?.let { Image(it, null, transform, contentScale = ContentScale.Fit) }
                            }
                        }
                    } else {
                        if (mode == BrushView.RESULT) {
                            after?.let { Image(it, null, transform, contentScale = ContentScale.Fit) }
                        } else if (mode == BrushView.ORIGINAL) {
                            Image(before, null, transform, contentScale = ContentScale.Fit)
                        }
                        if (mode == BrushView.SLIDE) {
                            val density = LocalDensity.current
                            val viewportW = constraints.maxWidth.toFloat()
                            val viewportH = constraints.maxHeight.toFloat()
                            val aspect = before.width.toFloat() / before.height
                            val fittedW = minOf(viewportW, viewportH * aspect)
                            val fittedH = fittedW / aspect
                            val imageW = fittedW * zoom
                            val imageH = fittedH * zoom
                            val left = (viewportW - imageW) / 2 + offset.x
                            val top = (viewportH - imageH) / 2 + offset.y
                            val x = left + imageW * split
                            val handleRadius = with(density) { 24.dp.toPx() }
                            val visibleTop = maxOf(0f, top)
                            val visibleBottom = minOf(viewportH, top + imageH)
                            val handleRange = (visibleBottom - visibleTop - 2 * handleRadius).coerceAtLeast(1f)
                            val handleY = if (visibleBottom - visibleTop > 2 * handleRadius)
                                visibleTop + handleRadius + handleRange * handlePosition else (visibleTop + visibleBottom) / 2
                            val latestWidth by rememberUpdatedState(imageW)
                            val latestRange by rememberUpdatedState(handleRange)
                            Box(
                                Modifier.fillMaxSize().drawWithContent {
                                    clipRect(left = left, top = top, right = x, bottom = top + imageH) {
                                        this@drawWithContent.drawContent()
                                    }
                                }
                            ) { Image(before, null, transform, contentScale = ContentScale.Fit) }
                            if (after != null) {
                                Box(
                                    Modifier.fillMaxSize().drawWithContent {
                                        clipRect(left = x, top = top, right = left + imageW, bottom = top + imageH) {
                                            this@drawWithContent.drawContent()
                                        }
                                    }
                                ) { Image(after, null, transform, contentScale = ContentScale.Fit) }
                            }
                            Canvas(Modifier.fillMaxSize()) { drawComparisonDivider(x, visibleTop, visibleBottom) }
                            if (x in 0f..viewportW && visibleBottom > visibleTop) {
                                val description = stringResource(R.string.editor_compare_handle)
                                ComparisonHandle(
                                    Modifier.align(Alignment.TopStart)
                                        .absoluteOffset {
                                            IntOffset((x - handleRadius).roundToInt(), (handleY - handleRadius).roundToInt())
                                        }
                                        .testTag("compare-handle")
                                        .semantics {
                                            contentDescription = description
                                            progressBarRangeInfo = ProgressBarRangeInfo(split, 0f..1f)
                                            setProgress { split = it.coerceIn(0f, 1f); true }
                                        }
                                        .pointerInput(candidate.row.id) {
                                            detectDragGestures { change, delta ->
                                                change.consume()
                                                if (latestWidth > 0f) {
                                                    split = (split + delta.x / latestWidth).coerceIn(0f, 1f)
                                                    handlePosition = (handlePosition + delta.y / latestRange).coerceIn(0f, 1f)
                                                }
                                            }
                                        }
                                )
                            }
                        }
                    }
                    if (previewUpdating) {
                        Surface(
                            Modifier.align(Alignment.Center).padding(ScanSpacing.page).testTag("compare-preview-loading"),
                            shape = MaterialTheme.shapes.medium,
                            tonalElevation = 4.dp
                        ) {
                            Row(
                                Modifier.padding(horizontal = ScanSpacing.page, vertical = ScanSpacing.grid),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(ScanSpacing.grid)
                            ) {
                                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                Text(
                                    stringResource(R.string.ai_compare_preview_updating),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    } else if (previewFailed) {
                        Surface(
                            Modifier.align(Alignment.Center).padding(ScanSpacing.page).testTag("compare-preview-error"),
                            color = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            shape = MaterialTheme.shapes.medium
                        ) {
                            Column(
                                Modifier.padding(ScanSpacing.page),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)
                            ) {
                                Text(
                                    stringResource(R.string.ai_compare_preview_failed),
                                    style = MaterialTheme.typography.bodySmall
                                )
                                TextButton(
                                    onClick = retryPreview,
                                    modifier = Modifier.testTag("compare-preview-retry")
                                ) {
                                    Text(stringResource(R.string.retry))
                                }
                            }
                        }
                    } else if (zoom > 1f && native == null) {
                        Surface(Modifier.align(Alignment.BottomCenter).padding(8.dp)) {
                            Text(
                                stringResource(R.string.editor_compare_hd_pending),
                                Modifier.padding(8.dp),
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
                ComparisonPanel(panelHeight) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (mode != BrushView.RESULT) Text(beforeLabel, style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.weight(1f))
                        if (regions.isNotEmpty()) {
                            Text(
                                stringResource(R.string.ai_compare_regions_badge, regions.size),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.testTag("compare-regions-badge")
                            )
                            Spacer(Modifier.weight(1f))
                        }
                        if (mode != BrushView.ORIGINAL) Text(afterLabel, style = MaterialTheme.typography.labelMedium)
                    }
                    val reprocessLabel = stringResource(if (isMock) R.string.editor_discard else R.string.ai_compare_reprocess)
                    val brushLabel = stringResource(R.string.brush_title)
                    val editBrush = { openBrush(BrushViewport(mode, split, handlePosition, zoom, offset)) }
                    val applyLabel = stringResource(if (isMock) R.string.mock_apply else R.string.ai_compare_apply)
                    val applyButton: @Composable (Modifier) -> Unit = { modifier ->
                        Button(onClick = apply, enabled = editsEnabled, modifier = modifier.testTag("mock-apply")) {
                            ComparisonActionLabel(ScanIcon.CHECK, applyLabel)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
                        OutlinedButton(
                            onClick = { pendingExit = CompareExit.REPROCESS },
                            modifier = Modifier.weight(1f).testTag("mock-reject"),
                            contentPadding = PaddingValues(horizontal = ScanSpacing.small, vertical = ScanSpacing.small)
                        ) {
                            ComparisonActionLabel(if (isMock) ScanIcon.DELETE else ScanIcon.ROTATE, reprocessLabel)
                        }
                        FilledTonalButton(
                            onClick = editBrush,
                            enabled = editsEnabled,
                            modifier = Modifier.weight(1f).testTag("compare-local-brush"),
                            contentPadding = PaddingValues(horizontal = ScanSpacing.small, vertical = ScanSpacing.small)
                        ) {
                            ComparisonActionLabel(ScanIcon.ADJUST, brushLabel)
                        }
                        if (wide) applyButton(Modifier.weight(1f))
                    }
                    if (!wide) applyButton(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

private enum class CompareExit { DISCARD, REPROCESS }
