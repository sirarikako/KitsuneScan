package com.kitsunescan.feature.documents

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import com.kitsunescan.engine.output.Paper
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import java.text.DateFormat
import java.util.Date
import com.kitsunescan.feature.output.PhysicalSizeDialog
import com.kitsunescan.core.data.RenderSnapshot
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clipToBounds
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
import com.kitsunescan.feature.batch.BatchProgressScreen
import com.kitsunescan.feature.batch.RecoveryCenterDialog
import com.kitsunescan.feature.settings.SettingsScreen
import com.kitsunescan.feature.settings.SettingsStart
import com.kitsunescan.feature.editor.EditorScreen
import com.kitsunescan.feature.output.OutputScreen
import com.kitsunescan.feature.output.ShareContent
import com.kitsunescan.feature.output.ShareController
import com.kitsunescan.feature.output.ShareSheet
import com.kitsunescan.feature.output.loadShareContent
import com.kitsunescan.feature.output.text
import com.kitsunescan.engine.renderer.RenderSpec
import com.kitsunescan.core.data.BatchJobStatus
import com.kitsunescan.core.data.DocumentRow
import com.kitsunescan.core.data.PageRow
import com.kitsunescan.core.data.ScanData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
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
    var settingsStart by rememberSaveable { mutableStateOf<String?>(null) }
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
            vm.import(requestTarget, listOf(uri), "IMAGE", cameraFile = file, binarizeInitially = true)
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
            else vm.import(requestTarget, uris, "IMAGE", binarizeInitially = true)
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
    var editorPage by rememberSaveable { mutableStateOf<String?>(null) }
    var editorSession by rememberSaveable { mutableStateOf("") }
    var editorInitialAi by rememberSaveable { mutableStateOf(false) }
    var editorInitialBinarization by rememberSaveable { mutableStateOf(true) }
    var showRecovery by rememberSaveable { mutableStateOf(false) }
    var batchSheetOpen by rememberSaveable { mutableStateOf(false) }
    var batchAutoBinarizationChoice by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var batchSheetSelection by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var activeBatchJobId by rememberSaveable { mutableStateOf<String?>(null) }
    val recoverable by remember(source) { source.documents.observeRecoverableDrafts() }.collectAsStateWithLifecycle(emptyList())
    val activeOrInterruptedJobs by remember(source) { source.batch.observeActiveOrInterruptedJobs() }.collectAsStateWithLifecycle(emptyList())
    val runningBatchJob = remember(activeOrInterruptedJobs) {
        activeOrInterruptedJobs.firstOrNull {
            it.status == BatchJobStatus.RUNNING || it.status == BatchJobStatus.QUEUED
        }
    }
    val actionableBatchJobs = remember(activeOrInterruptedJobs) {
        activeOrInterruptedJobs.filter {
            it.status == BatchJobStatus.PAUSED_INTERRUPTED ||
                it.status == BatchJobStatus.PARTIAL_FAILED ||
                it.status == BatchJobStatus.FAILED
        }
    }
    val fgsStartFailedText = stringResource(R.string.batch_fgs_start_failed)
    var outputMode by rememberSaveable { mutableIntStateOf(-1) }
    var outputSelection by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var outputDocuments by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var shareDocuments by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var shareSelection by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    // null is browse mode. An empty list keeps selection mode active with zero targets.
    var chosen by rememberSaveable(selected) { mutableStateOf<ArrayList<String>?>(null) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
    var renameId by rememberSaveable { mutableStateOf<String?>(null) }
    var renameText by rememberSaveable { mutableStateOf("") }
    var deleteIds by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var deleteDocument by rememberSaveable { mutableStateOf(false) }
    var sizeOpen by rememberSaveable { mutableStateOf(false) }
    var onlyUnknown by rememberSaveable { mutableStateOf(true) }
    var sortOpen by remember { mutableStateOf(false) }
    var menuId by remember { mutableStateOf<String?>(null) }
    val sizeRequest by vm.pendingSize.collectAsStateWithLifecycle()
    fun canNavigate() = lifecycleState == Lifecycle.State.RESUMED && !busy && !externalBusy &&
        settingsStart == null && editorPage == null && activeBatchJobId == null && outputMode < 0 && shareDocuments.isEmpty() &&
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
                search = ""
                vm.importExternal(nextExternal)
            }
        }
    }
    val grid = prefs.settings.homeGrid
    val sortName = prefs.settings.homeSortByName
    val editorInterface = rememberSaveableStateHolder()
    val activeSettingsStart = settingsStart?.let { SettingsStart.valueOf(it) }
    if (activeSettingsStart != null) {
        SettingsScreen(activity, start = activeSettingsStart) { settingsStart = null }
        return
    }
    val viewingBatchJob = activeBatchJobId
    if (viewingBatchJob != null) {
        BatchProgressScreen(
            activity = activity,
            source = source,
            jobId = viewingBatchJob,
            onClose = { activeBatchJobId = null }
        )
        return
    }
    val outputDocument = if (outputDocuments.isEmpty()) document
        else documents.firstOrNull { it.id == outputDocuments.first() }
    if (outputMode >= 0 && outputDocument != null) {
        OutputScreen(activity, source, outputDocument, outputSelection.toSet().takeIf { it.isNotEmpty() },
            outputMode == 1, documentIds = outputDocuments.toList().takeIf { it.isNotEmpty() }) {
            outputMode = -1
            outputDocuments = arrayListOf()
        }
        return
    }
    val editing = editorPage
    if (editing != null) {
        val activeSession = editorSession
        editorInterface.SaveableStateProvider(activeSession) {
            EditorScreen(
                pageId = editing,
                session = activeSession,
                initialAutoBinarization = editorInitialBinarization.takeIf { editorInitialAi },
                onInitialHandwritingConsumed = { editorInitialAi = false },
                hasActiveBatchJob = runningBatchJob != null,
                close = { target ->
                    editorInterface.removeState(activeSession)
                    editorInitialAi = false
                    if (target != null) editorSession = UUID.randomUUID().toString()
                    editorPage = target
                },
                openSettings = { start -> settingsStart = start.name },
                vm = viewModel(key = "page-editor")
            )
        }
        return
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
                vm.select(item.documentId)
                showRecovery = false
                editorInitialAi = false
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
                    if (source.batch.prepareResume(job.id)) {
                        val launched = source.batch.launchJobInForeground(activity, job.id)
                        if (launched.isFailure) {
                            snack.showSnackbar(fgsStartFailedText)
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
            text = { OutlinedTextField(renameText, { renameText = it }, singleLine = true) },
            confirmButton = { ScanDialogAction(ScanDialogActionRole.Primary, enabled = renameText.isNotBlank(), onClick = {
                renameId?.let { vm.rename(it, renameText) }; renameId = null
            }) { Text(stringResource(R.string.save)) } },
            dismissButton = { ScanDialogAction(ScanDialogActionRole.Neutral, onClick = { renameId = null }) { Text(stringResource(R.string.cancel)) } })
    }

    val pages = key(document?.id) {
        val current by remember(source, document?.id) {
            document?.let { source.documents.observePages(it.id) } ?: flowOf(emptyList<PageRow>())
        }.collectAsStateWithLifecycle(emptyList())
        current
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
            editorInitialBinarization = handoff.initialBinarization
            editorInitialAi = true
            editorSession = UUID.randomUUID().toString()
            editorPage = handoff.pageIds.single()
        } else {
            chosen = ArrayList(handoff.pageIds)
            batchSheetSelection = ArrayList(handoff.pageIds)
            batchAutoBinarizationChoice = handoff.initialBinarization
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
    fun toggle(id: String) = updateSelection(if (id in active) active - id else active + id)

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
            snack.showSnackbar(galleryMessage)
            vm.share.acknowledgeNotice(notice)
        }
    }
    val shareState by vm.share.state.collectAsStateWithLifecycle()
    LaunchedEffect(shareState.handoff, shareState.close, lifecycleState) {
        if (lifecycleState != Lifecycle.State.RESUMED || shareDocuments.isEmpty()) return@LaunchedEffect
        if (shareState.close) closeShare()
        vm.share.takeHandoff()?.let { handoff ->
            try {
                activity.startActivity(Intent.createChooser(handoff.intent, null))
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
    fun openPrint(ids: Set<String>) {
        outputDocuments = arrayListOf()
        outputSelection = ArrayList(ids)
        outputMode = 1
    }
    fun askDelete(ids: Set<String>, docs: Boolean) {
        deleteIds = ArrayList(ids); deleteDocument = docs
    }
    fun beginRename(doc: DocumentRow) { renameText = doc.name; renameId = doc.id }
    BackHandler(enabled = selecting || (document == null && searchOpen) || selected != null) {
        // Only the close button dismisses selection. Dialogs handle their own back events.
        if (!blocked && !selecting) when {
            document == null && searchOpen -> { searchOpen = false; search = "" }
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
        PhysicalSizeDialog(null, null, stringResource(R.string.output_original_size), { vm.sizeRequest = null }) { size ->
            vm.sizeRequest = null
            vm.setSizes(request, size)
        }
    }
    val searchFocus = remember { FocusRequester() }
    LaunchedEffect(searchOpen, selecting, document?.id) {
        if (searchOpen && !selecting && document == null) searchFocus.requestFocus()
    }
    Scaffold(
        topBar = {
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
                        TextButton(
                            onClick = {
                                updateSelection(if (allSelected) active - selectableIds.toSet() else active + selectableIds)
                            },
                            modifier = Modifier.testTag("selection-all"),
                            enabled = !blocked && selectableIds.isNotEmpty()
                        ) {
                            Text(stringResource(if (allSelected) R.string.selection_clear_all else R.string.selection_select_all))
                        }
                    })
                document == null && searchOpen -> SearchBar(
                    inputField = {
                        SearchBarDefaults.InputField(query = search, onQueryChange = { search = it },
                            onSearch = { focusManager.clearFocus() }, expanded = false, onExpandedChange = {},
                            placeholder = { Text(stringResource(R.string.search)) },
                            leadingIcon = { ScanIconButton(ScanIcon.BACK, stringResource(R.string.back), { searchOpen = false; search = "" }, Modifier.testTag("search-close")) },
                            trailingIcon = { if (search.isNotEmpty()) ScanIconButton(ScanIcon.CLOSE, stringResource(R.string.clear_search), { search = "" }) },
                            modifier = Modifier.focusRequester(searchFocus).testTag("document-search-input"))
                    }, expanded = false, onExpandedChange = {},
                    modifier = Modifier.statusBarsPadding().fillMaxWidth().padding(horizontal = ScanSpacing.page)) {}
                else -> ScanTopBar(
                    title = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)
                        ) {
                            if (document == null) {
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
                            }
                            Text(document?.name ?: stringResource(R.string.app_name), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    navigationIcon = { if (document != null) ScanIconButton(ScanIcon.BACK, stringResource(R.string.back), { vm.select(null) }, Modifier.testTag("document-back"), !blocked) },
                    actions = {
                        if (document != null) DocumentMenu(blocked, menuId == document.id, { open -> menuId = document.id.takeIf { open } },
                            { beginRename(document) }, { askDelete(setOf(document.id), true) },
                            size = if (pages.isNotEmpty() && pageInfo.all { it != null }) ({ onlyUnknown = true; sizeOpen = true }) else null)
                        else {
                            ScanIconButton(ScanIcon.SEARCH, stringResource(R.string.search), { searchOpen = true }, Modifier.testTag("search-open"), !blocked)
                            ScanIconButton(ScanIcon.SETTINGS, stringResource(R.string.settings), { settingsStart = SettingsStart.HOME.name }, Modifier.testTag("settings-open"), !blocked)
                        }
                    })
            }
        },
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            if (document != null) {
                val canOutput = !blocked && pages.isNotEmpty() && (!selecting || active.isNotEmpty())
                BottomAppBar {
                    ScanTool(
                        ScanIcon.AI,
                        stringResource(R.string.editor_tool_ai),
                        {
                            batchSheetSelection = ArrayList(active)
                            batchAutoBinarizationChoice = null
                            batchSheetOpen = true
                        },
                        Modifier.weight(1f).testTag("document-ai"),
                        canOutput && runningBatchJob == null
                    )
                    ScanTool(ScanIcon.SHARE, stringResource(R.string.output_share),
                        { openShare(listOf(document.id), active) }, Modifier.weight(1f).testTag("document-share"), canOutput)
                    ScanTool(ScanIcon.PRINT, stringResource(R.string.output_print), { openPrint(active) },
                        Modifier.weight(1f).testTag("document-print"), canOutput)
                    if (selecting) {
                        ScanTool(ScanIcon.DELETE, stringResource(R.string.delete), { askDelete(active, false) },
                            Modifier.weight(1f).testTag("selection-delete"), canOutput)
                    } else {
                        BoxWithConstraints(Modifier.weight(1f)) {
                            val full = stringResource(R.string.document_add_pages)
                            val width = rememberTextMeasurer().measure(full, MaterialTheme.typography.labelMedium).size.width
                            // ScanTool reserves 2 dp on each side of the label.
                            val compact = width > constraints.maxWidth - with(androidx.compose.ui.platform.LocalDensity.current) { 4.dp.roundToPx() }
                            val label = if (compact) stringResource(R.string.document_add_compact) else full
                            ScanTool(ScanIcon.ADD, label, { requestTarget = document.id; showAdd = true },
                                Modifier.testTag("document-add").semantics {
                                    if (label != full) contentDescription = full
                                }, !blocked, emphasized = true)
                        }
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
        floatingActionButton = {
            val fabProgress = -homeControls.value
            if (!blocked && document == null && fabProgress > 0f) {
                Row(
                    modifier = Modifier.graphicsLayer {
                        alpha = fabProgress
                        scaleX = fabProgress
                        scaleY = fabProgress
                    }.testTag("home-fabs"),
                    horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SmallFloatingActionButton(onClick = {
                        if (!selecting) { requestTarget = null; showAdd = true }
                    }, modifier = Modifier.minimumInteractiveComponentSize().testTag("import-sources")) {
                        ScanGlyph(ScanIcon.IMAGES, stringResource(R.string.import_sources))
                    }
                    ExtendedFloatingActionButton(onClick = {
                        if (!selecting) {
                            requestTarget = null
                            if (prefs.settings.scanner == ScannerChoice.GOOGLE) startScanner() else startCamera()
                        }
                    }, text = { Text(stringResource(R.string.scan)) }, icon = { ScanGlyph(ScanIcon.SCAN) })
                }
            }
        }
    ) { padding ->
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
            if (runningBatchJob != null && !selecting) {
                FilledTonalButton(
                    onClick = { activeBatchJobId = runningBatchJob.id },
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
            val totalRecoverableCount = recoverableScope.size + recoverableJobsScope.size
            if (document == null && totalRecoverableCount > 0 && !selecting) {
                FilledTonalButton(onClick = { showRecovery = true }, enabled = !blocked,
                    modifier = Modifier.fillMaxWidth().testTag("recover-drafts")) {
                    Text(
                        if (recoverableJobsScope.isNotEmpty()) {
                            stringResource(R.string.recover_center_count, totalRecoverableCount)
                        } else {
                            stringResource(R.string.recover_drafts_count, recoverableScope.size)
                        }
                    )
                }
            }
            if (document == null) {
                Row(Modifier.fillMaxWidth().heightIn(min = ScanSpacing.touch), horizontalArrangement = Arrangement.End) {
                    if (!selecting) {
                        Box {
                            ScanIconButton(ScanIcon.SORT, stringResource(R.string.sort_documents), { sortOpen = true }, Modifier.testTag("sort-open"))
                            DropdownMenu(expanded = sortOpen, onDismissRequest = { sortOpen = false }) {
                                listOf(false to R.string.sort_recent, true to R.string.sort_name).forEach { (byName, label) ->
                                    DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = {
                                        prefs.update { it.copy(homeSortByName = byName) }
                                        sortOpen = false
                                    },
                                        leadingIcon = { if (sortName == byName) ScanGlyph(ScanIcon.CHECK) })
                                }
                            }
                        }
                        ScanIconButton(
                            if (grid) ScanIcon.LIST else ScanIcon.GRID,
                            stringResource(if (grid) R.string.list_view else R.string.grid_view),
                            { prefs.update { it.copy(homeGrid = !it.homeGrid) } },
                            Modifier.testTag("layout-toggle")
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
                DocumentList(source, visibleDocuments, blocked, search, grid, contentPadding, selecting, active, menuId, { menuId = it },
                    select = { if (selecting) toggle(it) else vm.select(it) }, toggle = ::toggle,
                    rename = ::beginRename, share = { openShare(listOf(it.id)) }, delete = { askDelete(setOf(it.id), true) })
            } else {
                val sizes = pageInfo.filterNotNull().map { it.geometry.physicalWidthMm to it.geometry.physicalHeightMm }.distinct()
                val sizeText = when {
                    pages.isEmpty() || pageInfo.any { it == null } -> stringResource(R.string.output_unknown)
                    sizes.size > 1 -> stringResource(R.string.mixed_sizes)
                    sizes.singleOrNull()?.first == null -> stringResource(R.string.output_unknown)
                    else -> sizes.single().let { (w,h) -> paperLabel(w!!, h!!) }
                }
                Row(Modifier.fillMaxWidth().padding(vertical = ScanSpacing.grid), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.page_count, pages.size) + " · " + sizeText,
                        Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                    } else if (!blocked) {
                        ScanGlyph(ScanIcon.CHECK, tint = MaterialTheme.colorScheme.primary)
                        Text(stringResource(R.string.document_saved), style = MaterialTheme.typography.bodySmall)
                    }
                }
                PageList(source, document, pages, pageInfo, blocked, selecting, active, vm, ::toggle) { pageId ->
                    editorInitialAi = false
                    editorSession = UUID.randomUUID().toString(); editorPage = pageId
                }
            }
        }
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
            autoBinarizationChoice = batchAutoBinarizationChoice,
            onBinarizationChanged = { enabled ->
                if (batchAutoBinarizationChoice != null) batchAutoBinarizationChoice = enabled
                else source.aiPreferences.setBinarizationEnabled(enabled)
            },
            onDismiss = { batchSheetOpen = false; batchAutoBinarizationChoice = null },
            onOpenSettings = { start -> settingsStart = start.name },
            onStartBatch = { params ->
                batchSheetOpen = false
                batchAutoBinarizationChoice = null
                exitSelection()
                scope.launch {
                    try {
                        val job = source.batch.createJob(
                            documentId = document.id,
                            selectedPageIds = selectedIds.takeIf { it.isNotEmpty() },
                            parameters = params
                        )
                        val launched = source.batch.launchJobInForeground(activity, job.id)
                        activeBatchJobId = job.id
                        if (launched.isFailure) {
                            snack.showSnackbar(fgsStartFailedText)
                        }
                    } catch (error: com.kitsunescan.engine.ai.InferencePixelLimitException) {
                        snack.showSnackbar(batchScaleLimitText)
                    } catch (_: Exception) {
                        snack.showSnackbar(batchStartFailedText)
                    }
                }
            }
        )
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

@Composable
private fun DocumentMenu(blocked: Boolean, open: Boolean, setOpen: (Boolean) -> Unit, rename: () -> Unit, delete: () -> Unit, size: (() -> Unit)? = null, share: (() -> Unit)? = null, shareEnabled: Boolean = true, modifier: Modifier = Modifier) {
    Box {
        ScanIconButton(ScanIcon.MORE, stringResource(R.string.more_actions), { setOpen(true) }, modifier, !blocked)
        DropdownMenu(expanded = open, onDismissRequest = { setOpen(false) }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.rename)) }, onClick = { setOpen(false); rename() })
            if (share != null) DropdownMenuItem(text = { Text(stringResource(R.string.output_share)) },
                onClick = { setOpen(false); share() }, enabled = shareEnabled, modifier = Modifier.testTag("card-share"))
            if (size != null) DropdownMenuItem(text = { Text(stringResource(R.string.output_original_size)) }, onClick = { setOpen(false); size() })
            DropdownMenuItem(text = { Text(stringResource(R.string.delete)) }, onClick = { setOpen(false); delete() })
        }
    }
}

@Composable
private fun DocumentList(data: ScanData, documents: List<DocumentRow>, blocked: Boolean,
    search: String, grid: Boolean, contentPadding: PaddingValues, selecting: Boolean, active: Set<String>, menuId: String?, setMenu: (String?) -> Unit,
    select: (String) -> Unit, toggle: (String) -> Unit, rename: (DocumentRow) -> Unit, share: (DocumentRow) -> Unit, delete: (DocumentRow) -> Unit) {
    if (documents.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
                ScanGlyph(ScanIcon.IMAGES, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(if (search.isBlank()) R.string.empty_documents else R.string.no_search_results))
            }
        }
    } else if (grid) {
        LazyVerticalGrid(columns = GridCells.Adaptive(144.dp), contentPadding = contentPadding,
            horizontalArrangement = Arrangement.spacedBy(ScanSpacing.grid), verticalArrangement = Arrangement.spacedBy(ScanSpacing.grid),
            modifier = Modifier.testTag("documents-grid")) {
            items(documents, key = { it.id }) { doc -> DocumentCard(data, doc, blocked, doc.id in active, selecting, true, menuId == doc.id, { open -> setMenu(doc.id.takeIf { open }) }, { select(doc.id) }, { toggle(doc.id) }, { rename(doc) }, { share(doc) }, { delete(doc) }) }
        }
    } else {
        LazyColumn(contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(ScanSpacing.small), modifier = Modifier.testTag("documents-list")) {
            items(documents, key = { it.id }) { doc -> DocumentCard(data, doc, blocked, doc.id in active, selecting, false, menuId == doc.id, { open -> setMenu(doc.id.takeIf { open }) }, { select(doc.id) }, { toggle(doc.id) }, { rename(doc) }, { share(doc) }, { delete(doc) }) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DocumentCard(data: ScanData, doc: DocumentRow, blocked: Boolean, checked: Boolean,
    selecting: Boolean, grid: Boolean, menuOpen: Boolean, setMenuOpen: (Boolean) -> Unit, click: () -> Unit, longClick: () -> Unit, rename: () -> Unit, share: () -> Unit, delete: () -> Unit) {
    val pages by remember(data, doc.id) { data.documents.observePages(doc.id) }.collectAsStateWithLifecycle(emptyList())
    Card(modifier = Modifier.fillMaxWidth().testTag("document-" + doc.id)
        .semantics { if (selecting) selected = checked }
        .combinedClickable(enabled = !blocked, onClick = click, onLongClick = longClick),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = if (checked) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer)) {
        val cover: @Composable (Modifier) -> Unit = { modifier ->
            val first = pages.firstOrNull()
            if (first != null) PageThumbnail(data, first, modifier)
            else Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) { ScanGlyph(ScanIcon.IMAGES) }
        }
        val metadata: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier.padding(start = 12.dp, top = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(doc.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(doc.modifiedAt)) + " · " + stringResource(R.string.page_count, pages.size),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (doc.draft) Text(stringResource(R.string.import_draft), style = MaterialTheme.typography.labelSmall)
            }
        }
        if (grid) Column {
            cover(Modifier.fillMaxWidth().height(132.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                metadata(Modifier.weight(1f))
                if (selecting) Checkbox(checked, { click() }, enabled = !blocked) else DocumentMenu(blocked, menuOpen, setMenuOpen, rename, delete, share = share, shareEnabled = pages.isNotEmpty(), modifier = Modifier.testTag("card-menu-${doc.id}"))
            }
        } else Row(verticalAlignment = Alignment.CenterVertically) {
            cover(Modifier.width(88.dp).height(112.dp))
            metadata(Modifier.weight(1f))
            if (selecting) Checkbox(checked, { click() }, enabled = !blocked) else DocumentMenu(blocked, menuOpen, setMenuOpen, rename, delete, share = share, shareEnabled = pages.isNotEmpty(), modifier = Modifier.testTag("card-menu-${doc.id}"))
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ColumnScope.PageList(data: ScanData, document: DocumentRow, pages: List<PageRow>,
    info: List<RenderSnapshot?>, blocked: Boolean, selecting: Boolean, active: Set<String>, vm: DocumentsViewModel,
    toggle: (String) -> Unit, edit: (String) -> Unit) {
    val state = rememberLazyGridState()
    var dragging by remember(document.id) { mutableStateOf<String?>(null) }
    var pointer by remember { mutableStateOf(Offset.Zero) }
    var target by remember { mutableStateOf<String?>(null) }
    val handles = remember(document.id) { mutableMapOf<String, Rect>() }
    var gridOrigin by remember { mutableStateOf(Offset.Zero) }
    val latestPages by rememberUpdatedState(pages)
    val latestBlocked by rememberUpdatedState(blocked || selecting)
    fun updateTarget() {
        target = state.layoutInfo.visibleItemsInfo.minByOrNull {
            val center = Offset(it.offset.x + it.size.width / 2f, it.offset.y + it.size.height / 2f)
            (center - pointer).getDistance()
        }?.key as? String
    }
    LaunchedEffect(dragging) {
        while (dragging != null) {
            val layout = state.layoutInfo
            val band = (layout.viewportEndOffset - layout.viewportStartOffset) * .12f
            val delta = when {
                pointer.y < layout.viewportStartOffset + band -> -12f
                pointer.y > layout.viewportEndOffset - band -> 12f
                else -> 0f
            }
            if (delta != 0f) { state.scrollBy(delta); updateTarget() }
            delay(16)
        }
    }
    LazyVerticalGrid(columns = GridCells.Adaptive(144.dp), state = state, modifier = Modifier.weight(1f).testTag("pages-grid")
            .onGloballyPositioned { gridOrigin = it.positionInRoot() }
            .pointerInput(document.id) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    if (latestBlocked || latestPages.size < 2) return@awaitEachGesture
                    val item = state.layoutInfo.visibleItemsInfo.firstOrNull { item ->
                        handles[item.key.toString()]?.contains(down.position + gridOrigin) == true
                    } ?: return@awaitEachGesture
                    val pageId = item.key as String
                    val origin = Offset(item.offset.x + item.size.width / 2f, item.offset.y + item.size.height / 2f)
                    var started = false
                    var released = false
                    val expected = latestPages.map { it.id }
                    try {
                        while (true) {
                            val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) { released = true; break }
                            if (latestBlocked || latestPages.map { it.id } != expected) break
                            val delta = change.position - down.position
                            if (!started && delta.getDistance() > viewConfiguration.touchSlop) {
                                started = true
                                dragging = pageId
                            }
                            if (started) {
                                change.consume()
                                pointer = origin + delta
                                updateTarget()
                            }
                        }
                        val destination = target
                        if (started && released && destination != null && destination != pageId && !latestBlocked)
                            vm.reorder(document.id, pageId, destination, expected)
                    } finally {
                        dragging = null
                        target = null
                    }
                }
            },
        contentPadding = PaddingValues(bottom = ScanSpacing.grid),
        horizontalArrangement = Arrangement.spacedBy(ScanSpacing.grid), verticalArrangement = Arrangement.spacedBy(ScanSpacing.grid)) {
        items(pages, key = { it.id }) { page ->
            val index = pages.indexOf(page)
            val canReorder = !blocked && !selecting && pages.size > 1
            val up = stringResource(R.string.action_move_up)
            val down = stringResource(R.string.action_move_down)
            val dragLabel = stringResource(R.string.drag_reorder)
            Card(shape = MaterialTheme.shapes.medium, colors = CardDefaults.cardColors(
                containerColor = if (page.id in active || (dragging != null && target == page.id)) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer),
                modifier = Modifier.fillMaxWidth().semantics {
                    if (selecting) selected = page.id in active
                    if (canReorder) customActions = buildList {
                        if (index > 0) add(CustomAccessibilityAction(up) { vm.move(document.id, page.id, -1); true })
                        if (index < pages.lastIndex) add(CustomAccessibilityAction(down) { vm.move(document.id, page.id, 1); true })
                    }
                }) {
                Box(Modifier.fillMaxWidth().testTag("page-" + page.id).combinedClickable(enabled = !blocked,
                    onClick = { if (selecting) toggle(page.id) else edit(page.id) },
                    onLongClick = { toggle(page.id) })) {
                    PageThumbnail(data, page, Modifier.fillMaxWidth().height(160.dp))
                }
                Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (selecting) Checkbox(page.id in active, { toggle(page.id) }, enabled = !blocked)
                    Text(stringResource(R.string.page_number, index + 1), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    val backend = info.getOrNull(index)?.restoration?.actualBackend
                    if (backend != null && backend != "MOCK")
                        ScanGlyph(ScanIcon.AI, stringResource(R.string.restored_page), tint = MaterialTheme.colorScheme.primary)
                    if (canReorder) Box(Modifier.size(ScanSpacing.touch).testTag("drag-" + page.id)
                        .semantics { contentDescription = dragLabel }
                        .onGloballyPositioned { handles[page.id] = it.boundsInRoot() }, contentAlignment = Alignment.Center) { ScanGlyph(ScanIcon.DRAG) }
                }
            }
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
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        val image = bitmap
        if (image != null) Image(image.asImageBitmap(), contentDescription = stringResource(R.string.preview),
            modifier = Modifier.fillMaxSize().padding(6.dp), contentScale = ContentScale.Fit)
        else if (failed) Text(stringResource(R.string.preview_failed), color = MaterialTheme.colorScheme.onSurfaceVariant)
        else CircularProgressIndicator(Modifier.size(24.dp))
    }
}
