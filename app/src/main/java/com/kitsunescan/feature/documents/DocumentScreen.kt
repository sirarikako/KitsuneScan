package com.kitsunescan.feature.documents

import com.kitsunescan.engine.ai.ProcessingChoice
import android.app.Activity
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.navigation3.runtime.NavEntry
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.flow.first
import com.kitsunescan.engine.output.Paper
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.flow.filterNotNull
import java.text.DateFormat
import java.util.Date
import com.kitsunescan.feature.output.PhysicalSizeDialog
import com.kitsunescan.core.data.RenderSnapshot
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.feature.batch.BatchAiSheet
import com.kitsunescan.feature.batch.BatchStatusBanner
import com.kitsunescan.feature.batch.BatchProgressScreen
import com.kitsunescan.feature.batch.prepareTrackedBatch
import com.kitsunescan.feature.batch.RecoveryCenterDialog
import com.kitsunescan.feature.settings.SettingsScreen
import com.kitsunescan.feature.editor.EditorEntryPreview
import com.kitsunescan.feature.editor.PageThumbnailRaster
import com.kitsunescan.feature.editor.EditorImageMotion
import com.kitsunescan.feature.editor.EditorLayer
import com.kitsunescan.feature.editor.LocalEditorMotion
import com.kitsunescan.feature.editor.EditorScreen
import com.kitsunescan.feature.editor.EditorViewModel
import com.kitsunescan.feature.idcard.CardLayoutScreen
import com.kitsunescan.feature.idcard.CardSession
import com.kitsunescan.feature.idcard.CardOutputState
import com.kitsunescan.feature.idcard.Faces
import com.kitsunescan.feature.idcard.initialIds
import com.kitsunescan.feature.output.OutputScreen
import com.kitsunescan.feature.output.OutputSession
import com.kitsunescan.feature.output.ShareContent
import com.kitsunescan.feature.output.ShareController
import com.kitsunescan.feature.output.ShareSheet
import com.kitsunescan.feature.output.loadShareContent
import com.kitsunescan.feature.output.startShareChooser
import com.kitsunescan.feature.output.text
import com.kitsunescan.core.data.BatchJobStatus
import com.kitsunescan.core.data.DocumentRow
import com.kitsunescan.core.data.PageRow
import com.kitsunescan.core.data.ScanData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DocumentScreen(
    activity: Activity,
    pendingJobId: String? = null,
    onPendingJobConsumed: () -> Unit = {},
    vm: DocumentsViewModel = viewModel()
) {
    val data by vm.data.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val selected by vm.selected.collectAsStateWithLifecycle()
    val postScanHandoff by vm.postScanHandoff.collectAsStateWithLifecycle()
    val externalRequests by vm.externalImports.ready.collectAsStateWithLifecycle()
    val pausedExternalRequests by vm.externalImports.paused.collectAsStateWithLifecycle()
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val prefs = LocalUiPreferences.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    var homeSettings by rememberSaveable { mutableStateOf(false) }
    var requestTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var cameraPath by rememberSaveable { mutableStateOf<String?>(null) }
    var pdfDpi by rememberSaveable { mutableIntStateOf(prefs.settings.pdfDpi) }
    var showAdd by rememberSaveable { mutableStateOf(false) }
    var showDpi by rememberSaveable { mutableStateOf(false) }
    var scannerFailed by rememberSaveable { mutableStateOf(false) }
    var externalBusy by rememberSaveable { mutableStateOf(false) }
    val blocked = busy || externalBusy
    val snack = remember { SnackbarHostState() }
    val errorText = message?.let { stringResource(it) }
    LaunchedEffect(message) {
        if (errorText != null) {
            snack.showSnackbar(errorText, withDismissAction = true)
            vm.clearMessage()
        }
    }

    // Register even before Room or an S38 session is available: a picker can outlive the Activity.
    val cardPdf = vm.cardPdf
    val createCardPdf = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) {
        cardPdf.result(it)
    }
    LaunchedEffect(cardPdf.ready, lifecycleState) {
        if (lifecycleState == Lifecycle.State.RESUMED) cardPdf.launchPicker { createCardPdf.launch(it) }
    }
    if (vm.cardSession.value == null) {
        LaunchedEffect(cardPdf.notice) {
            cardPdf.notice?.let { snack.showSnackbar(activity.getString(it), withDismissAction = true); cardPdf.notice = null }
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
            val options = prefs.createMlKitScannerOptions()
            GmsDocumentScanning.getClient(options).getStartScanIntent(activity)
                .addOnSuccessListener { sender ->
                    try { scanner.launch(IntentSenderRequest.Builder(sender).build()) }
                    catch (e: Exception) {
                        android.util.Log.w("DocumentScanner", "Failed to launch scan IntentSender", e)
                        externalBusy = false
                        scannerFailed = true
                    }
                }.addOnFailureListener { e ->
                    android.util.Log.w("DocumentScanner", "Failed to get start scan intent", e)
                    externalBusy = false
                    scannerFailed = true
                }
        } catch (e: Exception) {
            android.util.Log.w("DocumentScanner", "Failed to initialize document scanner", e)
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


    val source = data
    if (showAdd) {
        ScanSheet(onDismissRequest = { showAdd = false }) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = ScanSpacing.section)) {
                Text(stringResource(R.string.add_pages), style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(vertical = ScanSpacing.page))
                if (requestTarget != null || prefs.settings.scanner == ScannerChoice.CAMERA)
                    SettingsEntry(ScanIcon.SCAN, stringResource(R.string.scan), { showAdd = false; startScanner() })
                SettingsEntry(ScanIcon.CAMERA, stringResource(R.string.system_camera), { showAdd = false; startCamera() })
                SettingsEntry(ScanIcon.IMAGES, stringResource(R.string.photos), { showAdd = false; pickPhotos() })
                SettingsEntry(ScanIcon.IMAGES, stringResource(R.string.image_files), { showAdd = false; launchExternal { imageFiles.launch(arrayOf("image/*")) } })
                SettingsEntry(ScanIcon.PDF, stringResource(R.string.import_pdf), { showAdd = false; pdfDpi = prefs.settings.pdfDpi; showDpi = true },
                    Modifier.testTag("import-pdf"))
                Spacer(Modifier.height(ScanSpacing.page))
            }
        }
    }
    if (showDpi) {
        ScanDialog(onDismissRequest = { showDpi = false },
            title = { Text(stringResource(R.string.pdf_quality)) },
            text = {
                Column {
                    for (dpi in listOf(150, 200, 300, 600)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = pdfDpi == dpi, onClick = { pdfDpi = dpi }, modifier = Modifier.testTag("import-dpi-$dpi"))
                            Text("$dpi DPI")
                        }
                    }
                    Text(stringResource(R.string.pdf_limit))
                }
            },
            confirmButton = { ScanDialogAction(ScanDialogActionRole.Primary, onClick = { showDpi = false; launchExternal { pdf.launch(arrayOf("application/pdf")) } }) { Text(stringResource(R.string.choose_file)) } },
            dismissButton = { ScanDialogAction(ScanDialogActionRole.Neutral, onClick = { showDpi = false }) { Text(stringResource(R.string.cancel)) } })
    }
    if (scannerFailed) {
        ScanDialog(onDismissRequest = { scannerFailed = false },
            title = { Text(stringResource(R.string.scan_unavailable)) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
                Text(stringResource(R.string.scan_fallback_notice))
                ScanDialogAction(ScanDialogActionRole.Primary, onClick = { scannerFailed = false; startScanner() }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.retry)) }
                ScanDialogAction(ScanDialogActionRole.Secondary, onClick = { scannerFailed = false; startCamera() }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.system_camera)) }
                ScanDialogAction(ScanDialogActionRole.Neutral, onClick = { scannerFailed = false; pickPhotos() }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.photos)) }
            } },
            confirmButton = { ScanDialogAction(ScanDialogActionRole.Neutral, onClick = { scannerFailed = false }) { Text(stringResource(R.string.cancel)) } })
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
    val loadedDocuments: List<DocumentRow>? by remember(source) {
        source.documents.observeDocuments()
    }.collectAsStateWithLifecycle(null)
    val documents = loadedDocuments.orEmpty()
    val document = documents.firstOrNull { it.id == selected }
    val pending by remember(source) { source.importer.observeImports() }.collectAsStateWithLifecycle(emptyList())
    val failedCount = pending.count { it.error != null }
    var detailViewport by rememberSaveable { mutableStateOf<DetailGridViewport?>(null) }
    // A restored selection can precede Room's first document emission.
    LaunchedEffect(selected, loadedDocuments) {
        val saved = detailViewport
        if (saved != null && (saved.documentId != selected ||
                (loadedDocuments != null && document == null))) {
            detailViewport = null
        }
    }
    var editorPage by rememberSaveable { mutableStateOf<String?>(null) }
    var editorSession by rememberSaveable { mutableStateOf("") }
    var detailBackSession by rememberSaveable { mutableStateOf<String?>(null) }
    var editorOpenedByPageTurn by rememberSaveable { mutableStateOf(false) }
    var editorEntryPreview by remember { mutableStateOf<EditorEntryPreview?>(null) }
    var editorImportChoice by rememberSaveable { mutableStateOf<ProcessingChoice?>(null) }
    var editorPageIds by remember { mutableStateOf<List<String>>(emptyList()) }
    var editorPagePosition by rememberSaveable { mutableIntStateOf(0) }
    var editorPageTotal by rememberSaveable { mutableIntStateOf(0) }
    fun setEditorPageHint(ids: List<String>, targetPageId: String) {
        editorPageIds = ids
        val pos = ids.indexOf(targetPageId) + 1
        editorPagePosition = if (pos > 0) pos else 0
        editorPageTotal = if (pos > 0) ids.size else 0
    }
    fun clearEditorPageHint() {
        editorPageIds = emptyList()
        editorPagePosition = 0
        editorPageTotal = 0
    }
    var showRecovery by rememberSaveable { mutableStateOf(false) }
    var batchSheetOpen by rememberSaveable { mutableStateOf(false) }
    var batchImportChoice by rememberSaveable { mutableStateOf<ProcessingChoice?>(null) }
    var batchSheetSelection by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var activeBatchJobId by rememberSaveable { mutableStateOf<String?>(null) }
    val recoverable by remember(source) { source.documents.observeRecoverableDrafts() }.collectAsStateWithLifecycle(emptyList())
    // One Room snapshot for the concurrency gate, the retained result and S34.
    val batchJobs by remember(source) { source.batch.observeJobs() }.collectAsStateWithLifecycle(emptyList())
    var bannerJobId by rememberSaveable { mutableStateOf<String?>(null) }
    val runningBatchJob = remember(batchJobs) {
        batchJobs.firstOrNull {
            it.status == BatchJobStatus.RUNNING || it.status == BatchJobStatus.QUEUED
        }
    }
    // A new attempt takes precedence. Never fall back to arbitrary historical jobs.
    val bannerJob = runningBatchJob ?: batchJobs.firstOrNull {
        it.id == bannerJobId && it.status != BatchJobStatus.PAUSED_INTERRUPTED
    }
    LaunchedEffect(runningBatchJob?.id) {
        if (runningBatchJob != null) bannerJobId = runningBatchJob.id
    }
    fun acknowledgeResult(id: String) {
        if (bannerJobId == id) bannerJobId = null
    }
    val actionableBatchJobs = remember(batchJobs) {
        batchJobs.filter {
            it.status == BatchJobStatus.PAUSED_INTERRUPTED ||
                it.status == BatchJobStatus.PARTIAL_FAILED ||
                it.status == BatchJobStatus.FAILED
        }
    }
    val fgsStartFailedText = stringResource(R.string.batch_fgs_start_failed)
    val cardSession = vm.cardSession.value
    var outputMode by rememberSaveable { mutableIntStateOf(-1) }
    var outputSelection by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var outputDocuments by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var shareDocuments by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var shareSelection by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    // null is browse mode. An empty list keeps selection mode active with zero targets.
    var chosen by rememberSaveable(selected) { mutableStateOf<ArrayList<String>?>(null) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    val searchField = rememberTextFieldState()
    val search = searchField.text.toString()
    var renameId by rememberSaveable { mutableStateOf<String?>(null) }
    var renameText by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    var deleteIds by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var deleteDocument by rememberSaveable { mutableStateOf(false) }
    var sizeOpen by rememberSaveable { mutableStateOf(false) }
    var onlyUnknown by rememberSaveable { mutableStateOf(true) }
    var sortOpen by remember(selected, chosen != null, documents.isEmpty()) { mutableStateOf(false) }
    var menuId by remember { mutableStateOf<String?>(null) }
    val sizeRequest by vm.pendingSize.collectAsStateWithLifecycle()
    fun canNavigate() = lifecycleState == Lifecycle.State.RESUMED && !busy && !externalBusy &&
        vm.cardSession.value == null && !homeSettings && editorPage == null && activeBatchJobId == null && outputMode < 0 && shareDocuments.isEmpty() &&
        !showAdd && !showDpi && !scannerFailed && !showRecovery && !batchSheetOpen &&
        renameId == null && deleteIds.isEmpty() && !sizeOpen && sizeRequest == null && !sortOpen &&
        menuId == null && postScanHandoff == null && message == null
    val nextExternal = externalRequests.firstOrNull()
    LaunchedEffect(canNavigate(), pendingJobId, nextExternal) {
        if (canNavigate()) {
            // A completed import's handoff takes precedence. At the next safe point,
            // an explicit notification tap wins over the next queued share.
            if (pendingJobId != null) {
                val job = source.batch.getJob(pendingJobId)
                if (!canNavigate()) return@LaunchedEffect
                if (job != null) activeBatchJobId = pendingJobId
                onPendingJobConsumed()
            } else if (nextExternal != null) {
                searchOpen = false
                searchField.clearText()
                vm.importExternal(nextExternal)
            }
        }
    }
    val grid = prefs.settings.homeGrid
    val sortName = prefs.settings.homeSortByName
    // Keep both home layouts across the editor early returns as well as
    // across a detail pop. Never serialize thumbnail pixels in saved state.
    val homeGrid = rememberLazyGridState()
    val homeList = rememberLazyListState()
    val homePreviews = rememberDocumentPreviews(source)
    val detailPreviews = document?.let { homePreviews.forDetail(source, it.id) }
    val editorInterface = rememberSaveableStateHolder()
    val outputDocument = if (outputDocuments.isEmpty()) document
        else documents.firstOrNull { it.id == outputDocuments.first() }
    val output = if (outputMode >= 0 && outputDocument != null) {
        remember(outputMode, outputDocument.id, outputSelection, outputDocuments) {
            OutputSession(outputDocument, outputSelection.toSet().takeIf { it.isNotEmpty() },
                outputMode == 1, outputDocuments.toList().takeIf { it.isNotEmpty() })
        }
    } else null
    val editing = editorPage
    var motion by remember { mutableStateOf<EditorImageMotion?>(null) }
    @Composable
    fun DocumentLayer() {
        // Null is the collector's initial value; an emitted empty list is an
        // authoritative Room query result. Never create/consume a returning grid on
        // the synthetic initial empty list.
        // Room keeps the ordered rows and their heads together while editing. A returning
        // gesture can lay out its target immediately, without a second database round trip.
        val loadedPages = key(document?.id) {
            val detail = detailPreviews?.detail
            val probe = DetailGridTestHooks.pageFlow
            if (detail != null && document != null && probe != null) {
                remember(detail, probe) {
                    probe(document.id, snapshotFlow { detail.value?.pages }.filterNotNull())
                }.collectAsStateWithLifecycle(null).value
            } else detail?.value?.pages
        }
        val pages = loadedPages.orEmpty()
        val configuration = LocalConfiguration.current
        val density = LocalDensity.current
        val detailLayoutKey = "${configuration.screenWidthDp}:${configuration.screenHeightDp}:" +
            "${density.density}:${density.fontScale}"
        val returnViewport = detailViewport?.takeIf { it.documentId == document?.id }?.let {
            if (editing != null) it.copy(targetPageId = editing) else it
        }
        val detailGrid = if (document != null && loadedPages != null) key(document.id) {
            val initial = returnViewport?.initialPosition(pages.map { it.id }, detailLayoutKey) ?: (0 to 0)
            // The seed is installed before the first layout with data, not by a
            // delayed scroll coroutine. Subsequent Room emissions cannot replay it.
            rememberLazyGridState(initial.first, initial.second)
        } else null
        if (detailGrid != null && returnViewport != null) {
            SideEffect {
                if (detailViewport == returnViewport && editorPage == null && cardSession == null) detailViewport = null
            }
        }
        fun captureDetailViewport(documentId: String, pageId: String) {
            detailViewport = DetailGridViewport.capture(
                documentId, detailGrid.takeIf { document?.id == documentId },
                if (document?.id == documentId) pages.map { it.id } else emptyList(), detailLayoutKey, pageId
            )
        }
        val recoverableScope = recoverable.filter { document == null || it.documentId == document.id }
        val recoverableJobsScope = actionableBatchJobs.filter { document == null || it.documentId == document.id }
        if (showRecovery && recoverableScope.isEmpty() && recoverableJobsScope.isEmpty()) {
            LaunchedEffect(Unit) { showRecovery = false }
        }
        if (showRecovery && (recoverableScope.isNotEmpty() || recoverableJobsScope.isNotEmpty())) {
            RecoveryCenterDialog(
                drafts = recoverableScope,
                jobs = recoverableJobsScope,
                onDismiss = { showRecovery = false },
                onOpenDraft = { item ->
                    captureDetailViewport(item.documentId, item.pageId)
                    vm.select(item.documentId)
                    showRecovery = false
                    clearEditorPageHint()
                    editorImportChoice = null
                    editorSession = UUID.randomUUID().toString()
                    editorPage = item.pageId
                },
                onOpenJob = { job ->
                    showRecovery = false
                    activeBatchJobId = job.id
                },
                onResumeJob = { job ->
                    showRecovery = false
                    scope.launch {
                        if (prepareTrackedBatch(job.id, source.batch::prepareResume) { bannerJobId = it }) {
                            val launched = source.batch.launchJobInForeground(activity, job.id)
                            if (launched.isFailure) {
                                snack.showSnackbar(fgsStartFailedText, withDismissAction = true)
                            }
                        }
                        activeBatchJobId = job.id
                    }
                },
                onCancelJob = { job ->
                    scope.launch {
                        source.batch.cancelJob(job.id)
                    }
                },
                onDismissJob = { job ->
                    scope.launch {
                        source.batch.dismissJob(job.id)
                    }
                }
            )
        }
        if (renameId != null) {
            ScanDialog(onDismissRequest = { renameId = null },
                title = { Text(stringResource(R.string.rename)) },
                text = {
                    val focus = remember { FocusRequester() }
                    val window = LocalWindowInfo.current
                    val keyboard = LocalSoftwareKeyboardController.current
                    OutlinedTextField(renameText, { renameText = it }, singleLine = true,
                        modifier = Modifier.focusRequester(focus).testTag("rename-input"))
                    LaunchedEffect(renameId) {
                        // Wait for this dialog's window, not the outgoing dropdown, to own the IME.
                        snapshotFlow { window.isWindowFocused }.first { it }
                        focus.requestFocus()
                        withFrameNanos { }
                        keyboard?.show()
                    }
                },
                confirmButton = { ScanDialogAction(ScanDialogActionRole.Primary, enabled = renameText.text.isNotBlank(), onClick = {
                    renameId?.let { vm.rename(it, renameText.text) }; renameId = null
                }) { Text(stringResource(R.string.save)) } },
                dismissButton = { ScanDialogAction(ScanDialogActionRole.Neutral, onClick = { renameId = null }) { Text(stringResource(R.string.cancel)) } })
        }

        LaunchedEffect(postScanHandoff, document?.id, pages, lifecycleState) {
            if (lifecycleState != Lifecycle.State.RESUMED) return@LaunchedEffect
            val handoff = postScanHandoff ?: return@LaunchedEffect
            // Room may deliver the document and its pages in separate emissions.
            if (document?.id != handoff.documentId || !handoff.pageIds.all { id -> pages.any { it.id == id } }) {
                return@LaunchedEffect
            }
            if (!vm.consumePostScanHandoff(handoff)) return@LaunchedEffect
            if (handoff.pageIds.size == 1) {
                val pageId = handoff.pageIds.single()
                captureDetailViewport(handoff.documentId, pageId)
                setEditorPageHint(pages.map { it.id }, pageId)
                editorImportChoice = handoff.choice
                editorSession = UUID.randomUUID().toString()
                editorPage = pageId
            } else {
                chosen = ArrayList(handoff.pageIds)
                batchSheetSelection = ArrayList(handoff.pageIds)
                batchImportChoice = handoff.choice
                batchSheetOpen = true
            }
        }
        val active = chosen.orEmpty().filter { id ->
            if (document == null) documents.any { it.id == id } else pages.any { it.id == id }
        }.toSet()
        val selecting = chosen != null
        val sortedDocuments = if (sortName) documents.sortedBy { it.name.lowercase() }
            else documents.sortedByDescending { it.modifiedAt }
        val visibleDocuments = sortedDocuments.filter { it.name.contains(search, ignoreCase = true) }
        val selectableIds = if (document == null) visibleDocuments.map { it.id } else pages.map { it.id }
        val allSelected = selectableIds.isNotEmpty() && active.containsAll(selectableIds)
        val homeControls = remember(document?.id, scope) { HomeSelectionMotion(scope, selecting) }
        DisposableEffect(homeControls) { onDispose(homeControls::cancel) }
        LaunchedEffect(document?.id, selecting) {
            if (document == null) homeControls.setSelecting(selecting)
        }
        fun updateSelection(ids: Collection<String>) {
            if (document == null) homeControls.setSelecting(true)
            chosen = ArrayList(ids)
        }
        fun exitSelection() {
            if (document == null) homeControls.setSelecting(false)
            chosen = null
        }
        // A lazy item can retain its click handler across selection changes. Read
        // the current saved selection on every tap, including consecutive taps.
        val toggle: (String) -> Unit = { id ->
            val current = chosen.orEmpty()
            updateSelection(if (id in current) current - id else current + id)
        }

        fun openShare(documentIds: List<String>, pageIds: Set<String> = emptySet()) {
            vm.share.reset()
            focusManager.clearFocus()
            shareSelection = ArrayList(pageIds)
            shareDocuments = ArrayList(documentIds)
        }
        fun closeShare() {
            shareDocuments = arrayListOf()
            shareSelection = arrayListOf()
            vm.share.reset()
        }
        val galleryNotice by vm.share.notice.collectAsStateWithLifecycle()
        val galleryMessage = galleryNotice?.let {
            if (it.error == null) pluralStringResource(R.plurals.share_gallery_saved, it.saved, it.saved)
            else stringResource(R.string.share_gallery_partial, it.saved, it.total, it.error.text())
        }
        LaunchedEffect(galleryNotice, lifecycleState, shareDocuments.isEmpty()) {
            val notice = galleryNotice
            if (shareDocuments.isEmpty() && notice != null && galleryMessage != null &&
                lifecycleState == Lifecycle.State.RESUMED) {
                snack.showSnackbar(galleryMessage, withDismissAction = true)
                vm.share.acknowledgeNotice(notice)
            }
        }
        val shareState by vm.share.state.collectAsStateWithLifecycle()
        LaunchedEffect(shareState.handoff, shareState.close, lifecycleState) {
            if (lifecycleState != Lifecycle.State.RESUMED || shareDocuments.isEmpty()) return@LaunchedEffect
            if (shareState.close) closeShare()
            vm.share.takeHandoff()?.let { handoff ->
                try {
                    activity.startShareChooser(handoff.intent)
                    closeShare()
                } catch (error: Exception) {
                    vm.share.launchFailed(handoff, error)
                }
            }
        }
        if (shareDocuments.isNotEmpty()) {
            val targets = shareDocuments.mapNotNull { id -> documents.firstOrNull { it.id == id } }
            var shareContent by remember(source, shareDocuments, shareSelection, targets) { mutableStateOf<ShareContent?>(null) }
            var loadError by remember(source, shareDocuments, shareSelection) {
                mutableStateOf<ShareController.Error?>(null)
            }
            LaunchedEffect(source, shareDocuments, shareSelection, targets, loadedDocuments != null) {
                if (targets.size != shareDocuments.size) {
                    if (loadedDocuments != null) loadError = ShareController.Error(R.string.output_failed)
                    return@LaunchedEffect
                }
                try {
                    shareContent = loadShareContent(source, targets, shareSelection.toSet().takeIf { it.isNotEmpty() })
                    loadError = null
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    shareContent = null
                    loadError = ShareController.Error(R.string.output_failed, error.localizedMessage)
                }
            }
            ShareSheet(
                content = shareContent, loadError = loadError, state = shareState,
                onDismiss = {
                    if (vm.share.state.value.progress != null) vm.share.cancel() else closeShare()
                },
                onAction = { action -> shareContent?.let { vm.share.start(source, action, it) } },
                onSaveToFiles = {
                    val content = shareContent
                    if (content != null && content.pages.isNotEmpty() && !content.containsMock &&
                        vm.share.state.value.progress == null && vm.share.state.value.handoff == null) {
                        outputDocuments = content.documents.mapTo(arrayListOf()) { it.id }
                        outputSelection = ArrayList(shareSelection)
                        // Selected pages use the single-document output path, which preserves the page filter.
                        if (outputSelection.isNotEmpty()) outputDocuments = arrayListOf()
                        outputMode = 0
                        closeShare()
                    }
                }
            )
        }
        val pageInfo = pages.map { page ->
            key(page.id) {
                val head by remember(source, page.id) { source.documents.observeHead(page.id) }.collectAsStateWithLifecycle(null)
                val snapshot by produceState<RenderSnapshot?>(null, source, page.id, head?.revisionId) {
                    value = null
                    val revision = head?.revisionId ?: return@produceState
                    try { value = source.documents.renderSnapshot(page.id, revision) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { value = null }
                }
                snapshot
            }
        }
        fun openCards() {
            val doc = document ?: return
            val ids = initialIds(pages.map { it.id }, active.takeIf { selecting })
            if (ids.isEmpty() || blocked) return
            pages.getOrNull(detailGrid?.firstVisibleItemIndex ?: 0)?.let { captureDetailViewport(doc.id, it.id) }
            vm.cardSession.value = CardSession(doc.id, ids)
        }
        fun openPrint(ids: Set<String>) {
            outputDocuments = arrayListOf()
            outputSelection = ArrayList(ids)
            outputMode = 1
        }
        fun askDelete(ids: Set<String>, docs: Boolean) {
            deleteIds = ArrayList(ids); deleteDocument = docs
        }
        fun beginRename(doc: DocumentRow) {
            // Select only on explicit entry. Recomposition and recreation retain edits and selection.
            renameText = TextFieldValue(doc.name, selection = TextRange(0, doc.name.length))
            renameId = doc.id
        }
        fun documentBack() {
            // The page click updates navigation before Compose replaces this callback.
            // Forward that back to the editor session instead of clearing the detail.
            if (vm.cardSession.value != null) {
                vm.cardSession.value = null
            } else if (editorPage != null) {
                if (!editorOpenedByPageTurn && editorImportChoice == null) detailBackSession = editorSession
            } else if (!blocked) when {
                selecting -> exitSelection()
                document == null && searchOpen -> { searchOpen = false; searchField.clearText() }
                else -> vm.select(null)
            }
        }
        if (deleteIds.isNotEmpty()) DeleteConfirmation(deleteIds.size, { deleteIds = arrayListOf() }, {
            if (deleteDocument) vm.deleteDocuments(deleteIds.toSet())
            else document?.let { vm.deletePages(it.id, deleteIds.toSet()) }
            if (selecting) updateSelection(emptyList())
            deleteIds = arrayListOf()
        })
        if (sizeOpen && document != null && pageInfo.all { it != null }) {
            val expected = pageInfo.filterNotNull().filter { !selecting || it.page.id in active }
                .associate { it.page.id to it.revision.id }
            ScanDialog(onDismissRequest = { sizeOpen = false }, title = { Text(stringResource(R.string.output_original_size)) },
                text = { Column {
                    Text(stringResource(R.string.output_batch_notice))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(onlyUnknown, { onlyUnknown = it })
                        Text(stringResource(R.string.output_unknown_only))
                    }
                } }, confirmButton = { ScanDialogAction(ScanDialogActionRole.Primary, enabled = expected.isNotEmpty(), onClick = { sizeOpen = false; vm.sizeRequest = SizeRequest(document.id, expected, onlyUnknown) }) { Text(stringResource(R.string.editor_apply)) } },
                dismissButton = { ScanDialogAction(ScanDialogActionRole.Neutral, onClick = { sizeOpen = false }) { Text(stringResource(R.string.cancel)) } })
        }
        sizeRequest?.let { request ->
            val fromSelection = request.selectedAspects.isNotEmpty()
            val count = request.expected.size
            val title = if (fromSelection) pluralStringResource(R.plurals.selected_size_title, count, count)
                else stringResource(R.string.output_original_size)
            PhysicalSizeDialog(null, null, title, { vm.sizeRequest = null },
                batchAspects = request.selectedAspects, requireChoice = fromSelection) { size ->
                vm.sizeRequest = null
                vm.setSizes(request, size)
            }
        }
        val searchFocus = remember { FocusRequester() }
        val cardWork = remember(cardSession, cardPdf) { CardOutputState(cardPdf) }
        fun closeCards(session: CardSession) {
            if (vm.cardSession.value === session) vm.cardSession.value = null
        }
        DocumentScaffold(
            document = document,
            homePreviews = homePreviews,
            detailPreviews = detailPreviews,
            child = when {
                output != null -> "output:$outputMode:${output.document.id}"
                activeBatchJobId != null -> "batch:$activeBatchJobId"
                homeSettings -> "settings"
                cardSession != null -> "cards"
                else -> null
            },
            onBack = {
                if (output != null) output.back()
                else if (activeBatchJobId != null) activeBatchJobId = null
                else if (cardSession != null) cardWork.back { closeCards(cardSession) }
                else if (homeSettings) homeSettings = false
                else documentBack()
            },
            childContent = { route ->
                if (route.startsWith("output:")) {
                    // Keep the selection and source documents stable during the outgoing animation.
                    val session = remember { checkNotNull(output) }
                    OutputScreen(activity, source, session) {
                        if (session === output) {
                            outputMode = -1
                            outputDocuments = arrayListOf()
                        }
                    }
                } else if (route.startsWith("batch:")) {
                    // The outgoing entry still needs its own job after pop or a new notification.
                    val jobId = route.removePrefix("batch:")
                    BatchProgressScreen(
                        activity = activity,
                        source = source,
                        jobId = jobId,
                        onClose = { if (activeBatchJobId == jobId) activeBatchJobId = null },
                        onQueued = { bannerJobId = it },
                        onResultConfirmed = { acknowledgeResult(jobId) }
                    )
                } else if (route == "settings") {
                    SettingsScreen(activity, handleRootBack = false) { homeSettings = false }
                } else {
                    // Keep the outgoing entry intact until its last frame. A recreated
                    // Activity still owns the same session and must retain its images.
                    val session = remember { checkNotNull(cardSession) }
                    val work = remember { cardWork }
                    DisposableEffect(session) {
                        onDispose {
                            if (vm.cardSession.value !== session) session.replace(Faces())
                        }
                    }
                    CompositionLocalProvider(LocalDocumentPreviews provides homePreviews) {
                        CardLayoutScreen(activity, source, session, work) { closeCards(session) }
                    }
                }
            },
            topBar = { document ->
                // A search field in a predictive preview must not take focus or open the IME.
                LaunchedEffect(searchOpen, selecting, selected) {
                    if (searchOpen && !selecting && document == null && selected == null) {
                        searchField.edit { selection = TextRange(length) }
                        searchFocus.requestFocus()
                    }
                }
                val layoutToggle: @Composable () -> Unit = {
                    ScanIconButton(
                        if (grid) ScanIcon.LIST else ScanIcon.GRID,
                        stringResource(if (grid) R.string.list_view else R.string.grid_view),
                        { prefs.update { it.copy(homeGrid = !it.homeGrid) } },
                        Modifier.testTag("layout-toggle"), !blocked
                    )
                }
                when {
                    selecting -> ScanTopBar(
                        title = {
                            val count = if (document == null) R.plurals.selected_documents else R.plurals.selected_pages
                            Text(pluralStringResource(count, active.size, active.size),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        navigationIcon = {
                            ScanIconButton(ScanIcon.CLOSE, stringResource(R.string.cancel),
                                { exitSelection() }, Modifier.testTag("selection-close"), !blocked)
                        },
                        actions = {
                            ScanIconButton(
                                if (allSelected) ScanIcon.DESELECT else ScanIcon.SELECT_ALL,
                                stringResource(if (allSelected) R.string.selection_clear_all else R.string.selection_select_all),
                                onClick = {
                                    updateSelection(if (allSelected) active - selectableIds.toSet() else active + selectableIds)
                                },
                                modifier = Modifier.testTag("selection-all"),
                                enabled = !blocked && selectableIds.isNotEmpty()
                            )
                            if (document != null) Box {
                                ScanIconButton(ScanIcon.MORE, stringResource(R.string.more_actions),
                                    { menuId = document.id }, Modifier.testTag("selection-more"), !blocked)
                                DropdownMenu(expanded = menuId == document.id, onDismissRequest = { menuId = null }) {
                                    CardMenuItem(active.isNotEmpty() && !blocked) { menuId = null; openCards() }
                                    val targets = pageInfo.filterNotNull().filter { it.page.id in active }
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.output_original_size)) },
                                        enabled = !blocked && active.isNotEmpty() && targets.size == active.size,
                                        modifier = Modifier.testTag("selection-size"),
                                        onClick = {
                                            menuId = null
                                            vm.sizeRequest = SizeRequest(
                                                document.id, targets.associate { it.page.id to it.revision.id },
                                                onlyUnknown = false,
                                                selectedAspects = targets.map { it.geometry.width.toDouble() / it.geometry.height }
                                            )
                                        }
                                    )
                                }
                            }
                        })
                    else -> SearchTopBarMotion(
                        open = document == null && searchOpen,
                        search = {
                            Row(
                                Modifier.fillMaxSize().padding(horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                ScanIconButton(ScanIcon.BACK, stringResource(R.string.back), {
                                    searchOpen = false
                                    searchField.clearText()
                                }, Modifier.testTag("search-close"))
                                val hint = stringResource(R.string.search)
                                val style = MaterialTheme.typography.bodyLarge
                                // Center the line itself. The standard search decoration reserves
                                // vertical padding for a taller field and clips text at 48dp.
                                BasicTextField(
                                    state = searchField,
                                    modifier = Modifier.weight(1f).fillMaxHeight()
                                        .focusRequester(searchFocus).testTag("document-search-input")
                                        .semantics { contentDescription = hint },
                                    lineLimits = TextFieldLineLimits.SingleLine,
                                    textStyle = style.copy(color = MaterialTheme.colorScheme.onSurface),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                    onKeyboardAction = { focusManager.clearFocus() },
                                    decorator = { inner ->
                                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                                            if (search.isEmpty()) {
                                                Text(hint, Modifier.testTag("home-search-hint").clearAndSetSemantics {},
                                                    style = style, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                            Box(Modifier.fillMaxWidth().testTag("home-search-line")) { inner() }
                                        }
                                    }
                                )
                                if (search.isNotEmpty()) {
                                    ScanIconButton(ScanIcon.CLOSE, stringResource(R.string.clear_search), {
                                        searchField.clearText()
                                    })
                                }
                                layoutToggle()
                            }
                        }
                    ) { searchAnchor ->
                        ScanTopBar(
                            title = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)
                                ) {
                                    if (document == null) {
                                        Image(
                                            painter = painterResource(R.drawable.ic_home_brand_foreground),
                                            contentDescription = null,
                                            modifier = Modifier.size(36.dp).testTag("home-brand-icon")
                                        )
                                        val title = stringResource(R.string.app_name)
                                        val localizedHome = title != stringResource(R.string.international_app_name)
                                        HomeBrandTitle(
                                            title = title,
                                            localized = localizedHome,
                                            modifier = Modifier.testTag("home-brand-title")
                                        )
                                    } else {
                                        Text(document.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            },
                            navigationIcon = { if (document != null) ScanIconButton(ScanIcon.BACK, stringResource(R.string.back), { vm.select(null) }, Modifier.testTag("document-back"), !blocked) },
                            actions = {
                                if (document != null) DocumentMenu(blocked, menuId == document.id, { open -> menuId = document.id.takeIf { open } },
                                    { beginRename(document) }, { askDelete(setOf(document.id), true) },
                                    cards = ::openCards, cardsEnabled = pages.isNotEmpty(),
                                    modifier = Modifier.testTag("document-more"),
                                    size = if (pages.isNotEmpty() && pageInfo.all { it != null }) ({ onlyUnknown = true; sizeOpen = true }) else null)
                                else {
                                    ScanIconButton(ScanIcon.SEARCH, stringResource(R.string.search), { searchOpen = true }, searchAnchor.testTag("search-open"), !blocked)
                                    layoutToggle()
                                    ScanIconButton(ScanIcon.SETTINGS, stringResource(R.string.settings), { homeSettings = true }, Modifier.testTag("settings-open"), !blocked)
                                }
                            })
                    }
                }
            },
            snackbarHost = { SnackbarHost(snack) },
            bottomBar = { document ->
                if (document != null) {
                    val canOutput = !blocked && pages.isNotEmpty() && (!selecting || active.isNotEmpty())
                    val ownBatch = runningBatchJob?.takeIf { it.documentId == document.id }
                    val conflict = if (canOutput && runningBatchJob != null && ownBatch == null)
                        stringResource(R.string.batch_other_document) else null
                    val onConflict: (() -> Unit)? = if (conflict != null) key(document.id, runningBatchJob?.id) {
                        // Leaving this document or finishing the task cancels even a queued hint.
                        var requested by remember { mutableStateOf(false) }
                        if (requested) LaunchedEffect(conflict) {
                            snack.showSnackbar(conflict, withDismissAction = true, duration = SnackbarDuration.Short)
                            requested = false
                        }
                        val request = { requested = true }
                        request
                    } else null
                    BottomAppBar {
                        ScanTool(
                            ScanIcon.AI,
                            stringResource(R.string.editor_tool_ai),
                            {
                                if (ownBatch != null) {
                                    activeBatchJobId = ownBatch.id
                                } else if (runningBatchJob == null) {
                                    batchSheetSelection = ArrayList(active)
                                    batchImportChoice = null
                                    batchSheetOpen = true
                                }
                            },
                            Modifier.weight(1f).testTag("document-ai").semantics {
                                if (conflict != null) stateDescription = conflict
                            },
                            enabled = if (ownBatch != null) !blocked else canOutput && runningBatchJob == null,
                            onDisabledClick = onConflict
                        )
                        ScanTool(ScanIcon.SHARE, stringResource(R.string.output_share),
                            { openShare(listOf(document.id), active) }, Modifier.weight(1f).testTag("document-share"), canOutput)
                        ScanTool(ScanIcon.PRINT, stringResource(R.string.output_print), { openPrint(active) },
                            Modifier.weight(1f).testTag("document-print"), canOutput)
                        if (selecting) {
                            ScanTool(ScanIcon.DELETE, stringResource(R.string.delete), { askDelete(active, false) },
                                Modifier.weight(1f).testTag("selection-delete"), canOutput)
                        } else {
                            ScanTool(ScanIcon.ADD, stringResource(R.string.document_add_pages),
                                { requestTarget = document.id; showAdd = true },
                                Modifier.weight(1f).testTag("document-add"), !blocked, iconTint = MaterialTheme.colorScheme.primary,
                                compactLabel = stringResource(R.string.document_add_compact))
                        }
                    }
                } else {
                    val toolbarProgress = homeControls.value.coerceAtLeast(0f)
                    Box(Modifier.fillMaxWidth().windowInsetsPadding(
                        BottomAppBarDefaults.windowInsets.only(WindowInsetsSides.Bottom)
                    )) {
                        if (toolbarProgress > 0f) {
                            BottomAppBar(
                                modifier = Modifier.testTag("home-selection-toolbar").clipToBounds().layout { measurable, constraints ->
                                    val bar = measurable.measure(constraints)
                                    val height = (bar.height * toolbarProgress).roundToInt()
                                    layout(bar.width, height) { bar.placeRelative(0, 0) }
                                },
                                windowInsets = BottomAppBarDefaults.windowInsets.only(WindowInsetsSides.Horizontal)
                            ) {
                                ScanTool(ScanIcon.SHARE, stringResource(R.string.output_share),
                                    { openShare(sortedDocuments.filter { it.id in active }.map { it.id }) },
                                    Modifier.weight(1f).testTag("home-selection-share"), selecting && active.isNotEmpty() && !blocked)
                                ScanTool(ScanIcon.DELETE, stringResource(R.string.delete), { askDelete(active, true) },
                                    Modifier.weight(1f).testTag("selection-delete"), selecting && active.isNotEmpty() && !blocked)
                            }
                        }
                    }
                }
            },
            floatingActionButton = { document ->
                val fabProgress = -homeControls.value
                if (!blocked && document == null && fabProgress > 0f) {
                    HomeToolbar(
                        modifier = Modifier.graphicsLayer {
                            alpha = fabProgress
                            scaleX = fabProgress
                            scaleY = fabProgress
                        }.testTag("home-fabs"),
                        enabled = !selecting && vm.cardSession.value == null,
                        onImport = { requestTarget = null; showAdd = true },
                        onCards = { vm.cardSession.value = CardSession(null, emptyList()) },
                        onScan = {
                            requestTarget = null
                            if (prefs.settings.scanner == ScannerChoice.GOOGLE) startScanner() else startCamera()
                        }
                    )
                }
            }
        ) { document, padding ->
            Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = ScanSpacing.page)) {
                if (blocked) LinearProgressIndicator(Modifier.fillMaxWidth())
                pausedExternalRequests.firstOrNull()?.let { request ->
                    TextButton(
                        onClick = { vm.externalImports.retry(request) },
                        modifier = Modifier.testTag("retry-external-import")
                    ) {
                        Text(stringResource(R.string.external_import_retry_paused, pausedExternalRequests.size))
                    }
                }
                if (failedCount > 0) Text(stringResource(R.string.failed_imports, failedCount),
                    color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = ScanSpacing.small))
                if (bannerJob != null && (document == null || !selecting)) {
                    BatchStatusBanner(bannerJob, source.batch.liveProgress,
                        onOpen = { activeBatchJobId = bannerJob.id },
                        onDismiss = { acknowledgeResult(bannerJob.id) }, enabled = !selecting)
                }
                val totalRecoverableCount = recoverable.size + actionableBatchJobs.size
                if (document == null && totalRecoverableCount > 0) {
                    FilledTonalButton(onClick = { showRecovery = true }, enabled = !blocked && !selecting,
                        modifier = Modifier.fillMaxWidth().testTag("recover-drafts")) {
                        Text(
                            if (actionableBatchJobs.isNotEmpty()) {
                                stringResource(R.string.recover_center_count, totalRecoverableCount)
                            } else {
                                stringResource(R.string.recover_drafts_count, recoverable.size)
                            }
                        )
                    }
                }
                if (document == null) {
                    if (documents.isNotEmpty()) {
                        // Keep the summary anchored across normal, search and selection modes.
                        if (totalRecoverableCount > 0 || bannerJob != null ||
                            pausedExternalRequests.isNotEmpty() || failedCount > 0) {
                            Spacer(Modifier.height(ScanSpacing.small))
                        }
                        HomeSummary(
                            count = visibleDocuments.size, searching = searchOpen, byName = sortName,
                            expanded = sortOpen, setExpanded = { sortOpen = it }, enabled = !blocked && !selecting,
                            onSort = { byName -> prefs.update { it.copy(homeSortByName = byName) } }
                        )
                    }
                    Spacer(Modifier.height(ScanSpacing.small))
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
                    DocumentList(source, visibleDocuments, blocked, search, grid, homeGrid, homeList, contentPadding, selecting, active, menuId, { menuId = it },
                        select = { if (selecting) toggle(it) else vm.select(it) }, toggle = toggle,
                        rename = ::beginRename, share = { openShare(listOf(it.id)) }, delete = { askDelete(setOf(it.id), true) })
                } else {
                    val sizes = pageInfo.filterNotNull().map { it.geometry.physicalWidthMm to it.geometry.physicalHeightMm }.distinct()
                    val count = stringResource(R.string.page_count, pages.size)
                    val sizeText = when {
                        pageInfo.any { it == null } -> null
                        sizes.size > 1 -> stringResource(R.string.mixed_sizes)
                        else -> sizes.singleOrNull()?.let { (w, h) -> if (w != null && h != null) paperLabel(w, h) else null }
                    }
                    Row(Modifier.fillMaxWidth().padding(vertical = ScanSpacing.small), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (sizeText == null) count else "$count · $sizeText",
                            Modifier.weight(1f).testTag("detail-summary"), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (recoverableScope.isNotEmpty() || recoverableJobsScope.isNotEmpty() || document.draft) {
                            TextButton(
                                onClick = { showRecovery = true },
                                enabled = recoverableScope.isNotEmpty() || recoverableJobsScope.isNotEmpty(),
                                modifier = Modifier.testTag("detail-recover")
                            ) {
                                Text(
                                    if (recoverableJobsScope.isNotEmpty()) stringResource(R.string.recover_center_count, totalRecoverableCount)
                                    else stringResource(R.string.import_draft)
                                )
                            }
                        }
                    }
                    val editorVm: EditorViewModel = viewModel(key = "page-editor")
                    if (detailGrid != null) PageList(source, document, pages, pageInfo, blocked, selecting, active, vm, detailGrid, toggle) { pageId, thumbnail ->
                        captureDetailViewport(document.id, pageId)
                        setEditorPageHint(pages.map { it.id }, pageId)
                        editorImportChoice = null
                        editorSession = UUID.randomUUID().toString()
                        val entry = thumbnail?.let { EditorEntryPreview(editorSession, it) }
                        if (entry != null) motion = EditorImageMotion(pageId, entering = true)
                        editorEntryPreview = entry
                        editorPage = pageId
                        if (entry != null) editorVm.open(pageId, editorSession, initialPageIds = editorPageIds, entryPreview = entry)
                    }
                }
            }
        }
        // Only intercept local modes. A normal detail pop belongs to ScanPageDisplay.
        BackHandler(enabled = output == null && activeBatchJobId == null && cardSession == null && !homeSettings &&
            (selecting || (document == null && (searchOpen || selected != null)) ||
                (document != null && blocked))) { documentBack() }
        BackHandler(enabled = cardSession != null && cardWork.busy) {
            cardWork.back {}
        }
        // A restored selection must never temporarily become an all-pages operation.
        if (batchSheetOpen && document != null &&
            batchSheetSelection.all { id -> pages.any { it.id == id } }) {
            val selectedIds = batchSheetSelection.filter { id -> pages.any { it.id == id } }.toSet()
            val targetPages = if (selectedIds.isEmpty()) pages else pages.filter { it.id in selectedIds }
            val draftIdsInScope = recoverable.filter { it.documentId == document.id }.map { it.pageId }.toSet()
            val draftCountInScope = targetPages.count { it.id in draftIdsInScope }
            val batchStartFailedText = stringResource(R.string.batch_start_failed)
            val batchScaleLimitText = stringResource(R.string.quality_pixel_limit)
            BatchAiSheet(
                source = source,
                totalTargetPages = targetPages.size,
                isSelectionScope = selectedIds.isNotEmpty(),
                draftCountInScope = draftCountInScope,
                hasActiveBatchJob = runningBatchJob != null,
                importChoice = batchImportChoice,
                onChoiceChanged = { choice ->
                    if (batchImportChoice != null) batchImportChoice = choice
                    else source.aiPreferences.setChoice(choice)
                },
                onDismiss = { batchSheetOpen = false; batchImportChoice = null },
                onStartBatch = { params ->
                    batchSheetOpen = false
                    batchImportChoice = null
                    exitSelection()
                    scope.launch {
                        try {
                            val job = source.batch.createJob(
                                documentId = document.id,
                                selectedPageIds = selectedIds.takeIf { it.isNotEmpty() },
                                parameters = params
                            )
                            bannerJobId = job.id
                            val launched = source.batch.launchJobInForeground(activity, job.id)
                            activeBatchJobId = job.id
                            if (launched.isFailure) {
                                snack.showSnackbar(fgsStartFailedText, withDismissAction = true)
                            }
                        } catch (error: com.kitsunescan.engine.ai.InferencePixelLimitException) {
                            snack.showSnackbar(batchScaleLimitText, withDismissAction = true)
                        } catch (_: Exception) {
                            snack.showSnackbar(batchStartFailedText, withDismissAction = true)
                        }
                    }
                }
            )
        }
    }

    // Keep the editor in the same slot during preview and cancellation.
    CompositionLocalProvider(LocalEditorMotion provides motion) {
        Box(Modifier.fillMaxSize()) {
            if (editing == null || motion != null) {
                Box(if (editing == null) Modifier else Modifier.clearAndSetSemantics {}) { DocumentLayer() }
            }
            if (editing != null) {
                val activeSession = editorSession
                val editorVm: EditorViewModel = viewModel(key = "page-editor")
                EditorLayer(motion) {
                    editorInterface.SaveableStateProvider("page-editor") {
                        EditorScreen(
                            pageId = editing,
                            onMotion = { motion = it },
                            session = activeSession,
                            entryPreview = editorEntryPreview?.takeIf { it.session == activeSession },
                            openedByPageTurn = editorOpenedByPageTurn,
                            detailBackRequested = detailBackSession == activeSession,
                            onDetailBackConsumed = {
                                if (detailBackSession == activeSession) detailBackSession = null
                            },
                            initialImportChoice = editorImportChoice,
                            initialPageIds = editorPageIds,
                            initialPagePosition = editorPagePosition,
                            initialPageTotal = editorPageTotal,
                            onInitialHandwritingConsumed = { editorImportChoice = null },
                            hasActiveBatchJob = runningBatchJob != null,
                            close = closeEditor@{ target ->
                                if (editorSession != activeSession || editorPage != editing) return@closeEditor
                                if (detailBackSession == activeSession) detailBackSession = null
                                editorEntryPreview?.clear()
                                editorEntryPreview = null
                                editorImportChoice = null
                                if (target != null) {
                                    val latestPages = editorVm.state.value.pageIds
                                    val knownPages = latestPages.takeIf { target in it } ?: editorPageIds.takeIf { target in it }.orEmpty()
                                    setEditorPageHint(knownPages, target)
                                    editorSession = UUID.randomUUID().toString()
                                } else {
                                    // Internal page turns leave the entry viewport untouched.
                                    detailViewport = detailViewport?.copy(targetPageId = editing)
                                    editorInterface.removeState("page-editor")
                                    clearEditorPageHint()
                                }
                                editorOpenedByPageTurn = target != null
                                motion = null
                                editorPage = target
                            },
                            vm = editorVm
                        )
                    }
                }
            }
        }
    }
}

