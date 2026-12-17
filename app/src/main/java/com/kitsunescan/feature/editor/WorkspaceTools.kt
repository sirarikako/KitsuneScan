package com.kitsunescan.feature.editor

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.SizeTransform
import com.kitsunescan.core.designsystem.ScanMotion
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.designsystem.ScanIcon
import com.kitsunescan.core.designsystem.ScanTool

@Composable
internal fun <Panel> WorkspaceTools(panel: Panel, content: @Composable (Panel, Boolean) -> Unit) {
    val travel = with(LocalDensity.current) { ScanMotion.workspaceToolTravel.roundToPx() }
    AnimatedContent(
        targetState = panel,
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.BottomCenter,
        transitionSpec = {
            (fadeIn(tween(200)) + slideInVertically(tween(200)) { travel })
                .togetherWith(fadeOut(tween(110)) + slideOutVertically(tween(110)) { travel })
                .using(SizeTransform(clip = true) { _, _ -> tween(ScanMotion.workspaceMillis, easing = ScanMotion.workspaceEasing) })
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

@Composable
internal fun WorkspaceMainTools(
    snapshot: RenderSnapshot?,
    vm: EditorViewModel,
    enabled: Boolean,
    previewReady: Boolean,
    busy: Boolean,
    onUnavailableBrushClick: (String) -> Unit,
    onBrushHintAvailabilityChanged: (String?) -> Unit = {},
    openCrop: () -> Unit
) {
    val access = snapshot?.let { brushAccess(it, vm) }
    val accessReason = access?.reason?.let { stringResource(it) }
    val unavailableReason = accessReason ?: when {
        busy -> stringResource(R.string.brush_wait_for_edit)
        !previewReady -> stringResource(R.string.preview_failed)
        else -> null
    }
    val canUseTools = enabled && snapshot != null && previewReady
    val brushEnabled = canUseTools && access == BrushAccess.AVAILABLE
    val activeBrushHint = accessReason.takeIf { canUseTools && !brushEnabled }
    LaunchedEffect(activeBrushHint) {
        onBrushHintAvailabilityChanged(activeBrushHint)
    }
    val disabledTap: (() -> Unit)? = activeBrushHint?.let { hint ->
        { if (vm.state.value.snapshot == snapshot) onUnavailableBrushClick(hint) }
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp).testTag("editor-main-tools"),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        // editor-tab-* identifies the action, not its current position in the row.
        ScanTool(
            ScanIcon.AI,
            stringResource(R.string.editor_tool_ai),
            { vm.setPanel(EditorPanel.AI) },
            Modifier.weight(1f).testTag("editor-tab-3"),
            canUseTools
        )
        ScanTool(
            ScanIcon.CROP,
            stringResource(R.string.editor_crop),
            openCrop,
            Modifier.weight(1f).testTag("editor-tab-0"),
            canUseTools
        )
        val brushTitle = stringResource(R.string.brush_title)
        ScanTool(
            ScanIcon.ERASER, stringResource(R.string.brush_toolbar_label),
            { if (brushEnabled && vm.state.value.snapshot == snapshot) vm.openWorkspaceBrush() },
            Modifier.weight(1f).testTag("editor-tab-4").semantics {
                contentDescription = brushTitle
                if (unavailableReason != null) stateDescription = unavailableReason
            },
            enabled = brushEnabled,
            onDisabledClick = disabledTap
        )
        ScanTool(
            ScanIcon.ADJUST, stringResource(R.string.editor_adjust), { vm.setPanel(EditorPanel.ADJUST) },
            Modifier.weight(1f).testTag("editor-tab-1"), canUseTools
        )
        ScanTool(
            ScanIcon.PALETTE, stringResource(R.string.editor_filters), { vm.setPanel(EditorPanel.FILTER) },
            Modifier.weight(1f).testTag("editor-tab-2"), canUseTools
        )
    }
}
