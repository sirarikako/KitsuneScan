package com.kitsunescan.feature.documents

import android.app.Activity
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.kitsunescan.R
import com.kitsunescan.feature.editor.EditorScreen
import com.kitsunescan.feature.output.OutputScreen
import com.kitsunescan.engine.renderer.RenderSpec
import com.kitsunescan.core.data.DocumentRow
import com.kitsunescan.core.data.PageRow
import com.kitsunescan.core.data.ScanData
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DocumentScreen(activity: Activity, vm: DocumentsViewModel = viewModel()) {
    val data by vm.data.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val selected by vm.selected.collectAsStateWithLifecycle()
    var requestTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var cameraPath by rememberSaveable { mutableStateOf<String?>(null) }
    var pdfDpi by rememberSaveable { mutableIntStateOf(300) }
    var showAdd by rememberSaveable { mutableStateOf(false) }
    var showDpi by rememberSaveable { mutableStateOf(false) }
    var scannerFailed by rememberSaveable { mutableStateOf(false) }
    var externalBusy by rememberSaveable { mutableStateOf(false) }
    val blocked = busy || externalBusy
    val snack = remember { SnackbarHostState() }
    val errorText = message?.let { stringResource(it) }
    LaunchedEffect(message) {
        if (errorText != null) {
            snack.showSnackbar(errorText)
            vm.clearMessage()
        }
    }

    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris ->
        externalBusy = false
        vm.import(requestTarget, uris, "IMAGE")
    }
    val imageFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        externalBusy = false
        vm.import(requestTarget, uris, "IMAGE")
    }
    val pdf = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        externalBusy = false
        if (uri != null) vm.import(requestTarget, listOf(uri), "PDF", pdfDpi)
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        externalBusy = false
        val file = cameraPath?.let(::File)
        cameraPath = null
        if (ok && file != null && file.isFile && file.length() > 0) {
            val uri = FileProvider.getUriForFile(activity, activity.packageName + ".camera", file)
            vm.import(requestTarget, listOf(uri), "IMAGE", cameraFile = file)
        } else {
            file?.delete()
        }
    }
    val scanner = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        externalBusy = false
        if (result.resultCode == Activity.RESULT_OK) {
            val uris = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
                ?.pages?.map { it.imageUri }.orEmpty()
            if (uris.isEmpty()) scannerFailed = true
            else vm.import(requestTarget, uris, "IMAGE")
        } else if (result.data?.hasExtra(ActivityResultContracts.StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION) == true) {
            scannerFailed = true
        }
        // Ordinary user cancellation is not a failure.
    }

    fun launchExternal(block: () -> Unit) {
        externalBusy = true
        try { block() } catch (_: Exception) {
            externalBusy = false
            vm.reportError()
        }
    }
    fun startScanner() {
        externalBusy = true
        try {
            val options = GmsDocumentScannerOptions.Builder()
                .setGalleryImportAllowed(true)
                .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_BASE)
                .build()
            GmsDocumentScanning.getClient(options).getStartScanIntent(activity)
                .addOnSuccessListener { sender ->
                    try { scanner.launch(IntentSenderRequest.Builder(sender).build()) }
                    catch (_: Exception) { externalBusy = false; scannerFailed = true }
                }.addOnFailureListener { externalBusy = false; scannerFailed = true }
        } catch (_: Exception) {
            externalBusy = false
            scannerFailed = true
        }
    }
    fun startCamera() = launchExternal {
        val directory = File(activity.filesDir, "camera-incoming")
        check(directory.isDirectory || directory.mkdirs())
        val file = File(directory, UUID.randomUUID().toString() + ".jpg")
        check(file.createNewFile())
        cameraPath = file.absolutePath
        camera.launch(FileProvider.getUriForFile(activity, activity.packageName + ".camera", file))
    }
    fun pickPhotos() = launchExternal {
        photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    BackHandler(enabled = selected != null) { if (!blocked) vm.select(null) }
    val source = data
    if (showAdd) {
        ModalBottomSheet(onDismissRequest = { showAdd = false }) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.add_pages), style = MaterialTheme.typography.titleLarge)
                Button(onClick = { showAdd = false; startScanner() }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.scan)) }
                FilledTonalButton(onClick = { showAdd = false; startCamera() }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.system_camera)) }
                FilledTonalButton(onClick = { showAdd = false; pickPhotos() }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.photos)) }
                FilledTonalButton(onClick = { showAdd = false; launchExternal { imageFiles.launch(arrayOf("image/*")) } }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.image_files)) }
                FilledTonalButton(onClick = { showAdd = false; showDpi = true }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.import_pdf)) }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
    if (showDpi) {
        AlertDialog(onDismissRequest = { showDpi = false },
            title = { Text(stringResource(R.string.pdf_quality)) },
            text = {
                Column {
                    for (dpi in listOf(150, 200, 300, 600)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = pdfDpi == dpi, onClick = { pdfDpi = dpi })
                            Text("$dpi DPI")
                        }
                    }
                    Text(stringResource(R.string.pdf_limit))
                }
            },
            confirmButton = { TextButton(onClick = { showDpi = false; launchExternal { pdf.launch(arrayOf("application/pdf")) } }) { Text(stringResource(R.string.choose_file)) } },
            dismissButton = { TextButton(onClick = { showDpi = false }) { Text(stringResource(R.string.cancel)) } })
    }
    if (scannerFailed) {
        AlertDialog(onDismissRequest = { scannerFailed = false },
            title = { Text(stringResource(R.string.scan_unavailable)) },
            text = { Column {
                Text(stringResource(R.string.scan_fallback_notice))
                TextButton(onClick = { scannerFailed = false; startScanner() }) { Text(stringResource(R.string.retry)) }
                TextButton(onClick = { scannerFailed = false; startCamera() }) { Text(stringResource(R.string.system_camera)) }
                TextButton(onClick = { scannerFailed = false; pickPhotos() }) { Text(stringResource(R.string.photos)) }
            } },
            confirmButton = { TextButton(onClick = { scannerFailed = false }) { Text(stringResource(R.string.cancel)) } })
    }

    if (source == null) {
        Scaffold(snackbarHost = { SnackbarHost(snack) }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                if (busy) CircularProgressIndicator()
                else Button(onClick = vm::initialize) { Text(stringResource(R.string.retry)) }
            }
        }
        return
    }
    val documents by remember(source) { source.documents.observeDocuments() }.collectAsStateWithLifecycle(emptyList())
    val document = documents.firstOrNull { it.id == selected }
    val pending by remember(source) { source.importer.observeImports() }.collectAsStateWithLifecycle(emptyList())
    val failedCount = pending.count { it.error != null }
    var editorPage by rememberSaveable { mutableStateOf<String?>(null) }
    var editorSession by rememberSaveable { mutableStateOf("") }
    var showRecovery by rememberSaveable { mutableStateOf(false) }
    val recoverable by remember(source) { source.documents.observeRecoverableDrafts() }.collectAsStateWithLifecycle(emptyList())
    var outputMode by rememberSaveable { mutableIntStateOf(-1) }
    var outputSelection by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    if (outputMode >= 0 && document != null) {
        OutputScreen(activity, source, document, outputSelection.toSet().takeIf { it.isNotEmpty() },
            outputMode == 1) { outputMode = -1 }
        return
    }
    val editing = editorPage
    if (editing != null) {
        EditorScreen(editing, editorSession, { editorPage = null }, viewModel(key = "page-editor"))
        return
    }
    if (showRecovery && recoverable.isNotEmpty()) {
        AlertDialog(onDismissRequest = { showRecovery = false },
            title = { Text(stringResource(R.string.recover_drafts)) },
            text = {
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(recoverable, key = { it.pageId }) { item ->
                        TextButton(onClick = {
                            vm.select(item.documentId)
                            showRecovery = false
                            editorSession = UUID.randomUUID().toString()
                            editorPage = item.pageId
                        }, modifier = Modifier.fillMaxWidth()) {
                            Text(item.name + " · " + stringResource(R.string.page_number, item.position + 1))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showRecovery = false }) { Text(stringResource(R.string.close)) } })
    }
    var rename by rememberSaveable { mutableStateOf(false) }
    var renameText by rememberSaveable { mutableStateOf("") }
    if (rename && document != null) {
        AlertDialog(onDismissRequest = { rename = false },
            title = { Text(stringResource(R.string.rename)) },
            text = { OutlinedTextField(renameText, { renameText = it }, singleLine = true) },
            confirmButton = { TextButton(enabled = renameText.isNotBlank(), onClick = {
                vm.rename(document.id, renameText); rename = false
            }) { Text(stringResource(R.string.save)) } },
            dismissButton = { TextButton(onClick = { rename = false }) { Text(stringResource(R.string.cancel)) } })
    }

    Scaffold(
        topBar = { TopAppBar(
            title = { Text(document?.name ?: stringResource(R.string.app_name), maxLines = 1) },
            navigationIcon = { if (document != null) TextButton(onClick = { vm.select(null) }, enabled = !blocked, modifier = Modifier.testTag("document-back")) { Text(stringResource(R.string.back)) } },
            actions = { if (document != null) TextButton(enabled = !blocked, onClick = { renameText = document.name; rename = true }) { Text(stringResource(R.string.rename)) } }
        ) },
        snackbarHost = { SnackbarHost(snack) },
        floatingActionButton = {
            if (!blocked) {
                if (document == null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        SmallFloatingActionButton(onClick = { requestTarget = null; showAdd = true }) { Text("+") }
                        ExtendedFloatingActionButton(onClick = { requestTarget = null; startScanner() }, text = { Text(stringResource(R.string.scan)) }, icon = { Text("▣") })
                    }
                } else {
                    FloatingActionButton(onClick = { requestTarget = document.id; showAdd = true }) { Text("+", style = MaterialTheme.typography.headlineSmall) }
                }
            }
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            if (blocked) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (failedCount > 0) Text(stringResource(R.string.failed_imports, failedCount),
                color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 8.dp))
            if (document == null && recoverable.isNotEmpty()) {
                FilledTonalButton(onClick = { showRecovery = true }, enabled = !blocked,
                    modifier = Modifier.fillMaxWidth().testTag("recover-drafts")) {
                    Text(stringResource(R.string.recover_drafts_count, recoverable.size))
                }
            }
            if (document == null) DocumentList(source, documents, blocked, vm::select, vm::deleteDocuments)
            else PageList(source, document, blocked, vm, output = { ids, print ->
                outputSelection = ArrayList(ids); outputMode = if (print) 1 else 0
            }) { pageId -> editorSession = UUID.randomUUID().toString(); editorPage = pageId }
        }
    }
}