// Only the document scaffold and its full-page children share this stack.
// Editor, batch and sheet deep links keep their existing owners.
@Composable
private fun DocumentScaffold(
    document: DocumentRow?,
    homePreviews: DocumentPreviews,
    detailPreviews: DocumentPreviews?,
    child: String?,
    onBack: () -> Unit,
    childContent: @Composable (String) -> Unit,
    topBar: @Composable (DocumentRow?) -> Unit,
    snackbarHost: @Composable () -> Unit,
    bottomBar: @Composable (DocumentRow?) -> Unit,
    floatingActionButton: @Composable (DocumentRow?) -> Unit,
    content: @Composable (DocumentRow?, PaddingValues) -> Unit
) {
    // Keep the sampled artwork across detail navigation and predictive back.
    val resources = LocalContext.current.resources
    val documentArtwork by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, resources) {
        value = withContext(Dispatchers.Default) {
            BitmapFactory.decodeResource(resources, R.drawable.home_artwork,
                BitmapFactory.Options().apply { inSampleSize = 2 })?.asImageBitmap()
        }
    }
    // A retained NavEntry must see Room updates (e.g. a rename) without
    // switching its outgoing frame to another document on pop.
    val detailRow = key(document?.id) { rememberUpdatedState(document) }
    val detailKey = document?.let { "detail:" + it.id }
    val pages = listOfNotNull("home", detailKey, child)
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        ScanPageDisplay(pages, onBack) { key ->
            NavEntry(key) {
                if (key == "home" || key.startsWith("detail:")) {
                    val row = if (key == "home") null else detailRow.value
                    val previews = if (key == "home") homePreviews else detailPreviews
                    CompositionLocalProvider(LocalDocumentPreviews provides previews) {
                        Scaffold(
                            topBar = { topBar(row) },
                            snackbarHost = { if (key == pages.last()) snackbarHost() },
                            bottomBar = { bottomBar(row) },
                            floatingActionButtonPosition = FabPosition.Center,
                            floatingActionButton = { floatingActionButton(row) }
                        ) { padding ->
                            // Both routes use the full viewport, before applying their different bar insets.
                            DocumentBackdrop(documentArtwork, LocalUiPreferences.current.settings.frost,
                                Modifier.testTag("document-artwork")) {
                                content(row, padding)
                            }
                        }
                    }
                } else CompositionLocalProvider(LocalDocumentArtwork provides documentArtwork) { childContent(key) }
            }
        }
    }
}

