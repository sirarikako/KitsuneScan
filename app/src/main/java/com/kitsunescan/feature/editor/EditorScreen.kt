package com.kitsunescan.feature.editor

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
    initialAutoBinarization: Boolean? = null,
    hasActiveBatchJob: Boolean = false,
    onInitialHandwritingConsumed: () -> Unit = {}
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val compareState = rememberSaveableStateHolder()
    LaunchedEffect(pageId, session) { vm.open(pageId, session, initialAutoBinarization) }
    if (state.sessionId != session || state.pageId != pageId) return
    // Consume only after this session has finished initialization. A retained VM
    // keeps the pending request through rotation; restored navigation cannot replay it.
    SideEffect {
        if (initialAutoBinarization != null && state.initialHandwritingHandledSession == session) {
            onInitialHandwritingConsumed()
        }
    }
    var destination by rememberSaveable(session) { mutableStateOf<String?>(null) }
    LaunchedEffect(state.closed) { if (state.closed && vm.state.value.closed) close(destination) }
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
    val enabled = state.toolsEnabled
    val genericError = stringResource(R.string.editor_error)
    val recovered = stringResource(R.string.editor_recovered)
    val mockCancelledText = stringResource(R.string.mock_cancelled)
    val aiCancelledText = stringResource(R.string.ai_cancelled)
    val specificErrorText = state.errorMessage?.let { stringResource(R.string.ai_failed_reason, it) }
    LaunchedEffect(session, workspace, state.errorNonce, state.cancelledNonce, state.recovered) {
        for (message in vm.takeMessages(state)) {
            snack.showSnackbar(when (message) {
                EditorMessage.ERROR -> specificErrorText ?: genericError
                EditorMessage.RECOVERED -> recovered
                EditorMessage.CANCELLED -> if (state.cancelledIsMock) mockCancelledText else aiCancelledText
            })
        }
    }

    fun leave(target: String?) {
        when (vm.requestExit(session)) {
            DraftExit.BLOCKED -> return
            DraftExit.CLOSE -> close(target)
            DraftExit.CONFIRM -> {
                destination = target
                askExit = true
            }
            DraftExit.DISCARD -> {
                destination = target
                vm.finish(false)
            }
        }
    }

    fun back() {
        if (!vm.handleDraftBack()) leave(null)
    }

    BackHandler(enabled = state.handlesDraftBack) {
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
                        onClick = { askExit = false; vm.finish(false) },
                        modifier = Modifier.testTag("editor-discard")
                    ) { Text(stringResource(R.string.editor_discard)) }
                    ScanDialogAction(ScanDialogActionRole.Secondary,
                        onClick = { askExit = false; destination = null },
                        modifier = Modifier.testTag("editor-continue")
                    ) { Text(stringResource(R.string.editor_continue)) }
                    ScanDialogAction(ScanDialogActionRole.Primary,
                        onClick = { askExit = false; vm.finish(true) },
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
            BrushEditorScreen(brushSession, state.busy, vm, shared, workspaceHost, fallback, fallbackLease, visualIdentity) { anchor ->
                if (ordinary) ordinaryAnchor.value = anchor
            }
        }
        WorkspaceMode.COMPARE -> {
            checkNotNull(candidate)
            checkNotNull(snapshot)
            compareState.SaveableStateProvider(candidate.row.id) {
                CompareScreen(
                    snapshot = snapshot,
                    candidate = candidate,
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
            GeometryScreen(geometryEdit, state.busy, vm::closeGeometry, workspaceHost, visualIdentity) { geometry ->
                vm.applyWorkspaceGeometry(geometryEdit, geometry)
            }
        }
        WorkspaceMode.EDIT, WorkspaceMode.ADJUST, WorkspaceMode.FILTER -> {
            DraftWorkspace(state, vm, workspaceHost, ordinaryAnchor, visualIdentity,
                leave = ::leave, back = ::back,
                onDone = { destination = null; vm.finish(true) },
                onSize = { sizeOpen = true })
            if (workspace.overlay == WorkspaceOverlay.HANDWRITING && snapshot != null) {
                AiMethodSheet(
                    state = state,
                    snapshot = snapshot,
                    enabled = enabled,
                    mockAvailable = vm.mockAvailable,
                    hasActiveBatchJob = hasActiveBatchJob,
                    onDismiss = { vm.setPanel(EditorPanel.MAIN) },
                    onStartLocalAi = { vm.startLocalAi(it) },
                    onBinarizationChanged = vm::setSheetBinarization,
                    onOpenModels = { openSettings(SettingsStart.MODELS) },
                    onOpenLocalAiSettings = { openSettings(SettingsStart.LOCAL_AI) },
                    onStartMock = { fail -> vm.startMock(fail) }
                )
            }
        }
    }
}
