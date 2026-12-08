package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.data.hasEquivalentCropGeometry
import com.kitsunescan.core.designsystem.*
import kotlinx.coroutines.CancellationException

@Composable
internal fun GeometryScreen(snapshot: RenderSnapshot, vm: EditorViewModel,
    onClose: () -> Unit, onApply: (GeometryRow) -> Unit) {
    val original = snapshot.geometry
    val session = remember(original, snapshot.sourceWidth, snapshot.sourceHeight, snapshot.sourceGeometry) {
        GeometrySession(original, snapshot.sourceWidth, snapshot.sourceHeight, snapshot.sourceGeometry)
    }
    var panel by remember(original) { mutableStateOf<GeometryPanel?>(null) }
    var awaitingConfirmation by remember(original) { mutableStateOf<GeometryRow?>(null) }
    var resetMenu by remember(original) { mutableStateOf(false) }
    var restoreConfirmation by remember(original) { mutableStateOf(false) }
    val targetEdge = minOf(2560, maxOf(snapshot.sourceWidth, snapshot.sourceHeight))
    var preview by remember(snapshot) { mutableStateOf<Bitmap?>(null) }
    var previewFailed by remember(snapshot) { mutableStateOf(false) }
    LaunchedEffect(snapshot) {
        try {
            val start = SystemClock.elapsedRealtime()
            val bitmap = vm.prepareGeometryPreview(snapshot, targetEdge)
            // The Canvas can still hold a recorded reference to the previous bitmap.
            // Leave its reclamation to Android once neither the screen nor Canvas owns it.
            preview = bitmap
            Log.d("GeometryScreen", "S06 preview prepared: ${bitmap.width}×${bitmap.height}, ${SystemClock.elapsedRealtime() - start}ms")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("GeometryScreen", "Unable to prepare geometry preview", e)
            previewFailed = true
        }
    }
    val viewport = remember(session.base, session.angle) { session.preview() }
    val canApply = session.canApply && preview != null
    BackHandler {
        if (resetMenu) resetMenu = false else if (panel != null) panel = null else onClose()
    }
    awaitingConfirmation?.let { next ->
        ScanDialog(onDismissRequest = { awaitingConfirmation = null },
            title = { Text(stringResource(R.string.editor_geometry)) },
            text = { Text(stringResource(R.string.editor_geometry_invalidates_ai)) },
            confirmButton = {
                TextButton(onClick = { awaitingConfirmation = null; onApply(next) },
                    modifier = Modifier.testTag("geometry-confirm-invalidate")) {
                    Text(stringResource(R.string.editor_apply))
                }
            },
            dismissButton = {
                TextButton(onClick = { awaitingConfirmation = null }, modifier = Modifier.testTag("geometry-keep-editing")) { Text(stringResource(R.string.cancel)) }
            })
    }

    if (restoreConfirmation) {
        ScanDialog(onDismissRequest = { restoreConfirmation = false },
            title = { Text(stringResource(R.string.geometry_restore_source)) },
            text = { Text(stringResource(R.string.geometry_restore_correction_warning)) },
            confirmButton = { TextButton(onClick = {
                restoreConfirmation = false; session.restoreOriginalRange(true)
            }, modifier = Modifier.testTag("geometry-restore-confirm")) { Text(stringResource(R.string.editor_apply)) } },
            dismissButton = { TextButton(onClick = { restoreConfirmation = false }) { Text(stringResource(R.string.cancel)) } })
    }

    val canvasColor = LocalCanvasTone.current.color
    Scaffold(
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.exclude(
            WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)),
        topBar = {
            ScanTopBar(title = { Text(stringResource(R.string.editor_crop)) },
                navigationIcon = {
                    ScanIconButton(ScanIcon.CLOSE, stringResource(R.string.close), onClose, Modifier.testTag("geometry-cancel"))
                },
                actions = {
                    Box {
                        ScanIconButton(ScanIcon.UNDO, stringResource(R.string.editor_reset), { resetMenu = true },
                            Modifier.testTag("geometry-reset"))
                        DropdownMenu(expanded = resetMenu, onDismissRequest = { resetMenu = false }) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.geometry_undo_session)) },
                                onClick = { resetMenu = false; session.reset() },
                                modifier = Modifier.testTag("geometry-undo-session"))
                            DropdownMenuItem(text = { Text(stringResource(R.string.geometry_restore_source)) },
                                onClick = {
                                    resetMenu = false
                                    if (session.restoreNeedsConfirmation) restoreConfirmation = true
                                    else session.restoreOriginalRange()
                                }, modifier = Modifier.testTag("geometry-restore-source"))
                        }
                    }
                    ScanIconButton(ScanIcon.CHECK, stringResource(R.string.editor_apply), {
                        if (canApply) runCatching { session.result() }.getOrNull()?.let { next ->
                            if (next.hasEquivalentCropGeometry(original)) onClose()
                            else if (snapshot.restoration != null || snapshot.mask != null) awaitingConfirmation = next
                            else onApply(next)
                        }
                    }, Modifier.testTag("geometry-apply"), canApply)
                })
        }) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
            val panelHeightLimit = maxHeight * .56f
            Column(Modifier.fillMaxSize()) {
                if (session.fallbackToSource) {
                    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                        Text(stringResource(R.string.geometry_source_fallback), Modifier.fillMaxWidth().padding(ScanSpacing.small),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                Box(Modifier.weight(1f).fillMaxWidth().background(canvasColor),
                    contentAlignment = Alignment.Center) {
                    val bitmap = preview
                    if (bitmap != null) {
                        GeometryCanvas(bitmap, viewport, session, panel == GeometryPanel.STRAIGHTEN, canApply)
                    } else {
                        Surface {
                            Text(stringResource(if (previewFailed) R.string.preview_failed else R.string.editor_geometry_preview),
                                Modifier.padding(ScanSpacing.small))
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().background(canvasColor)
                    .animateContentSize(alignment = Alignment.BottomCenter)) {
                    panel?.let {
                        key(it) {
                            GeometryToolPanel(it, session, viewport.aspect, canApply, panelHeightLimit) { panel = null }
                        }
                    }
                }
                Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                    Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                        .padding(horizontal = 4.dp).testTag("geometry-tools")) {
                        for (tool in GeometryTool.entries) {
                            val expanded = tool.panel != null && panel == tool.panel
                            val active = tool == GeometryTool.PERSPECTIVE && session.perspective
                            val stateLabel = stringResource(when {
                                active -> R.string.geometry_mode_active
                                tool == GeometryTool.PERSPECTIVE -> R.string.geometry_mode_inactive
                                expanded -> R.string.geometry_panel_expanded
                                else -> R.string.geometry_panel_collapsed
                            })
                            var toolModifier = Modifier.weight(1f).testTag(tool.tag)
                                .semantics { stateDescription = stateLabel }
                            if (active) {
                                toolModifier = toolModifier.border(1.dp, MaterialTheme.colorScheme.primary,
                                    MaterialTheme.shapes.medium)
                            }
                            ScanTool(tool.icon, stringResource(tool.label), {
                                if (tool == GeometryTool.PERSPECTIVE) {
                                    if (session.canApply) {
                                        panel = null
                                        session.togglePerspective()
                                    }
                                } else panel = tool.panel.takeUnless { expanded }
                            }, toolModifier, selected = expanded || active,
                                enabled = preview != null && (tool != GeometryTool.PERSPECTIVE || canApply))
                        }
                    }
                }
            }
        }
    }
}
