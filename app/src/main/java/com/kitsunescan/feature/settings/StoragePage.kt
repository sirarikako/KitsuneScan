package com.kitsunescan.feature.settings

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.data.*
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.feature.documents.PageThumbnail
import com.kitsunescan.feature.documents.rememberPageThumbnail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

internal class StorageState {
    var snapshot by mutableStateOf<StorageUsage?>(null)
    var failed by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var selected by mutableStateOf(emptySet<String>())
    var retry by mutableIntStateOf(0)
    var refresh by mutableStateOf(false)
}

@Composable
private fun sizeLabel(bytes: Long) = Formatter.formatFileSize(LocalContext.current, bytes)

@Composable
internal fun StorageOverview(usage: StorageUsage, navigate: (SettingsPage) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val parts = listOf(usage.documents to colors.primary, usage.models to colors.tertiary,
        usage.other to colors.outline)
    Spacer(Modifier.height(16.dp))
    Text(stringResource(R.string.storage_total), style = MaterialTheme.typography.titleSmall)
    Text(sizeLabel(usage.total), style = MaterialTheme.typography.displaySmall,
        modifier = Modifier.testTag("storage-total"))
    // Clip the whole bar once. Adjacent categories share a straight edge.
    Row(Modifier.fillMaxWidth().padding(vertical = 20.dp).height(24.dp)
        .clip(CircleShape).background(colors.surfaceContainerHigh).testTag("storage-bar")) {
        parts.forEach { (bytes, color) ->
            if (bytes > 0) Box(Modifier.weight(bytes.toFloat()).fillMaxHeight().background(color))
        }
    }
    Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
        UsageLine(stringResource(R.string.storage_count, usage.rows.size), parts[0], "storage-documents") {
            navigate(SettingsPage.STORAGE_DOCS)
        }
        UsageLine(stringResource(R.string.storage_models), parts[1], "storage-models") { navigate(SettingsPage.MODELS) }
        UsageLine(stringResource(R.string.storage_other), parts[2], "storage-other")
    }
}

@Composable
private fun UsageLine(label: String, part: Pair<Long, Color>, tag: String, action: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().testTag(tag).then(if (action != null) Modifier.clickable(onClick = action) else Modifier)
        .padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).background(part.second, CircleShape))
        Text(label, Modifier.weight(1f).padding(horizontal = 12.dp))
        Text(sizeLabel(part.first), style = MaterialTheme.typography.labelLarge)
        Text(if (action == null) "" else "›", Modifier.padding(start = 8.dp).width(12.dp),
            style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
internal fun StorageDocuments(
    data: ScanData, usage: StorageUsage, state: StorageState, open: (String) -> Unit, message: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val failureMessage = stringResource(R.string.operation_failed)
    val focus = LocalFocusManager.current
    var ascending by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var confirmation by remember { mutableStateOf<Set<String>?>(null) }
    val list = rememberLazyListState()
    val rows = remember(usage, query, ascending) {
        val matches = usage.rows.filter { it.document.name.contains(query.trim(), ignoreCase = true) }
        if (ascending) matches.sortedBy { it.bytes } else matches.sortedByDescending { it.bytes }
    }
    val selection = state.selected
    val selecting = selection.isNotEmpty()
    val selectedSize = remember(usage, selection) {
        usage.bytesFor(rows.filter { it.document.id in selection })
    }
    fun toggle(id: String) {
        focus.clearFocus()
        state.selected = if (id in selection) selection - id else selection + id
    }
    OutlinedTextField(query, {
        query = it
        scope.launch { list.scrollToItem(0) }
    }, Modifier.fillMaxWidth().testTag("storage-search"), singleLine = true, enabled = !selecting && !state.busy,
        placeholder = { Text(stringResource(R.string.search)) },
        trailingIcon = {
            if (query.isNotEmpty() && !selecting) ScanIconButton(ScanIcon.CLOSE,
                stringResource(R.string.clear_search), { query = "" })
        })
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
        if (selecting) {
            Text(stringResource(R.string.storage_selection, selection.size, sizeLabel(selectedSize)), Modifier.weight(1f))
            val all = selection.size == rows.size
            ScanIconButton(if (all) ScanIcon.DESELECT else ScanIcon.SELECT_ALL,
                stringResource(if (all) R.string.selection_clear_all else R.string.selection_select_all),
                { state.selected = if (all) emptySet() else rows.map { it.document.id }.toSet() },
                Modifier.testTag("storage-all"), !state.busy)
            ScanIconButton(ScanIcon.DELETE, stringResource(R.string.delete), { confirmation = selection },
                Modifier.testTag("storage-delete"), !state.busy)
        } else {
            Text(stringResource(R.string.storage_count, rows.size), Modifier.weight(1f))
            TextButton(onClick = {
                ascending = !ascending
                scope.launch { list.scrollToItem(0) }
            }, modifier = Modifier.testTag("storage-sort")) {
                Text(stringResource(if (ascending) R.string.storage_ascending else R.string.storage_descending))
            }
        }
    }
    if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (rows.isEmpty()) Text(stringResource(if (query.isBlank()) R.string.empty_documents else R.string.no_search_results))
    LazyColumn(Modifier.fillMaxSize(), state = list, verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(bottom = 24.dp)) {
        items(rows, key = { it.document.id }) { row ->
            val id = row.document.id
            StorageDocumentRow(data, row, selecting, id in selection, !state.busy,
                { if (selecting) toggle(id) else open(id) }, { toggle(id) })
        }
    }
    confirmation?.let { ids ->
        AlertDialog(onDismissRequest = { confirmation = null },
            title = { Text(stringResource(R.string.delete)) },
            text = { Text(stringResource(R.string.storage_confirm, ids.size)) },
            dismissButton = { TextButton({ confirmation = null }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton(onClick = {
                    confirmation = null
                    state.busy = true
                    scope.launch {
                        try {
                            data.documents.deleteDocuments(ids)
                            state.selected = emptySet()
                            state.snapshot = null
                            state.retry++
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            message(failureMessage)
                        } finally {
                            state.busy = false
                        }
                    }
                }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
            })
    }
}

@Composable
internal fun StorageDocumentRow(
    data: ScanData, row: DocumentUsage, selecting: Boolean, checked: Boolean, enabled: Boolean,
    click: () -> Unit, longClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().testTag("storage-row-" + row.document.id).clip(MaterialTheme.shapes.medium)
        .background(if (checked) colors.secondaryContainer else colors.surfaceContainer)
        .semantics { if (selecting) selected = checked }
        .combinedClickable(enabled = enabled, onClick = click, onLongClick = longClick)
        .padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        val cover = Modifier.size(56.dp, 72.dp).clip(RoundedCornerShape(5.dp))
        if (row.cover == null) Spacer(cover) else PageThumbnail(
            rememberPageThumbnail(data, row.cover), cover, background = Color.Transparent, imagePadding = 0.dp
        )
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Text(row.document.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val date = DateFormat.getDateInstance(DateFormat.SHORT).format(Date(row.document.modifiedAt))
            Text(stringResource(R.string.page_count, row.pages) + " · " + date,
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        Text(sizeLabel(row.bytes), style = MaterialTheme.typography.labelLarge)
        if (selecting) Checkbox(checked, onCheckedChange = null, modifier = Modifier.padding(start = 8.dp))
    }
}