internal val LocalDocumentPreviews = staticCompositionLocalOf<DocumentPreviews?> { null }

private fun formatSize(value: Double) = java.text.DecimalFormat("0.##").format(value)

private fun paperLabel(width: Double, height: Double): String {
    val paper = Paper.entries.firstOrNull {
        (kotlin.math.abs(it.mm.width - width) < .05 && kotlin.math.abs(it.mm.height - height) < .05) ||
            (kotlin.math.abs(it.mm.height - width) < .05 && kotlin.math.abs(it.mm.width - height) < .05)
    }
    return paper?.name?.replace('_', ' ') ?: "${formatSize(width)} × ${formatSize(height)} mm"
}

@Composable
private fun CardMenuItem(enabled: Boolean, open: () -> Unit) {
    DropdownMenuItem(text = { Text(stringResource(R.string.card_layout_title)) }, onClick = open,
        enabled = enabled, modifier = Modifier.testTag("card-layout-open"))
}

@Composable
private fun DocumentMenu(blocked: Boolean, open: Boolean, setOpen: (Boolean) -> Unit, rename: () -> Unit, delete: () -> Unit, size: (() -> Unit)? = null, share: (() -> Unit)? = null, shareEnabled: Boolean = true, modifier: Modifier = Modifier,
    cards: (() -> Unit)? = null, cardsEnabled: Boolean = false) {
    Box {
        ScanIconButton(ScanIcon.MORE, stringResource(R.string.more_actions), { setOpen(true) }, modifier, !blocked)
        DropdownMenu(expanded = open, onDismissRequest = { setOpen(false) }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.rename)) }, onClick = { setOpen(false); rename() })
            if (share != null) DropdownMenuItem(text = { Text(stringResource(R.string.output_share)) },
                onClick = { setOpen(false); share() }, enabled = shareEnabled, modifier = Modifier.testTag("card-share"))
            if (cards != null) CardMenuItem(cardsEnabled && !blocked) { setOpen(false); cards() }
            if (size != null) DropdownMenuItem(text = { Text(stringResource(R.string.output_original_size)) }, onClick = { setOpen(false); size() })
            DropdownMenuItem(text = { Text(stringResource(R.string.delete)) }, onClick = { setOpen(false); delete() })
        }
    }
}

