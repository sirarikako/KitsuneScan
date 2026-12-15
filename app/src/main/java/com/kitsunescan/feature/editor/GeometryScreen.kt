package com.kitsunescan.feature.editor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.data.GeometryRow
import com.kitsunescan.core.data.hasEquivalentCropGeometry
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.renderer.Adjustment

@Composable
internal fun GeometryScreen(
    edit: GeometryEdit,
    busy: Boolean,
    exitFailed: Boolean,
    resume: () -> Unit,
    onClose: () -> Unit,
    host: EditorWorkspaceHost,
    visualIdentity: PreviewIdentity?,
    onApply: (GeometryRow) -> Unit
) {
    val snapshot = edit.snapshot
    val original = snapshot.geometry
    val session = edit.session
    var panel by remember(session) { mutableStateOf<GeometryPanel?>(null) }
    var awaitingConfirmation by remember(session) { mutableStateOf<GeometryRow?>(null) }
    var restoreConfirmation by remember(session) { mutableStateOf(false) }
    val viewport = remember(session.base, session.angle) { session.preview() }
    var invalid by remember(session) { mutableStateOf(false) }
    fun finish() {
        if (busy) return
        session.finishGesture()
        val next = if (session.canApply) runCatching { session.result() }.getOrNull() else null
        when {
            next == null -> invalid = true
            next.hasEquivalentCropGeometry(original) -> onClose()
            snapshot.restoration != null || snapshot.mask != null ||
                Adjustment.parse(snapshot.adjustment?.parametersJson) != Adjustment() -> awaitingConfirmation = next
            else -> onApply(next)
        }
    }
    BackHandler {
        if (!busy && panel != null) panel = null else finish()
    }
    if (invalid) ToolExitDialog(R.string.crop_invalid, onClose, { invalid = false },
        discardLabel = R.string.crop_discard)
    if (exitFailed) ToolExitDialog(R.string.tool_write_failed, onClose, resume,
        { onApply(session.result()) }, R.string.crop_discard)
    awaitingConfirmation?.let { next ->
        ScanDialog(onDismissRequest = { awaitingConfirmation = null },
            title = { Text(stringResource(R.string.editor_geometry)) },
            text = { Text(stringResource(R.string.editor_geometry_invalidates_ai)) },
            confirmButton = {
                ScanDialogActionRow {
                    ScanDialogAction(ScanDialogActionRole.Destructive, onClose, Modifier.testTag("geometry-discard")) {
                        Text(stringResource(R.string.crop_discard))
                    }
                    ScanDialogAction(ScanDialogActionRole.Secondary, { awaitingConfirmation = null },
                        Modifier.testTag("geometry-keep-editing")) { Text(stringResource(R.string.editor_continue)) }
                    ScanDialogAction(ScanDialogActionRole.Primary, { awaitingConfirmation = null; onApply(next) },
                        Modifier.testTag("geometry-confirm-invalidate")) { Text(stringResource(R.string.crop_apply_return)) }
                }
            })
    }

    if (restoreConfirmation) {
        ScanDialog(onDismissRequest = { restoreConfirmation = false },
            title = { Text(stringResource(R.string.geometry_restore_source)) },
            text = { Text(stringResource(R.string.geometry_restore_correction_warning)) },
            confirmButton = { ScanDialogAction(ScanDialogActionRole.Destructive, onClick = {
                restoreConfirmation = false; session.restoreOriginalRange(true)
            }, modifier = Modifier.testTag("geometry-restore-confirm")) { Text(stringResource(R.string.editor_apply)) } },
            dismissButton = { ScanDialogAction(ScanDialogActionRole.Secondary, onClick = { restoreConfirmation = false }) { Text(stringResource(R.string.cancel)) } })
    }

    host(WorkspaceSlots(
        mode = WorkspaceVisualMode.CROP,
        top = { visualReady ->
            val interactive = visualReady && !busy
            WorkspaceTopBar(R.string.editor_crop, "geometry", interactive, ::finish,
                session.canUndo, session.canRedo, session::undo, session::redo,
                beforeUndo = {
                    ScanIconButton(ScanIcon.RESTORE_RANGE, stringResource(R.string.geometry_restore_source), {
                        if (session.restoreNeedsConfirmation) restoreConfirmation = true
                        else session.restoreOriginalRange()
                    }, Modifier.testTag("geometry-restore-source"),
                        enabled = interactive && !session.isEditingGesture)
                })
        },
        canvas = { visit ->
            GeometryCanvas(edit, viewport, panel == GeometryPanel.STRAIGHTEN,
                session.canApply, visit.interactive && !busy)
            if (busy) CircularProgressIndicator(Modifier.align(Alignment.Center))
        },
        bottom = { visualReady ->
            val interactive = visualReady && !busy
            val canApply = session.canApply && interactive
            val panelHeightLimit = minOf(maxHeight * .56f, (maxHeight - 144.dp - 72.dp).coerceAtLeast(48.dp))
            Column {
                WorkspaceTools(panel) { displayed, panelInteractive ->
                    displayed?.let {
                        GeometryToolPanel(it, session, viewport.aspect, canApply && panelInteractive,
                            panelHeightLimit) { panel = null }
                    }
                }
                Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                    Row(Modifier.fillMaxWidth()
                        .padding(horizontal = 4.dp).testTag("geometry-tools")) {
                        for (tool in GeometryTool.entries) {
                            val expanded = panel == tool.panel
                            val stateLabel = stringResource(if (expanded) R.string.geometry_panel_expanded
                                else R.string.geometry_panel_collapsed)
                            val toolModifier = Modifier.weight(1f).testTag(tool.tag)
                                .semantics { stateDescription = stateLabel }
                            ScanTool(tool.icon, stringResource(tool.label), {
                                panel = tool.panel.takeUnless { expanded }
                            }, toolModifier, selected = expanded, enabled = interactive)
                        }
                    }
                }
            }
        },
        identity = visualIdentity
    ))
}
