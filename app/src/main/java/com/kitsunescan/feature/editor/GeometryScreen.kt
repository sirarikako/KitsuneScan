package com.kitsunescan.feature.editor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import com.kitsunescan.R
import com.kitsunescan.core.data.GeometryRow
import com.kitsunescan.core.data.hasEquivalentCropGeometry
import com.kitsunescan.core.designsystem.*

@Composable
internal fun GeometryScreen(
    edit: GeometryEdit,
    busy: Boolean,
    snackbar: SnackbarHostState,
    onClose: () -> Unit,
    host: @Composable (WorkspaceSlots) -> Unit,
    visualIdentity: PreviewIdentity?,
    onApply: (GeometryRow, Rect?) -> Unit
) {
    val snapshot = edit.snapshot
    val original = snapshot.geometry
    val session = edit.session
    var panel by remember(session) { mutableStateOf<GeometryPanel?>(null) }
    var awaitingConfirmation by remember(session) { mutableStateOf<GeometryRow?>(null) }
    var restoreConfirmation by remember(session) { mutableStateOf(false) }
    var selectionInRoot by remember(session) { mutableStateOf<Rect?>(null) }
    val viewport = remember(session.base, session.angle) { session.preview() }
    BackHandler {
        if (!busy) {
            if (panel != null) panel = null else onClose()
        }
    }
    awaitingConfirmation?.let { next ->
        ScanDialog(onDismissRequest = { awaitingConfirmation = null },
            title = { Text(stringResource(R.string.editor_geometry)) },
            text = { Text(stringResource(R.string.editor_geometry_invalidates_ai)) },
            confirmButton = {
                ScanDialogAction(ScanDialogActionRole.Destructive, onClick = { awaitingConfirmation = null; onApply(next, selectionInRoot) },
                    modifier = Modifier.testTag("geometry-confirm-invalidate")) {
                    Text(stringResource(R.string.editor_apply))
                }
            },
            dismissButton = {
                ScanDialogAction(ScanDialogActionRole.Secondary, onClick = { awaitingConfirmation = null }, modifier = Modifier.testTag("geometry-keep-editing")) { Text(stringResource(R.string.cancel)) }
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
            val canApply = session.canApply && interactive
            ScanTopBar(title = { Text(stringResource(R.string.editor_crop), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    ScanIconButton(ScanIcon.CLOSE, stringResource(R.string.close), onClose,
                        Modifier.testTag("geometry-cancel"), enabled = interactive)
                },
                actions = {
                    ScanIconButton(ScanIcon.UNDO, stringResource(R.string.action_undo), session::undo,
                        Modifier.testTag("geometry-undo"), enabled = interactive && session.canUndo)
                    ScanIconButton(ScanIcon.REDO, stringResource(R.string.action_redo), session::redo,
                        Modifier.testTag("geometry-redo"), enabled = interactive && session.canRedo)
                    ScanIconButton(ScanIcon.RESTORE_RANGE, stringResource(R.string.geometry_restore_source), {
                        if (session.restoreNeedsConfirmation) restoreConfirmation = true
                        else session.restoreOriginalRange()
                    }, Modifier.testTag("geometry-restore-source"),
                        enabled = interactive && !session.isEditingGesture)
                    ScanIconButton(ScanIcon.CHECK, stringResource(R.string.editor_apply), {
                        if (canApply) runCatching { session.result() }.getOrNull()?.let { next ->
                            if (next.hasEquivalentCropGeometry(original)) onClose()
                            else if (snapshot.restoration != null || snapshot.mask != null) awaitingConfirmation = next
                            else onApply(next, selectionInRoot)
                        }
                    }, Modifier.testTag("geometry-apply"), canApply && !session.isEditingGesture)
                })
        },
        canvas = { visit ->
            GeometryCanvas(edit.preview, viewport, session, panel == GeometryPanel.STRAIGHTEN,
                session.canApply, visit.interactive && !busy, { selectionInRoot = it })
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
        snackbar = snackbar,
        identity = visualIdentity
    ))
}