@Composable
private fun HomeSummary(
    count: Int, searching: Boolean, byName: Boolean, expanded: Boolean,
    setExpanded: (Boolean) -> Unit, enabled: Boolean, onSort: (Boolean) -> Unit
) {
    val label = if (searching) R.plurals.home_matches else R.plurals.home_documents
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().testTag("home-summary"), verticalAlignment = Alignment.CenterVertically) {
        Text(pluralStringResource(label, count, count),
            Modifier.weight(1f).padding(end = ScanSpacing.small).testTag("home-count"),
            style = MaterialTheme.typography.bodySmall, color = color)
        val sortColor = if (enabled) color else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        Box {
            // Compose expands the touch target around the compact label. Leave the
            // space below it outside the scrolling content so cards cannot overlap it.
            Row(
                Modifier.testTag("sort-open")
                    .clickable(enabled = enabled, role = Role.Button,
                        onClickLabel = stringResource(R.string.sort_documents)) { setExpanded(true) }
                    .heightIn(min = 32.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(if (byName) R.string.sort_name else R.string.sort_recent),
                    style = MaterialTheme.typography.bodySmall, color = sortColor)
                Icon(painterResource(ScanIcon.EXPAND_MORE.drawable), contentDescription = null,
                    modifier = Modifier.size(18.dp), tint = sortColor)
            }
            DropdownMenu(expanded = enabled && expanded, onDismissRequest = { setExpanded(false) }) {
                listOf(false to R.string.sort_recent, true to R.string.sort_name).forEach { (value, title) ->
                    DropdownMenuItem(
                        text = { Text(stringResource(title)) },
                        modifier = Modifier.testTag(if (value) "home-name" else "home-recent")
                            .semantics { selected = byName == value },
                        trailingIcon = { if (byName == value) ScanGlyph(ScanIcon.CHECK) },
                        onClick = {
                            setExpanded(false)
                            onSort(value)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun DocumentList(data: ScanData, documents: List<DocumentRow>, blocked: Boolean,
    search: String, grid: Boolean, gridState: LazyGridState, listState: LazyListState,
    contentPadding: PaddingValues, selecting: Boolean, active: Set<String>, menuId: String?, setMenu: (String?) -> Unit,
    select: (String) -> Unit, toggle: (String) -> Unit, rename: (DocumentRow) -> Unit, share: (DocumentRow) -> Unit, delete: (DocumentRow) -> Unit) {
    if (documents.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
                ScanGlyph(ScanIcon.IMAGES, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(if (search.isBlank()) R.string.empty_documents else R.string.no_search_results))
            }
        }
    } else if (grid) {
        LazyVerticalGrid(columns = GridCells.Adaptive(144.dp), state = gridState, contentPadding = contentPadding,
            horizontalArrangement = Arrangement.spacedBy(ScanSpacing.grid), verticalArrangement = Arrangement.spacedBy(ScanSpacing.grid),
            modifier = Modifier.testTag("documents-grid").frostMask()) {
            items(documents, key = { it.id }) { doc -> DocumentCard(data, doc, blocked, doc.id in active, selecting, true, menuId == doc.id, { open -> setMenu(doc.id.takeIf { open }) }, { select(doc.id) }, { toggle(doc.id) }, { rename(doc) }, { share(doc) }, { delete(doc) }) }
        }
    } else {
        LazyColumn(state = listState, contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(ScanSpacing.small), modifier = Modifier.testTag("documents-list").frostMask()) {
            items(documents, key = { it.id }) { doc -> DocumentCard(data, doc, blocked, doc.id in active, selecting, false, menuId == doc.id, { open -> setMenu(doc.id.takeIf { open }) }, { select(doc.id) }, { toggle(doc.id) }, { rename(doc) }, { share(doc) }, { delete(doc) }) }
        }
    }
}

@Composable
private fun DocumentCard(data: ScanData, doc: DocumentRow, blocked: Boolean, checked: Boolean,
    selecting: Boolean, grid: Boolean, menuOpen: Boolean, setMenuOpen: (Boolean) -> Unit, click: () -> Unit, longClick: () -> Unit, rename: () -> Unit, share: () -> Unit, delete: () -> Unit) {
    val previews = LocalDocumentPreviews.current
    val summary = previews?.covers?.value?.get(doc.id)
    Card(modifier = Modifier.fillMaxWidth().testTag("document-" + doc.id)
        .semantics { if (selecting) selected = checked }
        .combinedClickable(enabled = !blocked, onClick = click, onLongClick = longClick),
        shape = MaterialTheme.shapes.medium,
        border = if (checked) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer.copy(
                alpha = if (checked) 1f else LocalCardOpacity.current
            ),
            contentColor = MaterialTheme.colorScheme.onSurface
        )) {
        val cover: @Composable (Modifier) -> Unit = { modifier ->
            val first = summary?.page
            if (first != null) PageThumbnail(data, first, modifier)
            else Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) { ScanGlyph(ScanIcon.IMAGES) }
        }
        val metadata: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier.padding(start = 12.dp, top = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(doc.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(doc.modifiedAt)) + " · " + stringResource(R.string.page_count, summary?.pageCount ?: 0),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (doc.draft) Text(stringResource(R.string.import_draft), style = MaterialTheme.typography.labelSmall)
            }
        }
        if (grid) Column {
            cover(Modifier.fillMaxWidth().height(132.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                metadata(Modifier.weight(1f))
                if (selecting) Checkbox(checked, { click() }, enabled = !blocked) else DocumentMenu(blocked, menuOpen, setMenuOpen, rename, delete, share = share, shareEnabled = summary != null, modifier = Modifier.testTag("card-menu-${doc.id}"))
            }
        } else Row(verticalAlignment = Alignment.CenterVertically) {
            cover(Modifier.width(88.dp).height(112.dp))
            metadata(Modifier.weight(1f))
            if (selecting) Checkbox(checked, { click() }, enabled = !blocked) else DocumentMenu(blocked, menuOpen, setMenuOpen, rename, delete, share = share, shareEnabled = summary != null, modifier = Modifier.testTag("card-menu-${doc.id}"))
        }
    }
}

@Composable
private fun DeleteConfirmation(count: Int, dismiss: () -> Unit, confirm: () -> Unit) {
    ScanDialog(onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.delete)) },
        text = { Text(stringResource(R.string.delete_confirm, count)) },
        confirmButton = { ScanDialogAction(ScanDialogActionRole.Destructive, onClick = confirm) { Text(stringResource(R.string.delete)) } },
        dismissButton = { ScanDialogAction(ScanDialogActionRole.Secondary, onClick = dismiss) { Text(stringResource(R.string.cancel)) } })
}

