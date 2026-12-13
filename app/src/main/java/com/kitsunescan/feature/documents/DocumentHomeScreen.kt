package com.kitsunescan.feature.documents

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.R
import com.kitsunescan.core.data.DocumentRow
import com.kitsunescan.core.data.ProcessingJobRow
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.feature.importing.StagedImport
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DocumentHomeScreen(
    source: ScanData,
    visibleDocuments: List<DocumentRow>,
    sortedDocuments: List<DocumentRow>,
    grid: Boolean,
    sortName: Boolean,
    gridState: LazyGridState,
    listState: LazyListState,
    coverRegistry: DocumentCoverRegistry = remember { DocumentCoverRegistry() },
    blocked: Boolean,
    interactionEnabled: Boolean,
    selecting: Boolean,
    active: Set<String>,
    selectableIds: List<String>,
    allSelected: Boolean,
    homeControls: HomeSelectionMotion,
    searchOpen: Boolean,
    search: String,
    sortOpen: Boolean,
    menuId: String?,
    snack: SnackbarHostState,
    pausedExternalRequests: List<StagedImport>,
    failedCount: Int,
    runningBatchJob: ProcessingJobRow?,
    recoverableCount: Int,
    hasRecoverableJobs: Boolean,
    onRetryExternal: (StagedImport) -> Unit,
    onOpenBatchJob: (String) -> Unit,
    onOpenRecovery: () -> Unit,
    onExitSelection: () -> Unit,
    onUpdateSelection: (Collection<String>) -> Unit,
    onSearchOpenChange: (Boolean) -> Unit,
    onSearchChange: (String) -> Unit,
    onSortOpenChange: (Boolean) -> Unit,
    onSortByNameChange: (Boolean) -> Unit,
    onToggleGrid: () -> Unit,
    onOpenSettings: () -> Unit,
    onMenuIdChange: (String?) -> Unit,
    onSelectDocument: (String) -> Unit,
    onToggleSelection: (String) -> Unit,
    onRenameDocument: (DocumentRow) -> Unit,
    onShareDocuments: (List<String>) -> Unit,
    onDeleteDocuments: (Set<String>) -> Unit,
    onOpenAddSources: () -> Unit,
    onStartPrimaryScan: () -> Unit
) {
    val focusManager = LocalFocusManager.current
    val searchFocus = remember { FocusRequester() }
    val effectiveBlocked = blocked || !interactionEnabled

    LaunchedEffect(searchOpen, selecting, interactionEnabled) {
        if (interactionEnabled && searchOpen && !selecting) searchFocus.requestFocus()
    }

    Scaffold(
        topBar = {
            when {
                selecting -> ScanTopBar(
                    title = {
                        Text(
                            pluralStringResource(R.plurals.selected_documents, active.size, active.size),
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
                searchOpen -> SearchBar(
                    inputField = {
                        SearchBarDefaults.InputField(
                            query = search,
                            onQueryChange = onSearchChange,
                            onSearch = { focusManager.clearFocus() },
                            expanded = false,
                            onExpandedChange = {},
                            placeholder = { Text(stringResource(R.string.search)) },
                            leadingIcon = {
                                ScanIconButton(
                                    ScanIcon.BACK,
                                    stringResource(R.string.back),
                                    { onSearchOpenChange(false); onSearchChange("") },
                                    Modifier.testTag("search-close"),
                                    interactionEnabled
                                )
                            },
                            trailingIcon = {
                                if (search.isNotEmpty()) {
                                    ScanIconButton(
                                        ScanIcon.CLOSE,
                                        stringResource(R.string.clear_search),
                                        { onSearchChange("") },
                                        enabled = interactionEnabled
                                    )
                                }
                            },
                            modifier = Modifier.focusRequester(searchFocus).testTag("document-search-input")
                        )
                    },
                    expanded = false,
                    onExpandedChange = {},
                    modifier = Modifier.statusBarsPadding().fillMaxWidth().padding(horizontal = ScanSpacing.page)
                ) {}
                else -> ScanTopBar(
                    title = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)
                        ) {
                            Box(
                                Modifier.size(36.dp).testTag("home-brand-icon"),
                                contentAlignment = Alignment.Center
                            ) {
                                Image(
                                    painter = painterResource(R.drawable.ic_home_brand_foreground),
                                    contentDescription = null,
                                    modifier = Modifier.requiredSize(67.2.dp)
                                )
                            }
                            Text(stringResource(R.string.app_name), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    actions = {
                        ScanIconButton(
                            ScanIcon.SEARCH,
                            stringResource(R.string.search),
                            { onSearchOpenChange(true) },
                            Modifier.testTag("search-open"),
                            !effectiveBlocked
                        )
                        ScanIconButton(
                            ScanIcon.SETTINGS,
                            stringResource(R.string.settings),
                            onOpenSettings,
                            Modifier.testTag("settings-open"),
                            !effectiveBlocked
                        )
                    }
                )
            }
        },
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            val toolbarProgress = homeControls.value.coerceAtLeast(0f)
            Box(
                Modifier.fillMaxWidth().windowInsetsPadding(
                    BottomAppBarDefaults.windowInsets.only(WindowInsetsSides.Bottom)
                )
            ) {
                if (toolbarProgress > 0f) {
                    BottomAppBar(
                        modifier = Modifier.testTag("home-selection-toolbar").clipToBounds().layout { measurable, constraints ->
                            val bar = measurable.measure(constraints)
                            val height = (bar.height * toolbarProgress).roundToInt()
                            layout(bar.width, height) { bar.placeRelative(0, 0) }
                        },
                        windowInsets = BottomAppBarDefaults.windowInsets.only(WindowInsetsSides.Horizontal)
                    ) {
                        ScanTool(
                            ScanIcon.SHARE,
                            stringResource(R.string.output_share),
                            { onShareDocuments(sortedDocuments.filter { it.id in active }.map { it.id }) },
                            Modifier.weight(1f).testTag("home-selection-share"),
                            selecting && active.isNotEmpty() && !effectiveBlocked
                        )
                        ScanTool(
                            ScanIcon.DELETE,
                            stringResource(R.string.delete),
                            { onDeleteDocuments(active) },
                            Modifier.weight(1f).testTag("selection-delete"),
                            selecting && active.isNotEmpty() && !effectiveBlocked
                        )
                    }
                }
            }
        },
        floatingActionButton = {
            val fabProgress = -homeControls.value
            if (!blocked && fabProgress > 0f) {
                Row(
                    modifier = Modifier.graphicsLayer {
                        alpha = fabProgress
                        scaleX = fabProgress
                        scaleY = fabProgress
                    }.testTag("home-fabs"),
                    horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SmallFloatingActionButton(
                        onClick = { if (interactionEnabled && !selecting) onOpenAddSources() },
                        modifier = Modifier.minimumInteractiveComponentSize().testTag("import-sources")
                    ) {
                        ScanGlyph(ScanIcon.IMAGES, stringResource(R.string.import_sources))
                    }
                    ExtendedFloatingActionButton(
                        onClick = { if (interactionEnabled && !selecting) onStartPrimaryScan() },
                        text = { Text(stringResource(R.string.scan)) },
                        icon = { ScanGlyph(ScanIcon.SCAN) }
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
            com.kitsunescan.feature.batch.BatchStatusBanner(
                runningBatchJob = runningBatchJob,
                visible = !selecting,
                interactionEnabled = interactionEnabled,
                onOpenBatchJob = onOpenBatchJob
            )
            if (recoverableCount > 0 && !selecting) {
                FilledTonalButton(
                    onClick = onOpenRecovery,
                    enabled = !effectiveBlocked,
                    modifier = Modifier.fillMaxWidth().testTag("recover-drafts")
                ) {
                    Text(
                        if (hasRecoverableJobs) {
                            stringResource(R.string.recover_center_count, recoverableCount)
                        } else {
                            stringResource(R.string.recover_drafts_count, recoverableCount)
                        }
                    )
                }
            }
            Row(Modifier.fillMaxWidth().heightIn(min = ScanSpacing.touch), horizontalArrangement = Arrangement.End) {
                if (!selecting) {
                    Box {
                        ScanIconButton(
                            ScanIcon.SORT,
                            stringResource(R.string.sort_documents),
                            { onSortOpenChange(true) },
                            Modifier.testTag("sort-open"),
                            interactionEnabled
                        )
                        DropdownMenu(expanded = sortOpen, onDismissRequest = { onSortOpenChange(false) }) {
                            listOf(false to R.string.sort_recent, true to R.string.sort_name).forEach { (byName, label) ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(label)) },
                                    onClick = {
                                        onSortByNameChange(byName)
                                        onSortOpenChange(false)
                                    },
                                    leadingIcon = { if (sortName == byName) ScanGlyph(ScanIcon.CHECK) }
                                )
                            }
                        }
                    }
                    ScanIconButton(
                        if (grid) ScanIcon.LIST else ScanIcon.GRID,
                        stringResource(if (grid) R.string.list_view else R.string.grid_view),
                        onToggleGrid,
                        Modifier.testTag("layout-toggle"),
                        interactionEnabled
                    )
                }
            }
            val navigation = BottomAppBarDefaults.windowInsets.asPaddingValues()
            val contentPadding = remember(padding, navigation) {
                // Read Scaffold's measured inset during lazy layout. The bar takes over
                // the FAB space only as it rises, including when motion reverses.
                object : PaddingValues by PaddingValues(0.dp) {
                    override fun calculateBottomPadding(): Dp {
                        val bar = padding.calculateBottomPadding() - navigation.calculateBottomPadding()
                        return (96.dp - bar.coerceAtLeast(0.dp)).coerceAtLeast(ScanSpacing.page)
                    }
                }
            }
            DocumentList(
                data = source,
                documents = visibleDocuments,
                blocked = effectiveBlocked,
                search = search,
                grid = grid,
                gridState = gridState,
                listState = listState,
                coverRegistry = coverRegistry,
                contentPadding = contentPadding,
                selecting = selecting,
                active = active,
                menuId = menuId,
                setMenu = onMenuIdChange,
                select = { if (selecting) onToggleSelection(it) else onSelectDocument(it) },
                toggle = onToggleSelection,
                rename = onRenameDocument,
                share = { onShareDocuments(listOf(it.id)) },
                delete = { onDeleteDocuments(setOf(it.id)) }
            )
        }
    }
}

@Composable
internal fun DocumentMenu(
    blocked: Boolean,
    open: Boolean,
    setOpen: (Boolean) -> Unit,
    rename: () -> Unit,
    delete: () -> Unit,
    size: (() -> Unit)? = null,
    share: (() -> Unit)? = null,
    shareEnabled: Boolean = true,
    modifier: Modifier = Modifier
) {
    Box {
        ScanIconButton(ScanIcon.MORE, stringResource(R.string.more_actions), { setOpen(true) }, modifier, !blocked)
        DropdownMenu(expanded = open, onDismissRequest = { setOpen(false) }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.rename)) }, onClick = { setOpen(false); rename() })
            if (share != null) DropdownMenuItem(
                text = { Text(stringResource(R.string.output_share)) },
                onClick = { setOpen(false); share() },
                enabled = shareEnabled,
                modifier = Modifier.testTag("card-share")
            )
            if (size != null) DropdownMenuItem(
                text = { Text(stringResource(R.string.output_original_size)) },
                onClick = { setOpen(false); size() }
            )
            DropdownMenuItem(text = { Text(stringResource(R.string.delete)) }, onClick = { setOpen(false); delete() })
        }
    }
}

