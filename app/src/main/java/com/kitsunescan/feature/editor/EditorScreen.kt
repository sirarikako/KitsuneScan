package com.kitsunescan.feature.editor

import com.kitsunescan.engine.ai.ProcessingChoice
import androidx.activity.compose.BackHandler
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.output.MmSize
import com.kitsunescan.feature.output.PhysicalSizeDialog
import com.kitsunescan.feature.settings.SettingsStart

@Composable
fun EditorScreen(
    pageId: String,
    session: String,
    close: (String?) -> Unit,
    openSettings: (SettingsStart) -> Unit = {},
    vm: EditorViewModel,
    initialImportChoice: ProcessingChoice? = null,
    hasActiveBatchJob: Boolean = false,
    interactionEnabled: Boolean = true,
    onExitOutcome: (EditorExitOutcome) -> Unit = {},
    onInitialHandwritingConsumed: () -> Unit = {}
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val compareState = rememberSaveableStateHolder()
    LaunchedEffect(pageId, session) { vm.open(pageId, session, initialImportChoice) }
    val controller = com.kitsunescan.feature.documents.LocalSharedImageTransition.current
    val opening = controller?.activeFlight?.takeIf { it.editorSessionId == session && it.pageId == pageId }
    var pendingBack by remember(session) { mutableStateOf(false) }
    if (state.sessionId != session || state.pageId != pageId) {
        BackHandler(enabled = interactionEnabled) { pendingBack = true }
        return
    }
    LaunchedEffect(opening?.nonce, state.previewFailed) {
        if (state.previewFailed && opening != null) controller?.markDegraded(opening.nonce)
    }
    // Consume only after this session has finished initialization. A retained VM
    // keeps the pending request through rotation; restored navigation cannot replay it.
    SideEffect {
        if (initialImportChoice != null && state.initialHandwritingHandledSession == session) {
            onInitialHandwritingConsumed()
        }
    }
    var destination by rememberSaveable(session) { mutableStateOf<String?>(null) }
    val exit = com.kitsunescan.feature.documents.LocalEditorExit.current
    fun finishEditor(save: Boolean) {
        exit?.frozen = true
        vm.finish(save)
        if (!vm.state.value.busy && !vm.state.value.closed) exit?.frozen = false
    }
    SideEffect {
        if (state.closed) exit?.frozen = true
        else if (!state.busy && state.error) exit?.frozen = false
    }
    LaunchedEffect(state.closed) {
        if (state.closed && vm.state.value.closed) {
            if (destination == null) {
                vm.state.value.exitOutcome?.let(onExitOutcome)
            }
            vm.releaseExitOutcome(session)
            close(destination)
        }
    }
    if (state.closed) return
    var askExit by rememberSaveable(session) { mutableStateOf(false) }
    val workspace = state.workspace
    var sizeOpen by rememberSaveable(session) { mutableStateOf(false) }
    val snapshot = state.snapshot
    val visualIdentity = state.previewIdentity
    val ordinaryAnchor = rememberWorkspaceAnchor(pageId, snapshot?.geometry)
    val separateFlow = workspace.mode == WorkspaceMode.HISTORY
    val snack = remember(session) { SnackbarHostState() }
    val workspaceHost = key(pageId, session, separateFlow) { rememberEditorWorkspaceHost(snack) }
    LaunchedEffect(workspaceHost, state.geometryPreparing, workspace.mode) {
        if (!state.geometryPreparing && workspace.mode != WorkspaceMode.GEOMETRY) workspaceHost.clearCropSource()
    }
    val enabled = state.toolsEnabled && opening == null
    val message = state.message
    if (message != null && !message.inSheet && workspace.overlay == null) {
        val text = stringResource(message.text)
        LaunchedEffect(session, workspace, message) {
            if (vm.pendingMessage(state) === message) {
                snack.showSnackbar(EditorSnackbar(text) { vm.messageShown(message) })
            }
        }
    }

    fun leave(target: String?) {
        when (vm.requestExit(session)) {
            DraftExit.BLOCKED -> return
            DraftExit.CLOSE -> {
                exit?.frozen = true
                close(target)
            }
            DraftExit.CONFIRM -> {
                destination = target
                askExit = true
            }
            DraftExit.DISCARD -> {
                destination = target
                finishEditor(false)
            }
        }
    }

    fun back() {
        // Duplicate callbacks from a departing panel must not also exit its parent.
        if (workspace != vm.state.value.workspace) return
        if (opening != null && state.busy) {
            pendingBack = true
            return
        }
        if (!vm.handleDraftBack()) leave(null)
    }

    LaunchedEffect(pendingBack, state.busy) {
        if (pendingBack && !state.busy) {
            pendingBack = false
            back()
        }
    }
    BackHandler(enabled = interactionEnabled && state.handlesDraftBack) {
        back()
    }

    state.run?.let { run ->
        RestorationProgressDialog(
            event = run.progress,
            isMock = run.isMock,
            modelName = run.modelName,
            cancel = vm::cancelRestoration
        )
    }

    if (askExit) {
        ScanDialog(
            onDismissRequest = { askExit = false; destination = null },
            title = { Text(stringResource(R.string.editor_exit)) },
            text = { Text(stringResource(R.string.editor_exit_message)) },
            confirmButton = {
                ScanDialogActionRow {
                    ScanDialogAction(ScanDialogActionRole.Destructive,
                        onClick = { askExit = false; finishEditor(false) },
                        modifier = Modifier.testTag("editor-discard")
                    ) { Text(stringResource(R.string.editor_discard)) }
                    ScanDialogAction(ScanDialogActionRole.Secondary,
                        onClick = { askExit = false; destination = null },
                        modifier = Modifier.testTag("editor-continue")
                    ) { Text(stringResource(R.string.editor_continue)) }
                    ScanDialogAction(ScanDialogActionRole.Primary,
                        onClick = { askExit = false; finishEditor(true) },
                        modifier = Modifier.testTag("editor-save")
                    ) { Text(stringResource(R.string.save)) }
                }
            }
        )
    }

    if (sizeOpen && snapshot != null) {
        val g = snapshot.geometry
        PhysicalSizeDialog(
            runCatching { g.physicalWidthMm?.let { MmSize(it, checkNotNull(g.physicalHeightMm)) } }.getOrNull(),
            g.width.toDouble() / g.height,
            stringResource(R.string.output_original_size),
            { sizeOpen = false }
        ) {
            sizeOpen = false
            vm.physicalSize(it)
        }
    }

    val candidate = state.candidate
    DisposableEffect(candidate?.beforeLease, candidate?.afterLease) {
        val leases = listOfNotNull(candidate?.beforeLease, candidate?.afterLease).filter { it.acquire() }
        onDispose { leases.forEach { it.release() } }
    }
    val editorBitmap = state.bitmap
    val brushSession = state.brushSession
    val geometryEdit = state.geometryEdit
    val comparisonViewport = rememberSaveable(session, candidate?.row?.id, stateSaver = BrushViewportSaver) {
        mutableStateOf(BrushViewport(anchor = ordinaryAnchor.value))
    }
    val ordinaryBrushViewport = rememberSaveable(session, brushSession?.snapshot?.revision?.id, stateSaver = BrushViewportSaver) {
        mutableStateOf(BrushViewport(anchor = ordinaryAnchor.value))
    }
    when (workspace.mode) {
        WorkspaceMode.BRUSH -> {
            checkNotNull(brushSession)
            val ordinary = brushSession.candidateId == null
            val shared = if (ordinary) ordinaryBrushViewport else comparisonViewport
            val fallback = if (ordinary) editorBitmap else candidate?.after
            val fallbackLease = if (ordinary) null else candidate?.afterLease
            BrushEditorScreen(state, vm, shared, workspaceHost, fallback, fallbackLease, visualIdentity) { anchor ->
                if (ordinary) ordinaryAnchor.value = anchor
            }
        }
        WorkspaceMode.COMPARE -> {
            checkNotNull(candidate)
            checkNotNull(snapshot)
            compareState.SaveableStateProvider(candidate.row.id) {
                CompareScreen(
                    snapshot = snapshot,
                    candidateSession = checkNotNull(state.candidateSession),
                    busy = state.busy,
                    previewUpdating = state.candidatePreviewUpdating,
                    previewFailed = state.candidatePreviewFailed,
                    vm = vm,
                    viewportState = comparisonViewport,
                    host = workspaceHost,
                    visualIdentity = visualIdentity,
                    reject = vm::rejectCandidate,
                    openBrush = vm::openWorkspaceBrush,
                    retryPreview = vm::retryCandidatePreview,
                    apply = {
                        ordinaryAnchor.value = comparisonViewport.value.anchor
                        vm.applyCandidate()
                    }
                )
            }
        }
        WorkspaceMode.HISTORY -> {
            checkNotNull(snapshot)
            VersionHistoryScreen(
                snapshot = snapshot,
                busy = state.busy,
                historyGeneration = state.historyGeneration,
                snackbarHostState = snack,
                vm = vm,
                onClose = { vm.setPanel(EditorPanel.MAIN) },
                onSwitchRevision = { revisionId ->
                    vm.setPanel(EditorPanel.MAIN)
                    vm.switchToRevision(revisionId)
                }
            )
        }
        WorkspaceMode.GEOMETRY -> {
            checkNotNull(geometryEdit)
            GeometryScreen(geometryEdit, state.busy, state.exitFailed, vm::continueEditing, vm::closeGeometry, workspaceHost, visualIdentity) { geometry ->
                vm.applyWorkspaceGeometry(geometryEdit, geometry)
            }
        }
        WorkspaceMode.EDIT, WorkspaceMode.ADJUST, WorkspaceMode.FILTER -> {
            DraftWorkspace(state, vm, workspaceHost, ordinaryAnchor, visualIdentity,
                leave = ::leave, back = ::back,
                onDone = { destination = null; finishEditor(true) },
                onSize = { sizeOpen = true })
            if (workspace.overlay == WorkspaceOverlay.HANDWRITING && snapshot != null) {
                val feedback = remember(session, message) { vm.pendingMessage(state)?.takeIf { it.inSheet } }
                AiMethodSheet(
                    feedback = feedback,
                    onShown = vm::messageShown,
                    state = state,
                    snapshot = snapshot,
                    enabled = enabled,
                    mockAvailable = vm.mockAvailable,
                    hasActiveBatchJob = hasActiveBatchJob,
                    onDismiss = { vm.setPanel(EditorPanel.MAIN) },
                    onStartLocalAi = { vm.startLocalAi(it) },
                    onChoiceChanged = vm::setSheetChoice,
                    onOpenModels = { openSettings(SettingsStart.MODELS) },
                    onOpenLocalAiSettings = { openSettings(SettingsStart.LOCAL_AI) },
                    onStartMock = { fail -> vm.startMock(fail) }
                )
            }
        }
    }
}
