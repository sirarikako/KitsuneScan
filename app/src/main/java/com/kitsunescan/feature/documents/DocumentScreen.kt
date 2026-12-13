package com.kitsunescan.feature.documents

import com.kitsunescan.engine.ai.ProcessingChoice
import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalFocusManager
import kotlinx.coroutines.flow.flowOf
import com.kitsunescan.feature.output.PhysicalSizeDialog
import com.kitsunescan.core.data.RenderSnapshot
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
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
import com.kitsunescan.feature.output.startShareChooser
import com.kitsunescan.feature.output.text
import com.kitsunescan.core.data.BatchJobStatus
import com.kitsunescan.core.data.DocumentRow
import com.kitsunescan.core.data.PageRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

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
    val scrollRegistry = rememberDocumentScrollRegistry()
    LaunchedEffect(loadedDocuments) {
        val current = loadedDocuments ?: return@LaunchedEffect
        scrollRegistry.pruneDocuments(current.mapTo(mutableSetOf()) { it.id })
    }
    val document = documents.firstOrNull { it.id == selected }
    val pending by remember(source) { source.importer.observeImports() }.collectAsStateWithLifecycle(emptyList())
    val failedCount = pending.count { it.error != null }
    var editorPage by rememberSaveable { mutableStateOf<String?>(null) }
    var editorSession by rememberSaveable { mutableStateOf("") }
    var editorTrigger by rememberSaveable { mutableStateOf(NavigationTrigger.RESTORED.name) }
    var editorImportChoice by rememberSaveable { mutableStateOf<ProcessingChoice?>(null) }
    var showRecovery by rememberSaveable { mutableStateOf(false) }
    var batchSheetOpen by rememberSaveable { mutableStateOf(false) }
    var batchImportChoice by rememberSaveable { mutableStateOf<ProcessingChoice?>(null) }
    var batchSheetSelection by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var activeBatchJobId by rememberSaveable { mutableStateOf<String?>(null) }
    var batchTrigger by rememberSaveable { mutableStateOf(NavigationTrigger.RESTORED.name) }
    val batchSnapshots = remember { com.kitsunescan.feature.batch.BatchUiSnapshotCache() }
    var batchLaunching by remember { mutableStateOf(false) }
    var batchNotice by remember { mutableStateOf<String?>(null) }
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
                if (job != null) {
                    batchTrigger = NavigationTrigger.NOTIFICATION.name
                    activeBatchJobId = pendingJobId
                }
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
    val viewingBatchJob = activeBatchJobId
    val outputDocument = if (outputDocuments.isEmpty()) document
        else documents.firstOrNull { it.id == outputDocuments.first() }
    val editing = editorPage
    val destination: DocumentDestination = when {
        activeSettingsStart != null -> DocumentDestination.Settings(
            start = activeSettingsStart,
            returnToEditor = editing != null,
            returnDocumentId = document?.id
        )
        viewingBatchJob != null -> DocumentDestination.Batch(
            jobId = viewingBatchJob,
            sourceDocumentId = document?.id,
            trigger = runCatching { NavigationTrigger.valueOf(batchTrigger) }.getOrDefault(NavigationTrigger.RESTORED)
        )
        outputMode >= 0 && outputDocument != null -> DocumentDestination.Output(
            documentId = outputDocument.id,
            printFirst = outputMode == 1,
            selectedPages = outputSelection.toList(),
            documentIds = outputDocuments.toList(),
            sourceDocumentId = document?.id
        )
        editing != null -> DocumentDestination.Editor(
            pageId = editing,
            sessionId = editorSession,
            sourceDocumentId = document?.id,
            trigger = runCatching { NavigationTrigger.valueOf(editorTrigger) }.getOrDefault(NavigationTrigger.RESTORED)
        )
        document != null -> DocumentDestination.Detail(document.id)
        else -> DocumentDestination.Home
    }
    val isBrowserDestination = destination is DocumentDestination.Home || destination is DocumentDestination.Detail
    val recoverableScope = recoverable.filter { document == null || it.documentId == document.id }
    val recoverableJobsScope = actionableBatchJobs.filter { document == null || it.documentId == document.id }
    if (isBrowserDestination && showRecovery && recoverableScope.isEmpty() && recoverableJobsScope.isEmpty()) {
        LaunchedEffect(Unit) { showRecovery = false }
    }
    if (isBrowserDestination && showRecovery && (recoverableScope.isNotEmpty() || recoverableJobsScope.isNotEmpty())) {
        RecoveryCenterDialog(
            drafts = recoverableScope,
            jobs = recoverableJobsScope,
            onDismiss = { showRecovery = false },
            onOpenDraft = { item ->
                vm.select(item.documentId)
                showRecovery = false
                editorImportChoice = null
                editorTrigger = NavigationTrigger.RECOVERY.name
                editorSession = UUID.randomUUID().toString()
                editorPage = item.pageId
            },
            onOpenJob = { job ->
                showRecovery = false
                batchTrigger = NavigationTrigger.RECOVERY.name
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
                    batchTrigger = NavigationTrigger.RECOVERY.name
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
    if (isBrowserDestination && renameId != null) {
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
            editorImportChoice = handoff.choice
            editorTrigger = NavigationTrigger.POST_SCAN_HANDOFF.name
            editorSession = UUID.randomUUID().toString()
            editorPage = handoff.pageIds.single()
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
                activity.startShareChooser(handoff.intent)
                closeShare()
            } catch (error: Exception) {
                vm.share.launchFailed(handoff, error)
            }
        }
    }
    if (isBrowserDestination && shareDocuments.isNotEmpty()) {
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
    // Keep the last rendered detail snapshot so an outgoing S04->S01 transition stays populated.
    var lastDetailVisual by remember { mutableStateOf<DetailVisualSnapshot?>(null) }
    if (document != null) {
        SideEffect {
            lastDetailVisual = DetailVisualSnapshot(document, pages, pageInfo)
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
    BackHandler(enabled = isBrowserDestination && (selecting || (document == null && searchOpen) || selected != null)) {
        if (!blocked) when {
            selecting -> exitSelection()
            document == null && searchOpen -> { searchOpen = false; search = "" }
            else -> vm.select(null)
        }
    }
    if (isBrowserDestination && deleteIds.isNotEmpty()) DeleteConfirmation(deleteIds.size, { deleteIds = arrayListOf() }, {
        if (deleteDocument) vm.deleteDocuments(deleteIds.toSet())
        else document?.let { vm.deletePages(it.id, deleteIds.toSet()) }
        if (selecting) updateSelection(emptyList())
        deleteIds = arrayListOf()
    })
    if (isBrowserDestination && sizeOpen && document != null && pageInfo.all { it != null }) {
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
    if (isBrowserDestination) {
        sizeRequest?.let { request ->
            PhysicalSizeDialog(null, null, stringResource(R.string.output_original_size), { vm.sizeRequest = null }) { size ->
                vm.sizeRequest = null
                vm.setSizes(request, size)
            }
        }
    }
    val thumbnailRegistry = remember { ThumbnailBoundsRegistry() }
    val sharedTransition = remember { SharedImageTransitionController() }
    var editorExitSnapshot by remember { mutableStateOf<EditorExitVisualSnapshot?>(null) }
    val editorCanvasTone = com.kitsunescan.core.designsystem.LocalCanvasTone.current.color
    val editorSurfaceColor = MaterialTheme.colorScheme.surface
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    LaunchedEffect(selected, configuration.orientation, configuration.screenWidthDp, configuration.screenHeightDp) {
        thumbnailRegistry.clear()
        sharedTransition.clearFlight()
        editorExitSnapshot = null
    }
    LaunchedEffect(destination, document?.id) {
        val detailId = (destination as? DocumentDestination.Detail)?.documentId ?: return@LaunchedEffect
        val gridState = scrollRegistry.detailGridState(detailId)
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? String }.toSet() }
            .collect { visibleIds ->
                if (visibleIds.isNotEmpty()) {
                    thumbnailRegistry.retainOnly(visibleIds)
                }
            }
    }
    DisposableEffect(sharedTransition, thumbnailRegistry) {
        onDispose {
            sharedTransition.clearAll()
            thumbnailRegistry.clear()
            editorExitSnapshot = null
        }
    }

    CompositionLocalProvider(
        LocalThumbnailBoundsRegistry provides thumbnailRegistry,
        LocalSharedImageTransition provides sharedTransition
    ) {
        DocumentNavigationHost(
            destination = destination,
            sharedImageOpenReady = sharedTransition.activeFlight?.direction == SharedImageDirection.OPEN,
            sharedImageCloseReady = sharedTransition.activeFlight?.direction == SharedImageDirection.CLOSE,
            sharedHandoffActive = sharedTransition.isHandoffActive,
            editorExitSnapshot = editorExitSnapshot,
            onTransitionStateChanged = { _, _, kind, progress ->
                if (progress >= 1f && kind == PageTransitionKind.NONE && editorExitSnapshot != null) {
                    editorExitSnapshot = null
                }
            },
            overlay = { _, _, _, _ ->
                SharedImageOverlay(sharedTransition)
            }
        ) { dest, interactionEnabled ->
            when (dest) {
                is DocumentDestination.Home -> {
                    DocumentHomeScreen(
                        source = source,
                        visibleDocuments = visibleDocuments,
                        sortedDocuments = sortedDocuments,
                        grid = grid,
                        sortName = sortName,
                        gridState = scrollRegistry.homeGridState,
                        listState = scrollRegistry.homeListState,
                        coverRegistry = scrollRegistry.coverRegistry,
                        blocked = blocked,
                        interactionEnabled = interactionEnabled,
                        selecting = if (document == null) selecting else false,
                        active = if (document == null) active else emptySet(),
                        selectableIds = if (document == null) selectableIds else emptyList(),
                        allSelected = if (document == null) allSelected else false,
                        homeControls = homeControls,
                        searchOpen = searchOpen,
                        search = search,
                        sortOpen = if (interactionEnabled) sortOpen else false,
                        menuId = if (interactionEnabled) menuId else null,
                        snack = snack,
                        pausedExternalRequests = pausedExternalRequests,
                        failedCount = failedCount,
                        runningBatchJob = runningBatchJob,
                        recoverableCount = recoverable.size + actionableBatchJobs.size,
                        hasRecoverableJobs = actionableBatchJobs.isNotEmpty(),
                        onRetryExternal = vm.externalImports::retry,
                        onOpenBatchJob = { jobId ->
                            batchTrigger = NavigationTrigger.USER_TAP.name
                            activeBatchJobId = jobId
                        },
                        onOpenRecovery = { showRecovery = true },
                        onExitSelection = ::exitSelection,
                        onUpdateSelection = ::updateSelection,
                        onSearchOpenChange = { searchOpen = it },
                        onSearchChange = { search = it },
                        onSortOpenChange = { sortOpen = it },
                        onSortByNameChange = { byName -> prefs.update { it.copy(homeSortByName = byName) } },
                        onToggleGrid = { prefs.update { it.copy(homeGrid = !it.homeGrid) } },
                        onOpenSettings = { settingsStart = SettingsStart.HOME.name },
                        onMenuIdChange = { menuId = it },
                        onSelectDocument = vm::select,
                        onToggleSelection = toggle,
                        onRenameDocument = ::beginRename,
                        onShareDocuments = { openShare(it) },
                        onDeleteDocuments = { askDelete(it, true) },
                        onOpenAddSources = { requestTarget = null; showAdd = true },
                        onStartPrimaryScan = {
                            requestTarget = null
                            if (prefs.settings.scanner == ScannerChoice.GOOGLE) startScanner() else startCamera()
                        }
                    )
                }
                is DocumentDestination.Detail -> {
                    val liveDoc = document?.takeIf { it.id == dest.documentId }
                    val cachedDetail = lastDetailVisual?.takeIf { it.document.id == dest.documentId }
                    val detailDoc = liveDoc ?: documents.firstOrNull { it.id == dest.documentId } ?: cachedDetail?.document
                    if (detailDoc != null) {
                        val detailPages = if (liveDoc != null) pages else cachedDetail?.pages.orEmpty()
                        val detailPageInfo = if (liveDoc != null) pageInfo else cachedDetail?.pageInfo.orEmpty()
                        val detailRecoverable = recoverable.filter { it.documentId == detailDoc.id }
                        val detailRecoverableJobs = actionableBatchJobs.filter { it.documentId == detailDoc.id }
                        DocumentDetailScreen(
                            source = source,
                            document = detailDoc,
                            pages = detailPages,
                            pageInfo = detailPageInfo,
                            gridState = scrollRegistry.detailGridState(detailDoc.id),
                            blocked = blocked,
                            interactionEnabled = interactionEnabled,
                            selecting = if (liveDoc != null) selecting else false,
                            active = if (liveDoc != null) active else emptySet(),
                            selectableIds = if (liveDoc != null) selectableIds else emptyList(),
                            allSelected = if (liveDoc != null) allSelected else false,
                            menuId = if (interactionEnabled) menuId else null,
                            snack = snack,
                            pausedExternalRequests = pausedExternalRequests,
                            failedCount = failedCount,
                            runningBatchJob = runningBatchJob,
                            recoverableCount = detailRecoverable.size + detailRecoverableJobs.size,
                            hasRecoverableJobs = detailRecoverableJobs.isNotEmpty(),
                            hasRecoverableDrafts = detailRecoverable.isNotEmpty(),
                            vm = vm,
                            onRetryExternal = vm.externalImports::retry,
                            onOpenBatchJob = { jobId ->
                                batchTrigger = NavigationTrigger.USER_TAP.name
                                activeBatchJobId = jobId
                            },
                            onOpenRecovery = { showRecovery = true },
                            onBack = { vm.select(null) },
                            onExitSelection = ::exitSelection,
                            onUpdateSelection = ::updateSelection,
                            onMenuIdChange = { menuId = it },
                            onRenameDocument = ::beginRename,
                            onDeleteDocument = { askDelete(it, true) },
                            onOpenOriginalSize = { onlyUnknown = true; sizeOpen = true },
                            onOpenBatchSheet = { selectedIds ->
                                batchSheetSelection = ArrayList(selectedIds)
                                batchImportChoice = null
                                batchSheetOpen = true
                            },
                            onSharePages = { selectedIds -> openShare(listOf(detailDoc.id), selectedIds) },
                            onPrintPages = ::openPrint,
                            onDeletePages = { selectedIds -> askDelete(selectedIds, false) },
                            onAddPages = { requestTarget = detailDoc.id; showAdd = true },
                            onToggleSelection = toggle,
                            onEditPage = { pageId ->
                                val nextSession = UUID.randomUUID().toString()
                                val anchor = thumbnailRegistry.get(pageId)
                                val borrowed = anchor?.bitmap?.takeUnless { it.isRecycled }
                                    ?: source.thumbnails.peekLastKnown(pageId)?.second
                                if (anchor != null && borrowed != null && !anchor.imageRect.isEmpty) {
                                    sharedTransition.beginOpen(
                                        pageId = pageId,
                                        bitmap = borrowed,
                                        sourceRect = anchor.imageRect,
                                        documentId = detailDoc.id,
                                        editorSessionId = nextSession,
                                        sourceRevisionId = anchor.revisionId
                                    )
                                } else {
                                    sharedTransition.clearFlight()
                                }
                                editorImportChoice = null
                                editorTrigger = NavigationTrigger.USER_TAP.name
                                editorSession = nextSession
                                editorPage = pageId
                            }
                        )
                    }
                }
                is DocumentDestination.Editor -> {
                    editorInterface.SaveableStateProvider(dest.sessionId) {
                        EditorScreen(
                            pageId = dest.pageId,
                            session = dest.sessionId,
                            initialImportChoice = editorImportChoice,
                            onInitialHandwritingConsumed = { editorImportChoice = null },
                            hasActiveBatchJob = runningBatchJob != null,
                            interactionEnabled = interactionEnabled,
                            onExitOutcome = { outcome ->
                                // Re-verify post-return target geometry against a fresh layout epoch.
                                val nextEpoch = thumbnailRegistry.advanceEpoch()
                                val sourceRect = sharedTransition.lastEditorImageRect
                                val samePage = sharedTransition.lastEditorPageId == outcome.pageId
                                val committedRev = outcome.committedRevisionId
                                val formalBitmap = outcome.formalBitmap?.takeUnless { it.isRecycled }
                                    ?: committedRev?.let { rev ->
                                        source.thumbnails.peek(outcome.pageId, rev)
                                    }
                                // Seed the 512px formal thumbnail cache on saved commit (downscaled, never raw 1440px).
                                val seededThumb = if (outcome.saved && committedRev != null && formalBitmap != null) {
                                    source.thumbnails.putFormalDownscaled(
                                        pageId = outcome.pageId,
                                        revisionId = committedRev,
                                        formalBitmap = formalBitmap,
                                        generation = outcome.committedGeneration
                                    )
                                } else null
                                val formalThumbReady = seededThumb != null ||
                                    (committedRev != null && source.thumbnails.peek(outcome.pageId, committedRev) != null)

                                editorExitSnapshot = EditorExitVisualSnapshot(
                                    pageId = outcome.pageId,
                                    bitmap = formalBitmap,
                                    imageRect = sourceRect.takeIf { samePage },
                                    canvasTone = editorCanvasTone,
                                    surfaceColor = editorSurfaceColor,
                                    zoomed = sharedTransition.lastEditorZoomed
                                )
                                // Require the returning Detail grid to publish a fresh post-return anchor at nextEpoch.
                                if (!sharedTransition.lastEditorZoomed && samePage && sourceRect != null &&
                                    formalBitmap != null && document != null
                                ) {
                                    sharedTransition.beginClose(
                                        pageId = outcome.pageId,
                                        bitmap = formalBitmap,
                                        sourceRect = sourceRect,
                                        documentId = document.id,
                                        committedRevisionId = committedRev,
                                        minAnchorEpoch = nextEpoch,
                                        verifiedTargetRect = null,
                                        targetReady = formalThumbReady
                                    )
                                } else {
                                    sharedTransition.clearFlight()
                                }
                            },
                            close = { target ->
                                editorInterface.removeState(dest.sessionId)
                                editorImportChoice = null
                                if (target != null) {
                                    sharedTransition.clearFlight()
                                    editorSession = UUID.randomUUID().toString()
                                }
                                editorPage = target
                            },
                            openSettings = { start -> settingsStart = start.name },
                            vm = viewModel(key = "page-editor")
                        )
                    }
                }
            is DocumentDestination.Batch -> {
                val seededJob = runningBatchJob?.takeIf { it.id == dest.jobId }
                    ?: actionableBatchJobs.firstOrNull { it.id == dest.jobId }
                BatchProgressScreen(
                    activity = activity,
                    source = source,
                    jobId = dest.jobId,
                    interactionEnabled = interactionEnabled,
                    snapshotCache = batchSnapshots,
                    initialJob = seededJob,
                    initialNotice = batchNotice,
                    onNoticeConsumed = { batchNotice = null },
                    onPrepareClose = { closingJob, closingItems ->
                        val docId = closingJob?.documentId
                        if (docId != null && docId == document?.id) {
                            val completedIds = closingItems
                                .filter { it.status == com.kitsunescan.core.data.BatchItemStatus.COMPLETED }
                                .mapTo(mutableSetOf()) { it.pageId }
                            if (completedIds.isNotEmpty()) {
                                val gridState = scrollRegistry.detailGridState(docId)
                                val visibleKeys = gridState.layoutInfo.visibleItemsInfo
                                    .mapNotNull { it.key as? String }
                                    .toSet()
                                val docPages = pages
                                val windowIds = if (visibleKeys.isNotEmpty()) {
                                    val indices = docPages.indices.filter { docPages[it].id in visibleKeys }
                                    val minIdx = ((indices.minOrNull() ?: 0) - 2).coerceAtLeast(0)
                                    val maxIdx = ((indices.maxOrNull() ?: 0) + 2).coerceAtMost(docPages.lastIndex)
                                    (minIdx..maxIdx).map { docPages[it].id }.filter { it in completedIds }
                                } else {
                                    docPages.take(6).map { it.id }.filter { it in completedIds }
                                }
                                if (windowIds.isNotEmpty()) {
                                    kotlinx.coroutines.withTimeoutOrNull(220L) {
                                        kotlinx.coroutines.coroutineScope {
                                            for (pageId in windowIds) {
                                                launch(kotlinx.coroutines.Dispatchers.IO) {
                                                    runCatching {
                                                        val head = source.documents.head(pageId)
                                                        source.thumbnails.load(
                                                            pageId = pageId,
                                                            revisionId = head.revisionId,
                                                            generation = head.generation
                                                        ) {
                                                            source.renderer.render(
                                                                source.documents.renderSnapshot(pageId, head.revisionId),
                                                                com.kitsunescan.core.imaging.PageThumbnailCache.DEFAULT_SPEC
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    },
                    onClose = { activeBatchJobId = null }
                )
            }
            is DocumentDestination.Output -> {
                val outDoc = documents.firstOrNull { it.id == dest.documentId } ?: outputDocument
                if (outDoc != null) {
                    OutputScreen(
                        activity = activity,
                        data = source,
                        document = outDoc,
                        selected = dest.selectedPages.toSet().takeIf { it.isNotEmpty() },
                        printFirst = dest.printFirst,
                        documentIds = dest.documentIds.takeIf { it.isNotEmpty() },
                        interactionEnabled = interactionEnabled
                    ) {
                        outputMode = -1
                        outputDocuments = arrayListOf()
                    }
                }
            }
            is DocumentDestination.Settings -> {
                SettingsScreen(
                    activity = activity,
                    start = dest.start,
                    interactionEnabled = interactionEnabled
                ) {
                    settingsStart = null
                }
            }
        }
    }
    }

    // A restored selection must never temporarily become an all-pages operation.
    if (isBrowserDestination && batchSheetOpen && document != null &&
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
            launching = batchLaunching,
            importChoice = batchImportChoice,
            onChoiceChanged = { choice ->
                if (batchImportChoice != null) batchImportChoice = choice
                else source.aiPreferences.setChoice(choice)
            },
            onDismiss = {
                if (!batchLaunching) {
                    batchSheetOpen = false
                    batchImportChoice = null
                }
            },
            onOpenSettings = { start -> if (!batchLaunching) settingsStart = start.name },
            onStartBatch = { params ->
                if (batchLaunching) return@BatchAiSheet
                batchLaunching = true
                scope.launch {
                    try {
                        val job = source.batch.createJob(
                            documentId = document.id,
                            selectedPageIds = selectedIds.takeIf { it.isNotEmpty() },
                            parameters = params
                        )
                        val initialItems = runCatching { source.batch.getItems(job.id) }.getOrDefault(emptyList())
                        val launched = source.batch.launchJobInForeground(activity, job.id)
                        val latestJob = runCatching { source.batch.getJob(job.id) }.getOrNull() ?: job
                        batchSnapshots.update(latestJob, initialItems)
                        // Coordinate S11 collapse, multi-selection exit, and S12 vertical expand together
                        // so S04 does not flash between S11 dismissal and S12 entry.
                        batchTrigger = NavigationTrigger.USER_TAP.name
                        if (launched.isFailure) {
                            batchNotice = fgsStartFailedText
                        }
                        activeBatchJobId = job.id
                        batchSheetOpen = false
                        batchImportChoice = null
                        exitSelection()
                    } catch (error: com.kitsunescan.engine.ai.InferencePixelLimitException) {
                        batchSheetOpen = false
                        batchImportChoice = null
                        snack.showSnackbar(batchScaleLimitText)
                    } catch (_: Exception) {
                        batchSheetOpen = false
                        batchImportChoice = null
                        snack.showSnackbar(batchStartFailedText)
                    } finally {
                        batchLaunching = false
                    }
                }
            }
        )
    }
}

private data class DetailVisualSnapshot(
    val document: DocumentRow,
    val pages: List<PageRow>,
    val pageInfo: List<RenderSnapshot?>
)

@Composable
private fun DeleteConfirmation(count: Int, dismiss: () -> Unit, confirm: () -> Unit) {
    ScanDialog(onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.delete)) },
        text = { Text(stringResource(R.string.delete_confirm, count)) },
        confirmButton = { ScanDialogAction(ScanDialogActionRole.Destructive, onClick = confirm) { Text(stringResource(R.string.delete)) } },
        dismissButton = { ScanDialogAction(ScanDialogActionRole.Secondary, onClick = dismiss) { Text(stringResource(R.string.cancel)) } })
}