@Composable
private fun DocumentList(
    data: ScanData,
    documents: List<DocumentRow>,
    blocked: Boolean,
    search: String,
    grid: Boolean,
    gridState: LazyGridState,
    listState: LazyListState,
    coverRegistry: DocumentCoverRegistry,
    contentPadding: PaddingValues,
    selecting: Boolean,
    active: Set<String>,
    menuId: String?,
    setMenu: (String?) -> Unit,
    select: (String) -> Unit,
    toggle: (String) -> Unit,
    rename: (DocumentRow) -> Unit,
    share: (DocumentRow) -> Unit,
    delete: (DocumentRow) -> Unit
) {
    if (documents.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
                ScanGlyph(ScanIcon.IMAGES, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(if (search.isBlank()) R.string.empty_documents else R.string.no_search_results))
            }
        }
    } else if (grid) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(144.dp),
            state = gridState,
            contentPadding = contentPadding,
            horizontalArrangement = Arrangement.spacedBy(ScanSpacing.grid),
            verticalArrangement = Arrangement.spacedBy(ScanSpacing.grid),
            modifier = Modifier.testTag("documents-grid")
        ) {
            items(documents, key = { it.id }) { doc ->
                DocumentCard(
                    data, doc, coverRegistry, blocked, doc.id in active, selecting, true,
                    menuId == doc.id, { open -> setMenu(doc.id.takeIf { open }) },
                    { select(doc.id) }, { toggle(doc.id) }, { rename(doc) }, { share(doc) }, { delete(doc) }
                )
            }
        }
    } else {
        LazyColumn(
            state = listState,
            contentPadding = contentPadding,
            verticalArrangement = Arrangement.spacedBy(ScanSpacing.small),
            modifier = Modifier.testTag("documents-list")
        ) {
            items(documents, key = { it.id }) { doc ->
                DocumentCard(
                    data, doc, coverRegistry, blocked, doc.id in active, selecting, false,
                    menuId == doc.id, { open -> setMenu(doc.id.takeIf { open }) },
                    { select(doc.id) }, { toggle(doc.id) }, { rename(doc) }, { share(doc) }, { delete(doc) }
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DocumentCard(
    data: ScanData,
    doc: DocumentRow,
    coverRegistry: DocumentCoverRegistry,
    blocked: Boolean,
    checked: Boolean,
    selecting: Boolean,
    grid: Boolean,
    menuOpen: Boolean,
    setMenuOpen: (Boolean) -> Unit,
    click: () -> Unit,
    longClick: () -> Unit,
    rename: () -> Unit,
    share: () -> Unit,
    delete: () -> Unit
) {
    val livePages by remember(data, doc.id) { data.documents.observePages(doc.id) }
        .collectAsStateWithLifecycle(initialValue = null)
    if (livePages != null) {
        SideEffect { coverRegistry.update(doc.id, livePages!!) }
    }
    val cachedCover = coverRegistry.get(doc.id)
    val effectiveCoverPage = livePages?.firstOrNull() ?: if (livePages == null) cachedCover?.firstPage else null
    val effectivePageCount = livePages?.size ?: cachedCover?.pageCount
    val confirmedEmpty = when {
        livePages != null -> livePages!!.isEmpty()
        cachedCover != null -> cachedCover.pageCount == 0
        else -> false
    }
    Card(
        modifier = Modifier.fillMaxWidth().testTag("document-" + doc.id)
            .semantics { if (selecting) selected = checked }
            .combinedClickable(enabled = !blocked, onClick = click, onLongClick = longClick),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = if (checked) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer
        )
    ) {
        val cover: @Composable (Modifier) -> Unit = { modifier ->
            when {
                effectiveCoverPage != null -> PageThumbnail(data, effectiveCoverPage, modifier)
                confirmedEmpty -> Box(
                    modifier
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .testTag("document-cover-empty-${doc.id}"),
                    contentAlignment = Alignment.Center
                ) {
                    ScanGlyph(ScanIcon.IMAGES)
                }
                else -> Box(
                    modifier
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .testTag("document-cover-loading-${doc.id}")
                )
            }
        }
        val metadata: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier.padding(start = 12.dp, top = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(doc.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val dateText = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(doc.modifiedAt))
                Text(
                    "$dateText · ${stringResource(R.string.page_count, effectivePageCount ?: 0)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.graphicsLayer { alpha = if (effectivePageCount != null) 1f else 0f }
                )
                if (doc.draft) Text(stringResource(R.string.import_draft), style = MaterialTheme.typography.labelSmall)
            }
        }
        val shareEnabled = (effectivePageCount ?: 0) > 0
        if (grid) Column {
            cover(Modifier.fillMaxWidth().height(132.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                metadata(Modifier.weight(1f))
                if (selecting) Checkbox(checked, { click() }, enabled = !blocked)
                else DocumentMenu(blocked, menuOpen, setMenuOpen, rename, delete, share = share, shareEnabled = shareEnabled, modifier = Modifier.testTag("card-menu-${doc.id}"))
            }
        } else Row(verticalAlignment = Alignment.CenterVertically) {
            cover(Modifier.width(88.dp).height(112.dp))
            metadata(Modifier.weight(1f))
            if (selecting) Checkbox(checked, { click() }, enabled = !blocked)
            else DocumentMenu(blocked, menuOpen, setMenuOpen, rename, delete, share = share, shareEnabled = shareEnabled, modifier = Modifier.testTag("card-menu-${doc.id}"))
        }
    }
}