internal data class PageThumbnailState(val raster: PageThumbnailRaster? = null, val failed: Boolean = false)

@Composable
internal fun rememberPageThumbnail(data: ScanData, page: PageRow): PageThumbnailState {
    val previews = LocalDocumentPreviews.current
    val expected = when {
        previews == null -> remember(data, page.id) {
            data.documents.observeHead(page.id)
        }.collectAsStateWithLifecycle(null).value
        previews.detail != null -> previews.detail.value?.heads?.get(page.id)
        else -> previews.covers.value[page.documentId]?.head?.takeIf { it.pageId == page.id }
    }
    val fromHome = previews != null && previews.detail == null
    var thumbnail by remember(data, page, expected, fromHome) {
        mutableStateOf(PageThumbnailState(expected?.let { previews?.cache?.get(page, it, fromHome) }))
    }
    LaunchedEffect(data, page, expected, fromHome) {
        if (expected == null) return@LaunchedEffect
        if (thumbnail.raster != null) {
            ThumbnailTestHooks.onLoad?.invoke(page.id, true)
            ThumbnailTestHooks.onEvent?.invoke(page.id, expected.revisionId, ThumbnailLoadEvent.MEMORY_HIT)
            return@LaunchedEffect
        }
        try {
            val loaded = data.thumbnails.loadThumbnail(page, expected)
            previews?.cache?.put(loaded.raster, fromHome)
            thumbnail = PageThumbnailState(loaded.raster)
            ThumbnailTestHooks.onLoad?.invoke(page.id, false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            thumbnail = PageThumbnailState(failed = true)
        }
    }
    return thumbnail
}

@Composable
internal fun PageThumbnail(data: ScanData, page: PageRow, modifier: Modifier) =
    PageThumbnail(rememberPageThumbnail(data, page), modifier)

@Composable
internal fun PageThumbnail(
    thumbnail: PageThumbnailState, modifier: Modifier,
    background: Color = MaterialTheme.colorScheme.surfaceContainerHigh
) {
    Box(modifier.background(background), contentAlignment = Alignment.Center) {
        val image = thumbnail.raster
        if (image != null) Image(image.bitmap.asImageBitmap(), contentDescription = stringResource(R.string.preview),
            modifier = Modifier.fillMaxSize().padding(6.dp).drawWithContent {
                drawContent()
                if (size.width > 0f && size.height > 0f) image.drawn = true
            }, contentScale = ContentScale.Fit)
        else if (thumbnail.failed) Text(stringResource(R.string.preview_failed), color = MaterialTheme.colorScheme.onSurfaceVariant)
        else CircularProgressIndicator(Modifier.size(24.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeToolbar(
    modifier: Modifier, enabled: Boolean, onImport: () -> Unit, onCards: () -> Unit, onScan: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val round = androidx.compose.foundation.shape.CircleShape
    Surface(modifier, shape = round, color = colors.surfaceContainerHigh.copy(alpha = .94f),
        shadowElevation = 6.dp) {
        Row(Modifier.padding(6.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            @Composable
            fun action(label: Int, icon: Int, tag: String, primary: Boolean, click: () -> Unit) {
                val name = stringResource(label)
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                    tooltip = { PlainTooltip { Text(name) } },
                    state = rememberTooltipState()
                ) {
                    Surface(onClick = click, enabled = enabled, shape = round,
                        modifier = Modifier.size(48.dp).testTag(tag).semantics { role = Role.Button },
                        color = if (primary) colors.primary else Color.Transparent,
                        contentColor = if (primary) colors.onPrimary else colors.onSurface) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(painterResource(icon), name, Modifier.size(24.dp))
                        }
                    }
                }
            }
            action(R.string.home_import, ScanIcon.IMAGES.drawable, "import-sources", false, onImport)
            action(R.string.home_cards, R.drawable.ic_home_card, "home-cards", false, onCards)
            action(R.string.scan, ScanIcon.SCAN.drawable, "home-scan", true, onScan)
        }
    }
}

/** One capsule for the entire transition and the resting field, centered in the app bar. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchTopBarMotion(
    open: Boolean,
    search: @Composable () -> Unit,
    normal: @Composable (Modifier) -> Unit
) {
    val progress by animateFloatAsState(
        if (open) 1f else 0f, tween(if (open) 300 else 250), label = "Home search"
    )
    var anchorX by remember { mutableStateOf<Float?>(null) }
    var originX by remember { mutableFloatStateOf(0f) }
    val color = MaterialTheme.colorScheme.surfaceContainerHigh
    // Outgoing controls must not receive taps or duplicate the layout toggle in accessibility.
    fun layer(active: Boolean) = if (active) Modifier else Modifier
        .clearAndSetSemantics {}
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }

    Box(Modifier.fillMaxWidth()) {
        if (!open || progress < .4f) {
            Box(layer(!open).graphicsLayer { alpha = (1f - progress / .4f).coerceIn(0f, 1f) }) {
                normal(Modifier.onGloballyPositioned {
                    anchorX = it.positionInRoot().x + it.size.width / 2f
                })
            }
        }
        if (open || progress > 0f) {
            Box(
                Modifier.fillMaxWidth().windowInsetsPadding(TopAppBarDefaults.windowInsets)
                    .height(TopAppBarDefaults.TopAppBarExpandedHeight)
                    .padding(horizontal = ScanSpacing.page),
                contentAlignment = Alignment.Center
            ) {
                Box(Modifier.fillMaxWidth().height(48.dp).onGloballyPositioned {
                    originX = it.positionInRoot().x
                }) {
                    // Resize the background alone. Text and touch targets always use the final bounds.
                    Spacer(Modifier.matchParentSize()
                        .layout { measurable, constraints ->
                            val t = progress
                            val w = constraints.maxWidth
                            val h = constraints.maxHeight
                            val d = minOf(40.dp.roundToPx(), w, h)
                            val width = d + ((w - d) * t).roundToInt()
                            val height = d + ((h - d) * t).roundToInt()
                            val start = anchorX?.minus(originX) ?: (w / 2f)
                            val x = ((start - d / 2f) * (1f - t)).roundToInt()
                            val capsule = measurable.measure(Constraints.fixed(width, height))
                            layout(w, h) { capsule.place(x, (h - height) / 2) }
                        }
                        .graphicsLayer { alpha = (progress / .35f).coerceIn(0f, 1f) }
                        .background(color, CircleShape)
                        .testTag("home-search-capsule"))
                    if (open || progress > .65f) {
                        Box(layer(open).graphicsLayer {
                            alpha = ((progress - .65f) / .35f).coerceIn(0f, 1f)
                        }) { search() }
                    }
                }
            }
        }
    }
}
