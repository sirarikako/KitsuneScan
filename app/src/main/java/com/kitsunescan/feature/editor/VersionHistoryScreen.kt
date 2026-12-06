package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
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
import kotlinx.coroutines.launch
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
    vm: EditorViewModel,
    onClose: () -> Unit,
    onSwitchRevision: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val deleteFailedText = stringResource(R.string.history_delete_failed)
    var refreshNonce by remember(snapshot.revision.id) { mutableIntStateOf(0) }
    var entries by remember(snapshot.revision.id) { mutableStateOf<List<PageRevisionEntry>?>(null) }
    var inspecting by remember(snapshot.revision.id) { mutableStateOf<PageRevisionEntry?>(null) }
    var confirmingDelete by remember(snapshot.revision.id) { mutableStateOf<PageRevisionEntry?>(null) }

    LaunchedEffect(snapshot.revision.id, refreshNonce) {
        entries = runCatching { vm.loadRevisionHistory() }.getOrDefault(emptyList())
    }

    BackHandler { onClose() }

    val detailEntry = inspecting
    if (detailEntry != null) {
        val preview by produceState<Bitmap?>(null, detailEntry.snapshot.revision.id) {
            value = null
            try {
                value = vm.renderHistoryPreview(detailEntry.snapshot)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                value = null
            }
        }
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
                        val bmp = preview
                        if (bmp != null) {
                            Image(
                                bmp.asImageBitmap(),
                                contentDescription = stringResource(R.string.preview),
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Fit
                            )
                        } else {
                            CircularProgressIndicator(Modifier.size(28.dp))
                        }
                    }
                    Text(
                        revisionMethodLabel(detailEntry.snapshot),
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        "${formatRevisionTime(detailEntry.snapshot.revision.createdAt)} · " +
                            "${detailEntry.snapshot.geometry.width} × ${detailEntry.snapshot.geometry.height}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!detailEntry.geometryCompatible) {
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
                if (!detailEntry.isCurrentWorking) {
                    Button(
                        onClick = {
                            val targetId = detailEntry.snapshot.revision.id
                            inspecting = null
                            onSwitchRevision(targetId)
                        },
                        modifier = Modifier.testTag("history-switch-confirm")
                    ) {
                        Text(stringResource(R.string.history_switch_action))
                    }
                } else {
                    TextButton(onClick = { inspecting = null }) {
                        Text(stringResource(R.string.close))
                    }
                }
            },
            dismissButton = if (!detailEntry.isCurrentWorking) {
                {
                    TextButton(onClick = { inspecting = null }) {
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
                TextButton(
                    onClick = {
                        val id = deleteTarget.snapshot.revision.id
                        confirmingDelete = null
                        scope.launch {
                            val deleted = vm.deleteHistoricalRevision(id)
                            if (deleted) {
                                refreshNonce++
                            } else {
                                snackbarHostState.showSnackbar(deleteFailedText)
                            }
                        }
                    },
                    modifier = Modifier.testTag("history-delete-confirm")
                ) {
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingDelete = null }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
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
            }
            items(loaded, key = { it.snapshot.revision.id }) { entry ->
                val revId = entry.snapshot.revision.id
                val thumb by produceState<Bitmap?>(null, revId) {
                    value = null
                    try {
                        value = vm.renderHistoryThumbnail(entry.snapshot)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        value = null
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
                        .clickable { inspecting = entry }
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
                            thumb?.let {
                                Image(
                                    it.asImageBitmap(),
                                    contentDescription = stringResource(R.string.preview),
                                    modifier = Modifier.fillMaxSize(),
                                    contentScale = ContentScale.Fit
                                )
                            }
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                revisionMethodLabel(entry.snapshot),
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "${formatRevisionTime(entry.snapshot.revision.createdAt)} · " +
                                    "${entry.snapshot.geometry.width} × ${entry.snapshot.geometry.height}",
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
                            if (!entry.geometryCompatible) {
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
