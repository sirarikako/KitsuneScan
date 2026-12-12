package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kitsunescan.R
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.ai.RestorationCandidate
import com.kitsunescan.engine.renderer.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private data class NativeComparison(val images: Pair<Bitmap, Bitmap>? = null, val failed: Boolean = false)

@Composable
internal fun CompareScreen(
    snapshot: RenderSnapshot,
    candidate: RestorationCandidate,
    busy: Boolean,
    previewUpdating: Boolean,
    previewFailed: Boolean,
    vm: EditorViewModel,
    viewportState: MutableState<BrushViewport>,
    host: EditorWorkspaceHost,
    visualIdentity: PreviewIdentity?,
    reject: (Boolean) -> Unit,
    openBrush: (Boolean, () -> Boolean) -> Unit,
    retryPreview: () -> Unit,
    apply: () -> Unit
) {
    val isMock = candidate.row.actualBackend == "MOCK"
    var sliding by rememberSaveable(candidate.row.id) { mutableStateOf(false) }
    val originalPreview = remember(candidate.row.id) { OriginalPreviewState() }
    var viewport by viewportState
    var canvasOwnsTouch by remember(candidate.row.id) { mutableStateOf(false) }
    val zoomed = viewport.anchor.scale > 0f
    val editsEnabled = !previewUpdating && !previewFailed
    // Reset synchronously when the edited preview changes. The previous coroutine's
    // result may still exist until cancellation has reached the renderer.
    val native by key(candidate.after, editsEnabled, zoomed) {
        produceState(NativeComparison()) {
            if (zoomed && editsEnabled) {
                try {
                    val images = vm.renderComparison(snapshot, candidate)
                    currentCoroutineContext().ensureActive()
                    value = NativeComparison(images)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: Exception) {
                    value = NativeComparison(failed = true)
                } catch (_: OutOfMemoryError) {
                    value = NativeComparison(failed = true)
                }
            }
        }
    }
    val before = native.images?.first ?: candidate.before
    val after = if (editsEnabled) (native.images?.second ?: candidate.after) else null
    val originalLabel = stringResource(R.string.brush_original)
    val beforeLabel = originalLabel
    val afterLabel = stringResource(R.string.brush_result)
    var moreOpen by remember { mutableStateOf(false) }
    var pendingExit by rememberSaveable(candidate.row.id) { mutableStateOf<CompareExit?>(null) }

    val actionsEnabled = editsEnabled && !busy && pendingExit == null
    val brushAvailability = brushAccess(snapshot.copy(restoration = candidate.row), vm)
    val brushReason = brushAvailability.reason?.let { stringResource(it) }
    val canNavigateCanvas by rememberUpdatedState(!busy && pendingExit == null)
    val showingOriginal = originalPreview.isShowing(actionsEnabled)
    val showSplit = sliding && !showingOriginal

    BackHandler { if (!busy) pendingExit = CompareExit.DISCARD }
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
                ScanDialogAction(ScanDialogActionRole.Primary, onClick = { pendingExit = null }, modifier = Modifier.testTag("compare-continue")) {
                    Text(stringResource(R.string.editor_continue))
                }
            },
            dismissButton = {
                ScanDialogAction(ScanDialogActionRole.Destructive,
                    onClick = {
                        pendingExit = null
                        reject(reprocess)
                    },
                    modifier = Modifier.testTag("compare-confirm-discard")
                ) {
                    Text(stringResource(if (reprocess) R.string.ai_compare_reprocess else R.string.compare_discard_action))
                }
            }
        )
    }

    host(WorkspaceSlots(
        mode = WorkspaceVisualMode.COMPARE,
        top = { visualReady ->
            ScanTopBar(
                title = {
                    Text(
                        stringResource(if (isMock) R.string.mock_compare else R.string.ai_compare_title),
                        autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = LocalTextStyle.current.fontSize),
                        maxLines = 1
                    )
                },
                navigationIcon = {
                    ScanIconButton(
                        ScanIcon.BACK,
                        stringResource(R.string.back),
                        { pendingExit = CompareExit.DISCARD },
                        Modifier.testTag("compare-back"),
                        enabled = visualReady && !busy
                    )
                },
                actions = {
                    Box {
                        ScanIconButton(ScanIcon.MORE, stringResource(R.string.more_actions),
                            { moreOpen = true }, Modifier.testTag("compare-more"), visualReady && !busy && pendingExit == null)
                        DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(if (isMock) R.string.editor_discard else R.string.ai_compare_reprocess)) },
                                onClick = {
                                    moreOpen = false
                                    pendingExit = CompareExit.REPROCESS
                                },
                                modifier = Modifier.testTag("compare-reprocess")
                            )
                        }
                    }
                }
            )
        },
        canvas = { visit ->
            BoxWithConstraints(
                Modifier
                    .fillMaxSize()
                    .clipToBounds()
                    .background(LocalCanvasTone.current.color)
                    .testTag("compare-canvas")
                    .pointerInput(candidate.row.id) {
                        detectTransformGestures { focus, pan, scale, _ ->
                            if (visit.interactive && canNavigateCanvas) {
                                val canvas = Rect(Offset.Zero, Size(size.width.toFloat(), size.height.toFloat()))
                                viewport = BrushLayout(canvas, snapshot.geometry.width, snapshot.geometry.height,
                                    viewport, margin = 8.dp.toPx()).navigate(focus, pan, scale)
                            }
                        }
                    }
                    .pointerInput(candidate.row.id) {
                        detectTapGestures(onDoubleTap = {
                            if (visit.interactive && canNavigateCanvas) {
                                val canvas = Rect(Offset.Zero, Size(size.width.toFloat(), size.height.toFloat()))
                                viewport = BrushLayout(canvas, snapshot.geometry.width, snapshot.geometry.height,
                                    viewport, margin = 8.dp.toPx()).toggleZoom()
                            }
                        })
                    }
                    .pointerInput(candidate.row.id) {
                        // See the down after the handle, but before the tap detector consumes it.
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            if (down.isConsumed) return@awaitEachGesture
                            canvasOwnsTouch = true
                            try {
                                do {
                                    val event = awaitPointerEvent()
                                } while (event.changes.any { it.pressed })
                            } finally {
                                canvasOwnsTouch = false
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                val canvas = Rect(0f, 0f, constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
                val margin = with(LocalDensity.current) { 8.dp.toPx() }
                val layout = BrushLayout(canvas, snapshot.geometry.width, snapshot.geometry.height,
                    viewport, showSplit, showingOriginal, margin)
                var origin by remember { mutableStateOf<Offset?>(null) }
                Canvas(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }) {
                    val root = origin
                    if (root != null && !layout.resultPage.isEmpty) {
                        val hold = visit.source.takeIf { after == null && visit.fromMode == WorkspaceVisualMode.BRUSH }
                        val leases = if (native.images == null) listOfNotNull(
                            candidate.beforeLease, candidate.afterLease.takeIf { after != null }
                        ) else emptyList()
                        val raster = hold?.result
                        val frame = if (hold != null && raster == null) {
                            hold.reposition(layout.resultPage.translate(root), Rect(root, size))
                        } else {
                            workspaceComparisonFrame(layout, root, size, viewport.anchor, before,
                                raster?.bitmap ?: after, showSplit, showingOriginal, raster?.patches.orEmpty(),
                                leases = (leases + hold?.leases.orEmpty()).distinct(),
                                edited = hold?.content?.edited == true)
                                .let { if (hold == null) it else it.copy(identity = hold.identity) }
                        }
                        visit.present(this, frame, ready = hold == null)
                    }
                }
                if (showSplit) {
                    ComparisonHandle(
                        canvas, layout.resultPage, viewportState, "compare-handle",
                        enabled = visit.interactive && actionsEnabled,
                        canStartDrag = { !canvasOwnsTouch }
                    )
                }
                if (isMock) {
                    Surface(
                        Modifier.align(Alignment.TopCenter).padding(ScanSpacing.small)
                            .testTag("compare-mock-banner"),
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    ) {
                        Text(stringResource(R.string.mock_notice), Modifier.padding(ScanSpacing.small),
                            style = MaterialTheme.typography.bodySmall)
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
                } else if (zoomed && native.images == null && editsEnabled && !visit.prefersSourceDetail) {
                    Surface(Modifier.align(Alignment.BottomCenter).padding(8.dp)) {
                        Text(
                            stringResource(if (native.failed) R.string.editor_hd_unavailable else R.string.editor_compare_hd_pending),
                            Modifier.padding(8.dp),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }

        },
        bottom = { visualReady ->
            val panelHeight = maxHeight * .44f
            val footer: @Composable ColumnScope.() -> Unit = {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
                    FilledTonalButton(
                        onClick = { openBrush(sliding) { pendingExit == null } },
                        enabled = visualReady && actionsEnabled && brushAvailability == BrushAccess.AVAILABLE,
                        modifier = Modifier.weight(1f).testTag("compare-local-brush").semantics {
                            if (brushReason != null) stateDescription = brushReason
                        },
                        contentPadding = PaddingValues(horizontal = ScanSpacing.small, vertical = ScanSpacing.small)
                    ) {
                        ComparisonActionLabel(ScanIcon.ERASER, stringResource(R.string.brush_title))
                    }
                    Button(
                        onClick = apply,
                        enabled = visualReady && actionsEnabled,
                        modifier = Modifier.weight(1f).testTag("mock-apply"),
                        contentPadding = PaddingValues(horizontal = ScanSpacing.small, vertical = ScanSpacing.small)
                    ) {
                        val label = stringResource(if (isMock) R.string.mock_apply else R.string.ai_compare_apply)
                        ComparisonActionLabel(ScanIcon.CHECK, label)
                    }
                }
            }

            ComparisonPanel(panelHeight) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val status = when {
                        showingOriginal -> originalLabel
                        sliding -> stringResource(R.string.compare_split_status, beforeLabel, afterLabel)
                        else -> afterLabel
                    }
                    val statusStyle = MaterialTheme.typography.labelMedium
                    Text(
                        status,
                        modifier = Modifier.weight(1f).testTag("compare-status"),
                        autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = statusStyle.fontSize),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = statusStyle
                    )
                    ComparisonActions(
                        sliding = sliding,
                        onToggleSlide = { sliding = it },
                        slideEnabled = visualReady && actionsEnabled,
                        originalPreview = originalPreview,
                        originalEnabled = visualReady && actionsEnabled,
                        tagPrefix = "compare"
                    )
                }
                if (brushReason != null) Text(brushReason,
                    modifier = Modifier.testTag("compare-brush-reason"),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                footer()
            }
        },
        canShowWithoutFrame = after == null,
        keepSource = after == null,
        identity = visualIdentity
    ))

}

private enum class CompareExit { DISCARD, REPROCESS }
