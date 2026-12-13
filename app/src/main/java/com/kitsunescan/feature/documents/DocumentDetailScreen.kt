package com.kitsunescan.feature.documents

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.kitsunescan.R
import com.kitsunescan.core.data.DocumentRow
import com.kitsunescan.core.data.PageRow
import com.kitsunescan.core.data.ProcessingJobRow
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.output.Paper
import com.kitsunescan.feature.importing.StagedImport

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DocumentDetailScreen(
    source: ScanData,
    document: DocumentRow,
    pages: List<PageRow>,
    pageInfo: List<RenderSnapshot?>,
    gridState: LazyGridState,
    blocked: Boolean,
    interactionEnabled: Boolean,
    selecting: Boolean,
    active: Set<String>,
    selectableIds: List<String>,
    allSelected: Boolean,
    menuId: String?,
    snack: SnackbarHostState,
    pausedExternalRequests: List<StagedImport>,
    failedCount: Int,
    runningBatchJob: ProcessingJobRow?,
    recoverableCount: Int,
    hasRecoverableJobs: Boolean,
    hasRecoverableDrafts: Boolean,
    vm: DocumentsViewModel,
    onRetryExternal: (StagedImport) -> Unit,
    onOpenBatchJob: (String) -> Unit,
    onOpenRecovery: () -> Unit,
    onBack: () -> Unit,
    onExitSelection: () -> Unit,
    onUpdateSelection: (Collection<String>) -> Unit,
    onMenuIdChange: (String?) -> Unit,
    onRenameDocument: (DocumentRow) -> Unit,
    onDeleteDocument: (Set<String>) -> Unit,
    onOpenOriginalSize: () -> Unit,
    onOpenBatchSheet: (Set<String>) -> Unit,
    onSharePages: (Set<String>) -> Unit,
    onPrintPages: (Set<String>) -> Unit,
    onDeletePages: (Set<String>) -> Unit,
    onAddPages: () -> Unit,
    onToggleSelection: (String) -> Unit,
    onEditPage: (String) -> Unit
) {
    val effectiveBlocked = blocked || !interactionEnabled
    val canOutput = !effectiveBlocked && pages.isNotEmpty() && (!selecting || active.isNotEmpty())

    Scaffold(
        topBar = {
            if (selecting) {
                ScanTopBar(
                    title = {
                        Text(
                            pluralStringResource(R.plurals.selected_pages, active.size, active.size),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    navigationIcon = {
                        ScanIconButton(
                            ScanIcon.CLOSE,
                            stringResource(R.string.cancel),
                            onExitSelection,
                            Modifier.testTag("selection-close"),
                            !effectiveBlocked
                        )
                    },
                    actions = {
                        TextButton(
                            onClick = {
                                onUpdateSelection(if (allSelected) active - selectableIds.toSet() else active + selectableIds)
                            },
                            modifier = Modifier.testTag("selection-all"),
                            enabled = !effectiveBlocked && selectableIds.isNotEmpty()
                        ) {
                            Text(stringResource(if (allSelected) R.string.selection_clear_all else R.string.selection_select_all))
                        }
                    }
                )
            } else {
                ScanTopBar(
                    title = {
                        Text(document.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    navigationIcon = {
                        ScanIconButton(
                            ScanIcon.BACK,
                            stringResource(R.string.back),
                            onBack,
                            Modifier.testTag("document-back"),
                            !effectiveBlocked
                        )
                    },
                    actions = {
                        DocumentMenu(
                            blocked = effectiveBlocked,
                            open = menuId == document.id,
                            setOpen = { open -> onMenuIdChange(document.id.takeIf { open }) },
                            rename = { onRenameDocument(document) },
                            delete = { onDeleteDocument(setOf(document.id)) },
                            size = if (pages.isNotEmpty() && pageInfo.all { it != null }) onOpenOriginalSize else null
                        )
                    }
                )
            }
        },
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            BottomAppBar {
                ScanTool(
                    ScanIcon.AI,
                    stringResource(R.string.editor_tool_ai),
                    { onOpenBatchSheet(active) },
                    Modifier.weight(1f).testTag("document-ai"),
                    canOutput && runningBatchJob == null
                )
                ScanTool(
                    ScanIcon.SHARE,
                    stringResource(R.string.output_share),
                    { onSharePages(active) },
                    Modifier.weight(1f).testTag("document-share"),
                    canOutput
                )
                ScanTool(
                    ScanIcon.PRINT,
                    stringResource(R.string.output_print),
                    { onPrintPages(active) },
                    Modifier.weight(1f).testTag("document-print"),
                    canOutput
                )
                if (selecting) {
                    ScanTool(
                        ScanIcon.DELETE,
                        stringResource(R.string.delete),
                        { onDeletePages(active) },
                        Modifier.weight(1f).testTag("selection-delete"),
                        canOutput
                    )
                } else {
                    ScanTool(
                        ScanIcon.ADD,
                        stringResource(R.string.document_add_pages),
                        onAddPages,
                        Modifier.weight(1f).testTag("document-add"),
                        !effectiveBlocked,
                        emphasized = true,
                        compactLabel = stringResource(R.string.document_add_compact)
                    )
                }
            }
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = ScanSpacing.page)) {
            if (blocked) LinearProgressIndicator(Modifier.fillMaxWidth())
            pausedExternalRequests.firstOrNull()?.let { request ->
                TextButton(
                    onClick = { if (interactionEnabled) onRetryExternal(request) },
                    enabled = interactionEnabled,
                    modifier = Modifier.testTag("retry-external-import")
                ) {
                    Text(stringResource(R.string.external_import_retry_paused, pausedExternalRequests.size))
                }
            }
            if (failedCount > 0) {
                Text(
                    stringResource(R.string.failed_imports, failedCount),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(vertical = ScanSpacing.small)
                )
            }
            if (runningBatchJob != null && !selecting) {
                FilledTonalButton(
                    onClick = { if (interactionEnabled) onOpenBatchJob(runningBatchJob.id) },
                    enabled = interactionEnabled,
                    modifier = Modifier.fillMaxWidth().padding(bottom = ScanSpacing.small).testTag("batch-status-banner")
                ) {
                    Text(
                        stringResource(
                            R.string.batch_banner_running,
                            runningBatchJob.documentName,
                            runningBatchJob.completedItems + runningBatchJob.failedItems,
                            runningBatchJob.totalItems
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            val sizes = pageInfo.filterNotNull().map { it.geometry.physicalWidthMm to it.geometry.physicalHeightMm }.distinct()
            val count = stringResource(R.string.page_count, pages.size)
            val sizeText = when {
                pageInfo.any { it == null } -> null
                sizes.size > 1 -> stringResource(R.string.mixed_sizes)
                else -> sizes.singleOrNull()?.let { (w, h) -> if (w != null && h != null) paperLabel(w, h) else null }
            }
            Row(Modifier.fillMaxWidth().padding(vertical = ScanSpacing.small), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (sizeText == null) count else "$count · $sizeText",
                    Modifier.weight(1f).testTag("detail-summary"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (hasRecoverableDrafts || hasRecoverableJobs || document.draft) {
                    TextButton(
                        onClick = onOpenRecovery,
                        enabled = interactionEnabled && (hasRecoverableDrafts || hasRecoverableJobs),
                        modifier = Modifier.testTag("detail-recover")
                    ) {
                        Text(
                            if (hasRecoverableJobs) stringResource(R.string.recover_center_count, recoverableCount)
                            else stringResource(R.string.import_draft)
                        )
                    }
                }
            }
            PageList(
                data = source,
                document = document,
                pages = pages,
                info = pageInfo,
                blocked = blocked,
                selecting = selecting,
                active = active,
                vm = vm,
                toggle = onToggleSelection,
                gridState = gridState,
                interactionEnabled = interactionEnabled,
                edit = onEditPage
            )
        }
    }
}

private fun formatSize(value: Double) = java.text.DecimalFormat("0.##").format(value)

private fun paperLabel(width: Double, height: Double): String {
    val paper = Paper.entries.firstOrNull {
        (kotlin.math.abs(it.mm.width - width) < .05 && kotlin.math.abs(it.mm.height - height) < .05) ||
            (kotlin.math.abs(it.mm.height - width) < .05 && kotlin.math.abs(it.mm.width - height) < .05)
    }
    return paper?.name?.replace('_', ' ') ?: "${formatSize(width)} × ${formatSize(height)} mm"
}
