package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.data.PageRevisionEntry
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.renderer.Adjustment
import com.kitsunescan.engine.renderer.MaskRegions
import com.kitsunescan.engine.renderer.PageFilter
import kotlinx.coroutines.CancellationException
import java.text.DateFormat
import java.util.Date

/**
 * S14 Page Version History:
 * Lists all retained edit revisions with thumbnail, timestamp, processing method, current marker,
 * and explicit geometry-incompatibility warnings. Switching restores a complete immutable snapshot.
 */
@Composable
internal fun VersionHistoryScreen(
    snapshot: RenderSnapshot,
    busy: Boolean,
    historyGeneration: Long,
    snackbarHostState: SnackbarHostState,
    vm: EditorViewModel,
    onClose: () -> Unit,
    onSwitchRevision: (String) -> Unit
) {
    var refreshNonce by remember(snapshot.revision.id) { mutableIntStateOf(0) }
    var entries by remember(snapshot.revision.id, historyGeneration) { mutableStateOf<List<PageRevisionEntry>?>(null) }
    var loadFailed by remember(snapshot.revision.id) { mutableStateOf(false) }
    var inspecting by remember(snapshot.revision.id) { mutableStateOf<PageRevisionEntry?>(null) }
    var confirmingDelete by remember(snapshot.revision.id) { mutableStateOf<PageRevisionEntry?>(null) }

    LaunchedEffect(snapshot.revision.id, historyGeneration, refreshNonce) {
        loadFailed = false
        try {
            entries = vm.loadRevisionHistory()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            loadFailed = true
            entries = emptyList()
        }
    }


    val detailEntry = inspecting
    if (detailEntry != null) {
        val detailSnapshot = detailEntry.snapshot
        val previewState by produceState<HistoryPreviewState>(
            if (detailSnapshot == null) HistoryPreviewState.Unavailable else HistoryPreviewState.Loading,
            detailEntry.revision.id,
            detailSnapshot != null
        ) {
            if (detailSnapshot == null) {
                value = HistoryPreviewState.Unavailable
            } else {
                value = HistoryPreviewState.Loading
                value = try {
                    HistoryPreviewState.Ready(vm.renderHistoryPreview(detailSnapshot))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Refresh list so any newly detected broken asset is reflected immediately upon closing.
                    refreshNonce++
                    HistoryPreviewState.Failed
                }
            }
        }
        val canSwitch = detailSnapshot != null && !detailEntry.isCurrentWorking
        ScanDialog(
            onDismissRequest = { inspecting = null },
            title = { Text(stringResource(R.string.history_detail_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(220.dp)
                            .background(LocalCanvasTone.current.color, MaterialTheme.shapes.small)
                            .padding(ScanSpacing.small),
                        contentAlignment = Alignment.Center
                    ) {
                        when (val state = previewState) {
                            HistoryPreviewState.Unavailable,
                            HistoryPreviewState.Failed -> ScanGlyph(
                                ScanIcon.INFO,
                                description = stringResource(
                                    if (state is HistoryPreviewState.Failed) R.string.history_preview_failed
                                    else R.string.history_unavailable_title
                                ),
                                tint = MaterialTheme.colorScheme.error
                            )
                            is HistoryPreviewState.Ready -> Image(
                                state.bitmap.asImageBitmap(),
                                contentDescription = stringResource(R.string.preview),
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Fit
                            )
                            HistoryPreviewState.Loading -> CircularProgressIndicator(Modifier.size(28.dp))
                        }
                    }
                    Text(
                        if (detailSnapshot != null) {
                            revisionMethodLabel(detailSnapshot)
                        } else {
                            stringResource(R.string.history_unavailable_title)
                        },
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        buildString {
                            append(formatRevisionTime(detailEntry.revision.createdAt))
                            detailEntry.geometry?.let { g ->
                                append(" · ${g.width} × ${g.height}")
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!detailEntry.isAvailable) {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth().testTag("history-unavailable-detail")
                        ) {
                            Text(
                                stringResource(R.string.history_unavailable_detail),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(ScanSpacing.small)
                            )
                        }
                    } else if (previewState is HistoryPreviewState.Failed) {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth().testTag("history-preview-failed")
                        ) {
                            Text(
                                stringResource(R.string.history_preview_failed_detail),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(ScanSpacing.small)
                            )
                        }
                    } else if (!detailEntry.geometryCompatible) {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth().testTag("history-incompatible-warning")
                        ) {
                            Text(
                                stringResource(R.string.history_incompatible_detail),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(ScanSpacing.small)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                if (canSwitch) {
                    ScanDialogAction(ScanDialogActionRole.Primary,
                        onClick = {
                            val targetId = detailEntry.revision.id
                            inspecting = null
                            onSwitchRevision(targetId)
                        },
                        enabled = !busy && previewState is HistoryPreviewState.Ready,
                        modifier = Modifier.testTag("history-switch-confirm")
                    ) {
                        Text(stringResource(R.string.history_switch_action))
                    }
                } else {
                    ScanDialogAction(ScanDialogActionRole.Neutral,
                        onClick = { inspecting = null },
                        modifier = Modifier.testTag("history-detail-close")
                    ) {
                        Text(stringResource(R.string.close))
                    }
                }
            },
            dismissButton = if (canSwitch) {
                {
                    ScanDialogAction(ScanDialogActionRole.Neutral,
                        onClick = { inspecting = null },
                        modifier = Modifier.testTag("history-detail-close")
                    ) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            } else {
                null
            }
        )
    }

    val deleteTarget = confirmingDelete
    if (deleteTarget != null) {
        ScanDialog(
            onDismissRequest = { confirmingDelete = null },
            title = { Text(stringResource(R.string.history_delete_title)) },
            text = { Text(stringResource(R.string.history_delete_message)) },
            confirmButton = {
                ScanDialogAction(ScanDialogActionRole.Destructive,
                    onClick = {
                        val id = deleteTarget.revision.id
                        confirmingDelete = null
                        vm.deleteHistoricalRevision(id, historyGeneration)
                    },
                    enabled = !busy,
                    modifier = Modifier.testTag("history-delete-confirm")
                ) {
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = {
                ScanDialogAction(ScanDialogActionRole.Secondary, onClick = { confirmingDelete = null }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    Scaffold(
        snackbarHost = { EditorSnackbarHost(snackbarHostState) },
        topBar = {
            ScanTopBar(
                title = { Text(stringResource(R.string.history_title), maxLines = 1) },
                navigationIcon = {
                    ScanIconButton(
                        ScanIcon.BACK,
                        stringResource(R.string.back),
                        onClose,
                        Modifier.testTag("history-back")
                    )
                }
            )
        }
    ) { padding ->
        val loaded = entries
        if (loaded == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }
        if (loadFailed) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(ScanSpacing.small),
                    modifier = Modifier.padding(ScanSpacing.page)
                ) {
                    Text(
                        stringResource(R.string.history_load_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                    TextButton(onClick = { entries = null; refreshNonce++ }) {
                        Text(stringResource(R.string.retry))
                    }
                }
            }
            return@Scaffold
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .testTag("history-list"),
            contentPadding = PaddingValues(ScanSpacing.page),
            verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)
        ) {
            if (loaded.size <= 1) {
                item(key = "empty-notice") {
                    OutlinedCard(modifier = Modifier.fillMaxWidth().testTag("history-empty-notice")) {
                        Text(
                            stringResource(R.string.history_empty_notice),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(ScanSpacing.page)
                        )
                    }
                }
            } else {
                item(key = "retention-notice") {
                    Text(
                        stringResource(R.string.history_retention_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            items(loaded, key = { it.revision.id }) { entry ->
                val revId = entry.revision.id
                val entrySnapshot = entry.snapshot
                val thumb by produceState<Bitmap?>(null, revId, entrySnapshot != null) {
                    value = null
                    if (entrySnapshot != null) {
                        try {
                            value = vm.renderHistoryThumbnail(entrySnapshot)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            value = null
                        }
                    }
                }
                val cardColors = if (entry.isCurrentWorking) {
                    CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                } else {
                    CardDefaults.cardColors()
                }
                Card(
                    colors = cardColors,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !busy) { inspecting = entry }
                        .testTag("history-item-$revId")
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(ScanSpacing.grid),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(ScanSpacing.grid)
                    ) {
                        Box(
                            Modifier
                                .size(width = 52.dp, height = 68.dp)
                                .background(LocalCanvasTone.current.color, MaterialTheme.shapes.extraSmall),
                            contentAlignment = Alignment.Center
                        ) {
                            if (entrySnapshot == null) {
                                ScanGlyph(
                                    ScanIcon.INFO,
                                    description = stringResource(R.string.history_unavailable_title),
                                    tint = MaterialTheme.colorScheme.error
                                )
                            } else {
                                thumb?.let {
                                    Image(
                                        it.asImageBitmap(),
                                        contentDescription = stringResource(R.string.preview),
                                        modifier = Modifier.fillMaxSize(),
                                        contentScale = ContentScale.Fit
                                    )
                                }
                            }
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                if (entrySnapshot != null) {
                                    revisionMethodLabel(entrySnapshot)
                                } else {
                                    stringResource(R.string.history_unavailable_title)
                                },
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                buildString {
                                    append(formatRevisionTime(entry.revision.createdAt))
                                    entry.geometry?.let { g ->
                                        append(" · ${g.width} × ${g.height}")
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (entry.isCurrentWorking) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                            if (entry.isCurrentWorking) {
                                Text(
                                    stringResource(R.string.history_current_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            } else if (entry.isCommittedHead) {
                                Text(
                                    stringResource(R.string.history_official_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                            if (!entry.isAvailable) {
                                Text(
                                    stringResource(R.string.history_unavailable_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.testTag("history-unavailable-$revId")
                                )
                            } else if (!entry.geometryCompatible) {
                                Text(
                                    stringResource(R.string.history_incompatible_geometry),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.testTag("history-incompatible-$revId")
                                )
                            }
                        }
                        if (entry.canDelete) {
                            ScanIconButton(
                                icon = ScanIcon.DELETE,
                                description = stringResource(R.string.delete),
                                enabled = !busy,
                                onClick = { confirmingDelete = entry },
                                modifier = Modifier.testTag("history-delete-$revId")
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun revisionMethodLabel(snapshot: RenderSnapshot): String {
    val restoration = snapshot.restoration
    val maskCount = remember(snapshot.mask?.id, snapshot.mask?.regionsJson) {
        runCatching { MaskRegions.parse(snapshot.mask?.regionsJson).size }.getOrDefault(0)
    }
    val base = when {
        restoration != null && restoration.actualBackend == "MOCK" ->
            stringResource(R.string.history_kind_mock)
        restoration != null ->
            stringResource(R.string.history_kind_ai, restoration.actualBackend)
        else -> {
            val adj = runCatching { Adjustment.parse(snapshot.adjustment?.parametersJson) }.getOrDefault(Adjustment())
            if (adj != Adjustment() && adj.filter != PageFilter.ORIGINAL || adj.brightness != 0 || adj.contrast != 0 || adj.sharpen != 0) {
                stringResource(R.string.history_kind_adjusted)
            } else {
                stringResource(R.string.history_kind_original)
            }
        }
    }
    return if (maskCount > 0) base + stringResource(R.string.history_mask_suffix, maskCount) else base
}

private fun formatRevisionTime(timestamp: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(timestamp))

private sealed interface HistoryPreviewState {
    data object Unavailable : HistoryPreviewState
    data object Loading : HistoryPreviewState
    data class Ready(val bitmap: Bitmap) : HistoryPreviewState
    data object Failed : HistoryPreviewState
}
