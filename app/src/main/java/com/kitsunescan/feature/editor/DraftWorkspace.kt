package com.kitsunescan.feature.editor

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.renderer.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DraftWorkspace(
    state: EditorState,
    vm: EditorViewModel,
    workspaceHost: EditorWorkspaceHost,
    ordinaryAnchor: MutableState<CanvasAnchor>,
    visualIdentity: PreviewIdentity?,
    leave: (String?) -> Unit,
    back: () -> Unit,
    onDone: () -> Unit,
    onSize: () -> Unit
) {
    val snapshot = state.snapshot
    val editorBitmap = state.bitmap
    val enabled = state.toolsEnabled
    val canNavigateDraft = state.canNavigateDraft
    val mainEditor = state.workspace == EditorWorkspace.main
    val retry = stringResource(R.string.retry)
    var pageMenu by remember { mutableStateOf(false) }
    val index = state.pageIds.indexOf(state.pageId)
    workspaceHost(WorkspaceSlots(
        mode = WorkspaceVisualMode.EDITOR,
        top = { visualReady ->
            Column {
                ScanTopBar(
                    title = { Text(stringResource(R.string.editor_title), maxLines = 1) },
                    navigationIcon = {
                        ScanIconButton(
                            ScanIcon.BACK,
                            stringResource(R.string.back),
                            { back() },
                            Modifier.testTag("editor-back"),
                            visualReady && !state.busy
                        )
                    },
                    actions = {
                        ScanIconButton(
                            ScanIcon.UNDO,
                            stringResource(R.string.action_undo),
                            vm::undo,
                            Modifier.testTag("editor-undo"),
                            visualReady && enabled && state.canUndo && mainEditor
                        )
                        ScanIconButton(
                            ScanIcon.REDO,
                            stringResource(R.string.action_redo),
                            vm::redo,
                            Modifier.testTag("editor-redo"),
                            visualReady && enabled && state.canRedo && mainEditor
                        )
                        ScanIconButton(
                            ScanIcon.CHECK,
                            stringResource(R.string.editor_done),
                            { onDone() },
                            Modifier.testTag("editor-done"),
                            visualReady && canNavigateDraft && mainEditor
                        )
                    }
                )
                if (snapshot?.restoration?.actualBackend == "MOCK") {
                    Text(
                        stringResource(R.string.mock_applied),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 8.dp),
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
        },
        canvas = { visit ->
            if (snapshot != null && !state.previewFailed) {
                WorkspaceCanvas(
                    revision = snapshot.revision.id,
                    pixels = IntSize(snapshot.geometry.width, snapshot.geometry.height),
                    anchor = ordinaryAnchor,
                    preview = editorBitmap,
                    busy = state.busy,
                    transient = state.transientPreview,
                    cropReturn = state.cropReturn,
                    onCropReturnConsumed = vm::consumeCropReturn,
                    preparingCrop = state.geometryPreparing,
                    modifier = Modifier.fillMaxSize()
                ) { vm.renderNative(snapshot) }
            } else {
                Box(
                    Modifier.fillMaxSize().background(LocalCanvasTone.current.color),
                    contentAlignment = Alignment.Center
                ) {
                    val held = visit.source
                    if (held != null) {
                        Canvas(Modifier.matchParentSize()) {
                            val viewport = visit.viewport ?: return@Canvas
                            val destination = held.image.translate(viewport.center - held.viewport.center)
                            visit.present(this, held.reposition(destination, viewport), ready = false)
                        }
                    }
                    if (state.busy && held == null) CircularProgressIndicator()
                    // The snackbar occupies the bottom of the canvas during a failed
                    // candidate handoff. Keep the retry button clear of its hit area.
                    else if (!state.busy) Surface(Modifier.align(Alignment.Center)) {
                        Column(Modifier.padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(stringResource(R.string.preview_failed))
                            if (state.previewFailed && state.draft != null) {
                                TextButton(onClick = vm::retryWorkspacePreview, modifier = Modifier.testTag("editor-preview-retry")) {
                                    Text(retry)
                                }
                            }
                        }
                    }
                }
            }
        },
        bottom = { visualReady ->
            val parameterHeight = (maxHeight - 96.dp).coerceAtLeast(96.dp)
            if (state.draft != null) {
                WorkspaceTools(state.draftPanel) { displayed, interactive ->
                    val toolEnabled = visualReady && enabled && interactive
                    when (displayed) {
                        EditorPanel.ADJUST -> if (snapshot != null) AdjustmentPanel(
                            Adjustment.parse(snapshot.adjustment?.parametersJson),
                            state.errorNonce,
                            toolEnabled,
                            parameterHeight,
                            vm,
                            { vm.closePanel(true) },
                            { vm.closePanel(false) }
                        )
                        EditorPanel.FILTER -> if (snapshot != null) {
                            FilterPanel(snapshot, toolEnabled, parameterHeight, vm) { vm.closePanel(false) }
                        }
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
                                    visualReady && canNavigateDraft && interactive && index > 0
                                )
                                Box {
                                    TextButton(
                                        enabled = toolEnabled,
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
                                            onClick = { pageMenu = false; onSize() },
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
                                    visualReady && canNavigateDraft && interactive && index >= 0 && index < state.pageIds.lastIndex
                                )
                            }
                            if (snapshot != null) {
                                WorkspaceMainTools(snapshot, vm, toolEnabled, editorBitmap != null, state.busy) {
                                    workspaceHost.pinCropSource()?.let { ordinaryAnchor.value = it }
                                    vm.openGeometry(ordinaryAnchor.value)
                                }
                            }
                        }
                    }
                }
            }
        },
        canShowWithoutFrame = state.previewFailed || (snapshot == null && !state.busy),
        keepSource = state.previewFailed,
        readyToTransition = !state.busy,
        identity = visualIdentity
    ))
}