@Composable
private fun DocumentList(data: ScanData, documents: List<DocumentRow>, blocked: Boolean,
    select: (String) -> Unit, delete: (Set<String>) -> Unit) {
    var chosen by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    val active = chosen.filter { id -> documents.any { it.id == id } }.toSet()
    fun toggle(id: String) { chosen = ArrayList(if (id in active) active - id else active + id) }
    BackHandler(enabled = active.isNotEmpty()) { chosen = arrayListOf() }
    if (confirm && active.isNotEmpty()) DeleteConfirmation(active.size, { confirm = false }, {
        delete(active); chosen = arrayListOf(); confirm = false
    })
    var search by rememberSaveable { mutableStateOf("") }
    var grid by rememberSaveable { mutableStateOf(true) }
    var sortName by rememberSaveable { mutableStateOf(false) }
    OutlinedTextField(search, { search = it }, label = { Text(stringResource(R.string.search)) },
        singleLine = true, modifier = Modifier.fillMaxWidth())
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = { sortName = !sortName }) { Text(stringResource(if (sortName) R.string.sort_name else R.string.sort_recent)) }
        TextButton(onClick = { grid = !grid }) { Text(stringResource(if (grid) R.string.list_view else R.string.grid_view)) }
    }
    if (active.isNotEmpty()) SelectionBar(active.size, blocked,
        { chosen = arrayListOf() }, { confirm = true })
    val filtered = documents.filter { it.name.contains(search, ignoreCase = true) }
        .let { if (sortName) it.sortedBy { doc -> doc.name.lowercase() } else it }
    if (filtered.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(stringResource(if (search.isBlank()) R.string.empty_documents else R.string.no_search_results))
        }
    } else if (grid) {
        LazyVerticalGrid(columns = GridCells.Adaptive(144.dp), contentPadding = PaddingValues(bottom = 96.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(filtered, key = { it.id }) { doc -> DocumentCard(data, doc, blocked, doc.id in active, active.isNotEmpty(), { if (active.isEmpty()) select(doc.id) else toggle(doc.id) }, { toggle(doc.id) }) }
        }
    } else {
        LazyColumn(contentPadding = PaddingValues(bottom = 96.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(filtered, key = { it.id }) { doc -> DocumentCard(data, doc, blocked, doc.id in active, active.isNotEmpty(), { if (active.isEmpty()) select(doc.id) else toggle(doc.id) }, { toggle(doc.id) }) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DocumentCard(data: ScanData, doc: DocumentRow, blocked: Boolean, checked: Boolean,
    selecting: Boolean, click: () -> Unit, longClick: () -> Unit) {
    val pages by remember(data, doc.id) { data.documents.observePages(doc.id) }.collectAsStateWithLifecycle(emptyList())
    Card(modifier = Modifier.fillMaxWidth().testTag("document-" + doc.id).combinedClickable(enabled = !blocked,
        onClick = click, onLongClick = longClick)) {
        val first = pages.firstOrNull()
        if (first != null) PageThumbnail(data, first, Modifier.fillMaxWidth().height(132.dp))
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (selecting) Checkbox(checked, onCheckedChange = { click() }, enabled = !blocked)
                Text(doc.name, style = MaterialTheme.typography.titleMedium, maxLines = 2)
            }
            Text(stringResource(R.string.page_count, pages.size), style = MaterialTheme.typography.bodySmall)
            if (doc.draft) Text(stringResource(R.string.import_draft), style = MaterialTheme.typography.labelSmall)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ColumnScope.PageList(data: ScanData, document: DocumentRow, blocked: Boolean, vm: DocumentsViewModel, output: (Set<String>, Boolean) -> Unit, edit: (String) -> Unit) {
    val pages by remember(data, document.id) { data.documents.observePages(document.id) }.collectAsStateWithLifecycle(emptyList())
    var selection by rememberSaveable(document.id) { mutableStateOf(arrayListOf<String>()) }
    var confirm by rememberSaveable(document.id) { mutableStateOf(false) }
    val active = selection.filter { id -> pages.any { it.id == id } }.toSet()
    fun toggle(id: String) { selection = ArrayList(if (id in active) active - id else active + id) }
    BackHandler(enabled = active.isNotEmpty()) { selection = arrayListOf() }
    if (confirm && active.isNotEmpty()) DeleteConfirmation(active.size, { confirm = false }, {
        vm.deletePages(document.id, active); selection = arrayListOf(); confirm = false
    })
    if (active.isNotEmpty()) SelectionBar(active.size, blocked,
        { selection = arrayListOf() }, { confirm = true })
    Text(stringResource(R.string.page_count, pages.size), modifier = Modifier.padding(vertical = 12.dp))
    LazyVerticalGrid(columns = GridCells.Adaptive(144.dp), modifier = Modifier.weight(1f), contentPadding = PaddingValues(bottom = 96.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(pages, key = { it.id }) { page ->
            val index = pages.indexOf(page)
            Card {
                Card(modifier = Modifier.testTag("page-" + page.id).combinedClickable(enabled = !blocked,
                    onClick = { if (active.isEmpty()) edit(page.id) else toggle(page.id) },
                    onLongClick = { toggle(page.id) })) {
                    PageThumbnail(data, page, Modifier.fillMaxWidth().height(160.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (active.isNotEmpty()) Checkbox(page.id in active, { toggle(page.id) }, enabled = !blocked)
                    Text(stringResource(R.string.page_number, index + 1), Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    TextButton(enabled = !blocked && active.isEmpty() && index > 0, onClick = { vm.move(document.id, page.id, -1) }) { Text("↑") }
                    TextButton(enabled = !blocked && active.isEmpty() && index < pages.lastIndex, onClick = { vm.move(document.id, page.id, 1) }) { Text("↓") }
                }
            }
        }
    }
    BottomAppBar {
        TextButton(enabled = !blocked && pages.isNotEmpty(), onClick = { output(active, false) },
            modifier = Modifier.weight(1f).testTag("document-export")) { Text(stringResource(R.string.output_export)) }
        TextButton(enabled = !blocked && pages.isNotEmpty(), onClick = { output(active, true) },
            modifier = Modifier.weight(1f).testTag("document-print")) { Text(stringResource(R.string.output_print)) }
        Spacer(Modifier.width(68.dp))
    }
}

@Composable
private fun SelectionBar(count: Int, blocked: Boolean, clear: () -> Unit, delete: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.selected_count, count), Modifier.weight(1f))
        TextButton(onClick = clear) { Text(stringResource(R.string.cancel)) }
        TextButton(onClick = delete, enabled = !blocked) {
            Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun DeleteConfirmation(count: Int, dismiss: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.delete)) },
        text = { Text(stringResource(R.string.delete_confirm, count)) },
        confirmButton = { TextButton(onClick = confirm) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun PageThumbnail(data: ScanData, page: PageRow, modifier: Modifier) {
    val head by remember(data,page.id) { data.documents.observeHead(page.id) }.collectAsStateWithLifecycle(null)
    var bitmap by remember(page.id,head?.revisionId) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(page.id,head?.revisionId) { mutableStateOf(false) }
    LaunchedEffect(data,page.id,head?.revisionId) {
        val revision = head?.revisionId ?: return@LaunchedEffect
        try { bitmap = data.renderer.render(data.documents.renderSnapshot(page.id,revision),RenderSpec(maxEdge=512)) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    Box(modifier.background(Color(0xFF383838)), contentAlignment = Alignment.Center) {
        val image = bitmap
        if (image != null) Image(image.asImageBitmap(), contentDescription = stringResource(R.string.preview),
            modifier = Modifier.fillMaxSize().padding(6.dp), contentScale = ContentScale.Fit)
        else if (failed) Text(stringResource(R.string.preview_failed), color = Color.White)
        else CircularProgressIndicator(Modifier.size(24.dp))
    }
}
