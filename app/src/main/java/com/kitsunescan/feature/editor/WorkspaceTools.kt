package com.kitsunescan.feature.editor

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.constrainHeight
import com.kitsunescan.R
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.designsystem.ScanIcon
import com.kitsunescan.core.designsystem.ScanTool
import kotlin.math.roundToInt

@Composable
internal fun <Panel> WorkspaceTools(panel: Panel, content: @Composable (Panel, Boolean) -> Unit) {
    val travel = with(LocalDensity.current) { 8.dp.roundToPx() }
    AnimatedContent(
        targetState = panel,
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.BottomCenter,
        transitionSpec = {
            (fadeIn(tween(200)) + slideInVertically(tween(200)) { travel })
                .togetherWith(fadeOut(tween(110)) + slideOutVertically(tween(110)) { travel })
                .using(SizeTransform(clip = true) { _, _ -> tween(260, easing = FastOutSlowInEasing) })
        },
        label = "Editor tools"
    ) { displayed ->
        val current = displayed == panel
        val enabled = current && transition.currentState == EnterExitState.Visible
        val input = if (enabled) Modifier else Modifier
            .semantics { hideFromAccessibility() }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                }
            }
        Column(input.fillMaxWidth()) { content(displayed, enabled) }
    }
}

/** Match the outgoing measured height for the first frame of a new workspace mode. */
@Composable
internal fun WorkspacePanelHandoff(
    height: MutableIntState,
    onReady: (Boolean) -> Unit = {},
    content: @Composable () -> Unit
) {
    val previous = remember(height) { height.intValue }
    val animated = remember(height) { Animatable(previous.toFloat()) }
    var measured by remember { mutableIntStateOf(0) }
    var ready by remember(height) { mutableStateOf(previous <= 0) }
    LaunchedEffect(measured) {
        if (!ready && measured > 0) {
            animated.animateTo(measured.toFloat(), tween(260, easing = FastOutSlowInEasing))
            ready = true
        }
    }
    SideEffect { onReady(ready) }
    Layout(
        content = { Box(Modifier.onSizeChanged { measured = it.height }) { content() } },
        modifier = Modifier.fillMaxWidth().clipToBounds().onSizeChanged { height.intValue = it.height }
    ) { measurables, constraints ->
        val panel = measurables.single().measure(constraints.copy(minHeight = 0))
        val visible = if (ready) panel.height else constraints.constrainHeight(animated.value.roundToInt())
        layout(panel.width, visible) { panel.placeRelative(0, visible - panel.height) }
    }
}

@Composable
internal fun WorkspaceMainTools(snapshot: RenderSnapshot, vm: EditorViewModel, enabled: Boolean,
    previewReady: Boolean, busy: Boolean, openCrop: () -> Unit) {
    val access = brushAccess(snapshot, vm)
    val brushReason = access.reason?.let { stringResource(it) }
    val unavailableReason = brushReason ?: when {
        busy -> stringResource(R.string.brush_wait_for_edit)
        !previewReady -> stringResource(R.string.preview_failed)
        else -> null
    }
    val canUseTools = enabled && previewReady
    Column(Modifier.fillMaxWidth()) {
        if (brushReason != null) Text(
            brushReason,
            modifier = Modifier.padding(horizontal = 8.dp).testTag("editor-brush-reason"),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp).testTag("editor-main-tools"),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            ScanTool(
                ScanIcon.CROP,
                stringResource(R.string.editor_crop),
                openCrop,
                Modifier.weight(1f).testTag("editor-tab-0"),
                canUseTools
            )
            ScanTool(
                ScanIcon.ADJUST,
                stringResource(R.string.editor_adjust),
                {
                    vm.beginAdjustmentPanel()
                    vm.setPanel(EditorPanel.ADJUST)
                },
                Modifier.weight(1f).testTag("editor-tab-1"),
                canUseTools
            )
            ScanTool(
                ScanIcon.PALETTE,
                stringResource(R.string.editor_filters),
                { vm.setPanel(EditorPanel.FILTER) },
                Modifier.weight(1f).testTag("editor-tab-2"),
                canUseTools
            )
            ScanTool(
                ScanIcon.AI,
                stringResource(R.string.editor_tool_ai),
                { vm.setPanel(EditorPanel.AI) },
                Modifier.weight(1f).testTag("editor-tab-3"),
                canUseTools
            )
            val fullBrushLabel = stringResource(R.string.brush_title)
            ScanTool(
                ScanIcon.ERASER,
                stringResource(R.string.brush_toolbar_label),
                { vm.openWorkspaceBrush() },
                Modifier.weight(1f).testTag("editor-tab-4").semantics {
                    contentDescription = fullBrushLabel
                    if (unavailableReason != null) stateDescription = unavailableReason
                },
                canUseTools && access == BrushAccess.AVAILABLE
            )
        }
    }
}
