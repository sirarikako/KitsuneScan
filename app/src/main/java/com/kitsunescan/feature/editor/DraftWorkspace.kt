package com.kitsunescan.feature.editor

import android.os.SystemClock

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.renderer.*
import kotlinx.coroutines.delay

internal fun resolveEditorPageCount(
    pageId: String?,
    pageIds: List<String>,
    initialPosition: Int,
    initialTotal: Int
): Pair<Int, Int>? {
    val index = pageIds.indexOf(pageId)
    return when {
        index >= 0 -> (index + 1) to pageIds.size
        pageIds.isEmpty() && initialPosition in 1..initialTotal -> initialPosition to initialTotal
        else -> null
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DraftWorkspace(
    state: EditorState,
    vm: EditorViewModel,
    workspaceHost: EditorWorkspaceHost,
    ordinaryAnchor: MutableState<CanvasAnchor>,
    visualIdentity: PreviewIdentity?,
    entryPreview: EditorEntryPreview? = null,
    pageTurn: EditorPageTurn? = null,
    heldPage: EditorPageTurn? = null,
    showTurnProgress: Boolean = false,
    retryOpen: (() -> Unit)? = null,
    onTargetDraw: () -> Unit = {},
    initialPagePosition: Int = 0,
    initialPageTotal: Int = 0,
    onUnavailableBrushClick: (String) -> Unit = {},
    onBrushHintAvailabilityChanged: (String?) -> Unit = {},
    leave: (String?) -> Unit,
    back: () -> Unit,
    backWhileOpening: Boolean,
    onDone: () -> Unit,
    onSize: () -> Unit
) {
    val snapshot = state.renderInput
    val parameters = state.parameters
    if (parameters != null && state.exitFailed) {
        ToolExitDialog(if (state.parameterPreviewFailed) R.string.preview_failed else R.string.tool_write_failed,
            vm::discardParameters, vm::continueEditing, vm::retryParameterExit)
    }
    val editorBitmap = state.bitmap
    val thumbnail = entryPreview?.visible?.takeIf {
        mainEntryPreviewMatches(state, entryPreview, it)
    }
    val pendingEntry = entryPreview?.candidate != null && editorBitmap == null && !state.previewFailed
    var showEntryProgress by remember(pendingEntry) { mutableStateOf(false) }
    LaunchedEffect(pendingEntry) {
        if (pendingEntry) {
            delay(ENTRY_PREVIEW_PROGRESS_DELAY_MS)
            showEntryProgress = true
        }
    }
    // Closing an already painted draft normally takes only a frame or two.
    val pendingExit = state.finishingDraft && state.busy && editorBitmap != null && pageTurn == null
    var showExitProgress by remember(state.sessionId, pendingExit) { mutableStateOf(false) }
    LaunchedEffect(state.sessionId, pendingExit) {
        if (pendingExit) {
            delay(ENTRY_PREVIEW_PROGRESS_DELAY_MS)
            showExitProgress = true
        }
    }
    val canvasProgress = when {
        pageTurn != null -> showTurnProgress
        pendingExit -> showExitProgress
        thumbnail != null -> !state.closed && editorBitmap == null && showEntryProgress
        else -> state.busy || state.parameterExitPending
    }
    val enabled = pageTurn == null && state.toolsEnabled && !state.parameterExitPending
    val canNavigateDraft = pageTurn == null && state.canNavigateDraft
    val mainEditor = state.workspace == EditorWorkspace.main
    var confirmRestore by remember(state.sessionId, state.draft?.workingRevisionId) { mutableStateOf(false) }
    if (confirmRestore && mainEditor && enabled && state.canRestoreOriginal) {
        ScanDialog(
            onDismissRequest = { confirmRestore = false },
            title = { Text(stringResource(R.string.editor_restore_original)) },
            text = { Text(stringResource(R.string.editor_restore_original_message)) },
            dismissButton = {
                ScanDialogAction(ScanDialogActionRole.Secondary, { confirmRestore = false },
                    Modifier.testTag("restore-original-cancel")) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                ScanDialogAction(ScanDialogActionRole.Destructive, {
                    confirmRestore = false
                    vm.restoreOriginal()
                }, Modifier.testTag("restore-original-confirm")) { Text(stringResource(R.string.editor_restore_original)) }
            }
        )
    }
    val entryDraw = vm.onEntryDraw
    val retry = stringResource(R.string.retry)
    var pageMenu by remember(state.sessionId) { mutableStateOf(false) }
    val index = state.pageIds.indexOf(state.pageId)
    val pageCount = heldPage?.pageCount ?: resolveEditorPageCount(state.pageId, state.pageIds, initialPagePosition, initialPageTotal)
    workspaceHost(WorkspaceSlots(
        mode = WorkspaceVisualMode.EDITOR,
        top = { visualReady ->
            Column {
                val history = parameters?.finish()?.history
                val title = when (state.draftPanel) {
                    EditorPanel.ADJUST -> R.string.editor_adjust
                    EditorPanel.FILTER -> R.string.editor_filters
                    else -> R.string.editor_title
                }
                val backEnabled = backWhileOpening ||
                    (visualReady && !state.busy && !state.closed && !state.parameterExitPending)
                WorkspaceTopBar(title, "editor", backEnabled, back,
                    enabled && (history?.past?.isNotEmpty() ?: (mainEditor && state.canUndo)),
                    enabled && (history?.future?.isNotEmpty() ?: (mainEditor && state.canRedo)),
                    vm::undo, vm::redo,
                    beforeUndo = {
                        if (mainEditor) {
                            ScanIconButton(ScanIcon.RESET, stringResource(R.string.editor_restore_original),
                                { confirmRestore = true }, Modifier.testTag("editor-restore-original"),
                                visualReady && enabled && state.canRestoreOriginal)
                        } else if (state.draftPanel == EditorPanel.ADJUST && parameters != null) {
                            val reset = Adjustment(filter = parameters.value.filter)
                            ScanIconButton(ScanIcon.RESET, stringResource(R.string.editor_reset), { vm.adjustment(reset) },
                                Modifier.testTag("adjust-reset"), visualReady && enabled && parameters.value != reset)
                        }
                    }) {
                    if (mainEditor) {
                        ScanIconButton(ScanIcon.CHECK, stringResource(R.string.save), onDone,
                            Modifier.testTag("editor-done"), visualReady && canNavigateDraft,
                            colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.primary))
                    }
                }
                if (heldPage?.mock ?: (snapshot?.restoration?.actualBackend == "MOCK" || thumbnail?.mock == true)) {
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
            val geometry = snapshot?.geometry ?: thumbnail?.geometry
            if (pageTurn != null || (geometry != null && !state.previewFailed)) {
                WorkspaceCanvas(
                    revision = snapshot?.revision?.id ?: thumbnail?.head?.revisionId,
                    content = snapshot?.let { PreviewPixels.of(checkNotNull(state.sessionId), it, RenderSpec()) },
                    pixels = geometry?.let { IntSize(it.width, it.height) } ?: IntSize(1, 1),
                    anchor = ordinaryAnchor,
                    preview = editorBitmap,
                    busy = state.busy || state.parameterExitPending || pageTurn != null,
                    transient = state.transientPreview,
                    cropReturn = state.cropReturn,
                    onCropReturnConsumed = vm::consumeCropReturn,
                    preparingCrop = state.geometryPreparing,
                    modifier = Modifier.fillMaxSize(),
                    entryPreview = thumbnail?.bitmap,
                    showEmptyFailure = !state.closed,
                    showProgress = canvasProgress,
                    heldPageFrame = heldPage?.frame,
                    pageTurnPending = pageTurn != null,
                    onPageTurnDraw = {
                        if (pageTurn != null && state.sessionId != pageTurn.sourceSession &&
                            state.pageId == pageTurn.target && editorBitmap != null) onTargetDraw()
                    },
                    onEntryReplaced = { entryPreview?.clear() },
                    onEntryDraw = entryDraw
                ) { vm.renderNative(checkNotNull(snapshot)) }
                if (state.parameterPreviewFailed && !state.exitFailed) {
                    Surface(Modifier.align(Alignment.Center)) {
                        TextButton(onClick = vm::retryParameterPreview, modifier = Modifier.testTag("parameter-preview-retry")) {
                            Text(stringResource(R.string.preview_failed) + " · " + retry)
                        }
                    }
                }
            } else {
                Box(
                    Modifier.fillMaxSize().background(LocalCanvasTone.current.color).then(
                        Modifier.drawWithContent {
                            visit.clearPaintedFrame()
                            drawContent()
                            entryDraw?.invoke(EditorEntryDraw(null, 0, false))
                            visit.onCanvasDraw?.invoke()
                        }
                    ),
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
                    if (state.busy && held == null && (!pendingEntry || showEntryProgress)) {
                        CircularProgressIndicator()
                    }
                    // The snackbar occupies the bottom of the canvas during a failed
                    // candidate handoff. Keep the retry button clear of its hit area.
                    else if (!state.busy && !state.closed) Surface(Modifier.align(Alignment.Center)) {
                        Column(Modifier.padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(stringResource(R.string.preview_failed))
                            val retryPreview = if (state.previewFailed && state.draft != null) vm::retryWorkspacePreview
                                else retryOpen
                            if (retryPreview != null) {
                                TextButton(onClick = retryPreview, modifier = Modifier.testTag("editor-preview-retry")) {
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
            WorkspaceTools(state.draftPanel) { displayed, interactive ->
                val toolEnabled = visualReady && enabled && interactive
                when (displayed) {
                    EditorPanel.ADJUST -> if (snapshot != null) AdjustmentPanel(
                        Adjustment.parse(snapshot.adjustment?.parametersJson),
                        toolEnabled,
                        parameterHeight,
                        vm
                    )
                    EditorPanel.FILTER -> if (snapshot != null) {
                        FilterPanel(snapshot, toolEnabled, parameterHeight, vm)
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
                                { state.pageIds.getOrNull(index - 1)?.let(leave) },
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
                                        if (pageCount != null) {
                                            stringResource(R.string.editor_page_count, pageCount.first, pageCount.second)
                                        } else {
                                            stringResource(R.string.editor_page_count_unknown)
                                        }
                                    )
                                }
                                DropdownMenu(expanded = pageMenu && toolEnabled, onDismissRequest = { pageMenu = false }) {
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
                                { state.pageIds.getOrNull(index + 1)?.let(leave) },
                                Modifier.testTag("editor-next"),
                                visualReady && canNavigateDraft && interactive && index >= 0 && index < state.pageIds.lastIndex
                            )
                        }
                        WorkspaceMainTools(
                            snapshot = snapshot,
                            vm = vm,
                            enabled = toolEnabled,
                            previewReady = editorBitmap != null,
                            busy = state.busy,
                            onUnavailableBrushClick = onUnavailableBrushClick,
                            onBrushHintAvailabilityChanged = onBrushHintAvailabilityChanged
                        ) {
                            workspaceHost.pinCropSource()?.let { ordinaryAnchor.value = it }
                            vm.openGeometry(ordinaryAnchor.value)
                        }
                    }
                }
            }
        },
        canShowWithoutFrame = state.previewFailed || (snapshot == null && !state.busy),
        keepSource = state.previewFailed,
        readyToTransition = !state.busy,
        identity = visualIdentity,
        onDraw = vm.onPageDraw?.let { observe ->
            { visit, bottom ->
                observe(EditorPageDraw(
                    SystemClock.uptimeMillis(), state.sessionId, state.pageId, state.closed, pageTurn?.target,
                    visit.paintedIdentity?.page, visit.paintedRasterId, heldPage != null, visit.paintedImage,
                    visit.viewport, bottom,
                    canvasProgress
                ))
            }
        }
    ))
}

internal const val ENTRY_PREVIEW_PROGRESS_DELAY_MS = 250L

private fun mainEntryPreviewMatches(state: EditorState, entry: EditorEntryPreview, raster: PageThumbnailRaster): Boolean =
    entry.session == state.sessionId && raster.page.id == state.pageId &&
        state.workspace == EditorWorkspace.main && !state.previewFailed &&
        (state.snapshot == null || raster.matches(state.snapshot)) &&
        (if (state.closed) state.closedEntryRevisionId == raster.head.revisionId
        else state.draft == null || state.draft.workingRevisionId == raster.head.revisionId)
