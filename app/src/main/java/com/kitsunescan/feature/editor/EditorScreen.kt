package com.kitsunescan.feature.editor

import com.kitsunescan.engine.ai.ProcessingChoice
import androidx.activity.compose.BackHandler
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import androidx.navigation3.runtime.NavEntry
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private class BrushHintSnackbar(override val message: String) : SnackbarVisuals {
    override val actionLabel: String? = null
    override val withDismissAction = true
    override val duration = SnackbarDuration.Short
}

@Composable
internal fun EditorScreen(
    pageId: String,
    session: String,
    close: (String?) -> Unit,
    openSettings: (SettingsStart) -> Unit = {},
    vm: EditorViewModel,
    initialImportChoice: ProcessingChoice? = null,
    hasActiveBatchJob: Boolean = false,
    initialPageIds: List<String> = emptyList(),
    initialPagePosition: Int = 0,
    initialPageTotal: Int = 0,
    onInitialHandwritingConsumed: () -> Unit = {},
    entryPreview: EditorEntryPreview? = null,
    openedByPageTurn: Boolean = false,
    detailBackRequested: Boolean = false,
    onDetailBackConsumed: () -> Unit = {},
    onMotion: (EditorImageMotion?) -> Unit = {}
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val compareState = rememberSaveableStateHolder()
    DisposableEffect(entryPreview) { onDispose { entryPreview?.clear() } }
    var backBeforeOpen by rememberSaveable(pageId, session) { mutableStateOf(false) }
    val allowLoadingBack = !openedByPageTurn && initialImportChoice == null
    LaunchedEffect(pageId, session) {
        vm.beforePreview(EditorPreviewStage.SCREEN_OPEN)
        vm.open(pageId, session, initialImportChoice, initialPageIds, entryPreview)
        if (backBeforeOpen && vm.requestOpeningBack(session)) backBeforeOpen = false
    }
    val sessionReady = state.sessionId == session && state.pageId == pageId
    val fallbackPageIds = remember(pageId, initialPageIds, state.pageIds) {
        initialPageIds.takeIf { pageId in it } ?: state.pageIds.takeIf { pageId in it }.orEmpty()
    }
    val displayState = if (sessionReady) state else remember(pageId, session, fallbackPageIds) {
        EditorState(sessionId = session, pageId = pageId, pageIds = fallbackPageIds, opening = EditorOpening.DRAFT)
    }
    // Consume only after this session has finished initialization. A retained VM
    // keeps the pending request through rotation; restored navigation cannot replay it.
    SideEffect {
        if (sessionReady && initialImportChoice != null && displayState.initialHandwritingHandledSession == session) {
            onInitialHandwritingConsumed()
        }
    }
    var destination by rememberSaveable(session) { mutableStateOf<String?>(null) }
    val motion = LocalEditorMotion.current
    val latestMotion by rememberUpdatedState(motion)
    val latestClose by rememberUpdatedState(close)
    LaunchedEffect(session, motion) {
        if (motion?.entering == true) {
            motion.settle(1f)
            if (latestMotion === motion) onMotion(null)
        }
    }
    // S13 leaves directly without first popping Compare to the draft entry.
    LaunchedEffect(session, pageId) {
        val finished = vm.state.first { it.sessionId == session && it.pageId == pageId && it.closed }
        if (destination == null && finished.bitmap != null && !finished.previewFailed) {
            val exit = latestMotion?.takeUnless { it.entering } ?: EditorImageMotion(pageId, false)
            onMotion(exit)
            exit.settle(0f)
        }
        if (vm.takeClose(session, pageId)) latestClose(destination)
    }
    if (displayState.closed && displayState.snapshot == null && destination == null) return
    var askExit by rememberSaveable(session) { mutableStateOf(false) }
    val workspace = displayState.workspace
    var sizeOpen by rememberSaveable(session) { mutableStateOf(false) }
    val snapshot = displayState.snapshot
    val ordinaryAnchor = key(session) {
        rememberWorkspaceAnchor(pageId, snapshot?.geometry ?: entryPreview?.visible?.geometry)
    }
    val snack = remember { SnackbarHostState() }
    val snackScope = rememberCoroutineScope()
    var hintJob by remember(session) { mutableStateOf<Job?>(null) }
    var pendingHintText by remember(session) { mutableStateOf<String?>(null) }

    fun dismissBrushHint() {
        hintJob?.cancel()
        hintJob = null
        pendingHintText = null
        if (snack.currentSnackbarData?.visuals is BrushHintSnackbar) {
            snack.currentSnackbarData?.dismiss()
        }
    }

    fun dismissBrushHintIfNot(expectedText: String?) {
        val current = snack.currentSnackbarData?.visuals as? BrushHintSnackbar
        val pending = pendingHintText
        val matchesCurrent = current == null || (expectedText != null && current.message == expectedText)
        val matchesPending = pending == null || (expectedText != null && pending == expectedText)
        if (!matchesCurrent || !matchesPending) {
            dismissBrushHint()
        }
    }

    fun showBrushHint(text: String) {
        val currentState = vm.state.value
        if (currentState.sessionId != session || currentState.pageId != pageId) return
        if (!currentState.toolsEnabled || currentState.bitmap == null || currentState.parameterExitPending ||
            currentState.workspace != EditorWorkspace.main) return
        if (vm.pendingMessage(currentState)?.takeIf { !it.inSheet } != null) return
        val active = snack.currentSnackbarData
        if (active?.visuals is EditorSnackbar) return
        if (active?.visuals is BrushHintSnackbar && active.visuals.message == text) return
        if (hintJob?.isActive == true && pendingHintText == text) return
        dismissBrushHint()
        pendingHintText = text
        hintJob = snackScope.launch {
            try {
                snack.showSnackbar(BrushHintSnackbar(text))
            } finally {
                if (pendingHintText == text) pendingHintText = null
            }
        }
    }

    DisposableEffect(vm, session) {
        onDispose {
            dismissBrushHint()
            snack.currentSnackbarData?.dismiss()
            vm.clearClosedSession(session)
        }
    }
    val workspaceHost = remember(snack) { EditorWorkspaceHost(snack) }
    var pageTurn by remember { mutableStateOf<EditorPageTurn?>(null) }
    val turn = pageTurn
    val pageTurnClock = vm.pageTurnClock
    val openingTarget = turn != null && session != turn.sourceSession && pageId == turn.target
    val targetFailed = openingTarget && sessionReady && (displayState.previewFailed ||
        !displayState.busy && displayState.bitmap == null)
    val waitingForImage = turn != null && !targetFailed && (!openingTarget || displayState.bitmap == null)
    var delayedProgress by remember(turn) { mutableStateOf(false) }
    LaunchedEffect(turn) {
        if (turn != null) {
            pageTurnClock.await(turn.started + ENTRY_PREVIEW_PROGRESS_DELAY_MS)
            delayedProgress = true
        }
    }
    SideEffect {
        if (turn != null && turn === pageTurn) {
            if (openingTarget) workspaceHost.forgetPageFrame(turn.sourceSession)
            val live = vm.state.value
            val outgoingFailed = session == turn.sourceSession && live.sessionId == session && !live.busy && !live.closed
            if (outgoingFailed) destination = null
            if (targetFailed || outgoingFailed || session != turn.sourceSession && !openingTarget) {
                pageTurn = null
            }
        }
    }
    LaunchedEffect(workspaceHost, displayState.geometryPreparing, workspace.mode) {
        if (!displayState.geometryPreparing && workspace.mode != WorkspaceMode.GEOMETRY) workspaceHost.clearCropSource()
    }
    LaunchedEffect(session, pageId, workspace, displayState.closed, displayState.busy, displayState.previewFailed) {
        if (workspace != EditorWorkspace.main || displayState.closed || displayState.busy || displayState.previewFailed) {
            dismissBrushHint()
        }
    }
    val enabled = displayState.toolsEnabled
    val message = displayState.message
    if (message != null && !message.inSheet && workspace.overlay == null) {
        val text = stringResource(message.text)
        LaunchedEffect(session, workspace, message) {
            if (vm.pendingMessage(displayState) === message) {
                dismissBrushHint()
                snack.showSnackbar(EditorSnackbar(text) { vm.messageShown(message) })
            }
        }
    }

    fun finishExit(save: Boolean) {
        val target = destination
        val departing = vm.state.value
        if (target != null && departing.sessionId == session && departing.canNavigateDraft) {
            val overview = departing.bitmap
            val identity = departing.previewIdentity?.takeIf { it.revision == departing.draft?.workingRevisionId }
            val frame = if (!departing.previewFailed && overview != null && identity != null) {
                workspaceHost.pageFrame(identity, overview)
            } else null
            pageTurn = EditorPageTurn(
                sourceSession = session,
                target = target,
                started = pageTurnClock.now(),
                frame = frame,
                pageCount = resolveEditorPageCount(pageId, departing.pageIds, initialPagePosition, initialPageTotal),
                mock = departing.snapshot?.restoration?.actualBackend == "MOCK"
            )
        }
        vm.finish(save)
    }

    fun leave(target: String?) {
        if (pageTurn != null && target != null) return
        when (vm.requestExit(session)) {
            DraftExit.BLOCKED -> return
            DraftExit.CLOSE -> vm.closeWithoutDraft(session)
            DraftExit.CONFIRM -> {
                destination = target
                askExit = true
            }
            DraftExit.DISCARD -> {
                destination = target
                finishExit(false)
            }
        }
    }

    fun back() {
        val live = vm.state.value
        if (live.sessionId != session || live.pageId != pageId) {
            if (!sessionReady && allowLoadingBack) backBeforeOpen = true
            return
        }
        // Duplicate callbacks from a departing panel must not also exit its parent.
        if (workspace != live.workspace || askExit) return
        if (allowLoadingBack && vm.requestOpeningBack(session)) return
        if (!vm.handleDraftBack()) leave(null)
    }

    LaunchedEffect(session, pageId, sessionReady, backBeforeOpen, detailBackRequested) {
        if (sessionReady && (backBeforeOpen || detailBackRequested)) {
            backBeforeOpen = false
            if (detailBackRequested) onDetailBackConsumed()
            back()
        }
    }

    val predictive = sessionReady && displayState.canNavigateDraft && !displayState.dirty &&
        workspace == EditorWorkspace.main && displayState.bitmap != null && !displayState.previewFailed &&
        !askExit && !sizeOpen && pageTurn == null && motion?.entering != true
    BackHandler(enabled = displayState.handlesDraftBack && !predictive) { back() }
    val currentBack by rememberUpdatedState { back() }
    PredictiveBackHandler(enabled = predictive) { events ->
        var gesture: EditorImageMotion? = null
        try {
            events.collect { event ->
                if (event.swipeEdge == BackEventCompat.EDGE_LEFT || event.swipeEdge == BackEventCompat.EDGE_RIGHT) {
                    val preview = gesture ?: EditorImageMotion(pageId, false).also {
                        gesture = it
                        onMotion(it)
                    }
                    preview.seek(event.progress)
                }
            }
            currentBack()
        } catch (cancelled: CancellationException) {
            gesture?.let { preview ->
                snackScope.launch {
                    preview.settle(1f)
                    if (latestMotion === preview) onMotion(null)
                }
            }
            throw cancelled
        }
    }
    LaunchedEffect(displayState.errorNonce) {
        if (displayState.error && !displayState.closed && motion?.entering == false) onMotion(null)
    }

    displayState.run?.let { run ->
        RestorationProgressDialog(
            event = run.progress,
            isMock = run.isMock,
            modelName = run.modelName,
            cancel = vm::cancelRestoration
        )
    }

    val confirmOpeningExit = displayState.openingBackRequested && displayState.opening != EditorOpening.DRAFT
    fun cancelExit() {
        if (confirmOpeningExit) vm.cancelOpeningExit(session)
        askExit = false
        destination = null
    }
    fun confirmExit(save: Boolean) {
        if (confirmOpeningExit) vm.finishOpeningExit(session, save)
        else if (askExit && vm.state.value.sessionId == session) {
            askExit = false
            finishExit(save)
        }
    }

    if (askExit || confirmOpeningExit) {
        ScanDialog(
            onDismissRequest = ::cancelExit,
            title = { Text(stringResource(R.string.editor_exit)) },
            text = { Text(stringResource(R.string.editor_exit_message)) },
            confirmButton = {
                ScanDialogActionRow {
                    ScanDialogAction(ScanDialogActionRole.Destructive,
                        onClick = { confirmExit(false) },
                        modifier = Modifier.testTag("editor-discard")
                    ) { Text(stringResource(R.string.editor_discard)) }
                    ScanDialogAction(ScanDialogActionRole.Secondary,
                        onClick = ::cancelExit,
                        modifier = Modifier.testTag("editor-continue")
                    ) { Text(stringResource(R.string.editor_continue)) }
                    ScanDialogAction(ScanDialogActionRole.Primary,
                        onClick = { confirmExit(true) },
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

    // Candidate brush stays in the same entry as Compare. All ordinary tools
    // stay in the draft entry so their existing canvas handoff remains intact.
    val child = when {
        workspace.mode == WorkspaceMode.HISTORY -> "history"
        displayState.candidate != null -> "compare"
        else -> null
    }
    val compareExit = rememberSaveable(displayState.candidate?.row?.id) { mutableStateOf<CompareExit?>(null) }
    fun popEditorPage() {
        val live = vm.state.value
        if (live.sessionId != session || live.workspace != workspace) return
        when (workspace.mode) {
            WorkspaceMode.HISTORY -> vm.setPanel(EditorPanel.MAIN)
            WorkspaceMode.COMPARE -> if (!live.busy) compareExit.value = CompareExit.DISCARD
            else -> Unit
        }
    }

    // The outgoing entry retains its last state and bitmap leases until the
    // transition ends. Never publish preview-only state back into the session.
    val childState = key(child) { rememberUpdatedState(displayState) }
    // Navigation 3 retains entry content for a stable route. Read the live
    // draft inside the entry, including opening, page turns and tool changes.
    val draftState by rememberUpdatedState(
        if (child == null) displayState else displayState.copy(
            workspace = EditorWorkspace.main, candidateSession = null, tool = null
        )
    )
    val render: @Composable (EditorState, EditorWorkspaceHost) -> Unit = { displayState, workspaceHost ->
        val workspace = displayState.workspace
        val snapshot = displayState.snapshot
        val visualIdentity = displayState.previewIdentity
        val candidate = displayState.candidate
        DisposableEffect(candidate?.beforeLease, candidate?.afterLease) {
            val leases = listOfNotNull(candidate?.beforeLease, candidate?.afterLease).filter { it.acquire() }
            onDispose { leases.forEach { it.release() } }
        }
        val editorBitmap = displayState.bitmap
        val brushSession = displayState.brushSession
        val geometryEdit = displayState.geometryEdit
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
                BrushEditorScreen(displayState, vm, shared, workspaceHost, fallback, fallbackLease, visualIdentity) { anchor ->
                    if (ordinary) ordinaryAnchor.value = anchor
                }
            }
            WorkspaceMode.COMPARE -> {
                checkNotNull(candidate)
                checkNotNull(snapshot)
                compareState.SaveableStateProvider(candidate.row.id) {
                    CompareScreen(
                        snapshot = snapshot,
                        candidateSession = checkNotNull(displayState.candidateSession),
                        exitState = compareExit,
                        busy = displayState.busy,
                        previewUpdating = displayState.candidatePreviewUpdating,
                        previewFailed = displayState.candidatePreviewFailed,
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
                    busy = displayState.busy,
                    historyGeneration = displayState.historyGeneration,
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
                GeometryScreen(geometryEdit, displayState.busy, displayState.exitFailed, vm::continueEditing, vm::closeGeometry, workspaceHost, visualIdentity) { geometry ->
                    vm.applyWorkspaceGeometry(geometryEdit, geometry)
                }
            }
            WorkspaceMode.EDIT, WorkspaceMode.ADJUST, WorkspaceMode.FILTER -> {
                DraftWorkspace(
                    displayState,
                    vm,
                    workspaceHost,
                    ordinaryAnchor,
                    visualIdentity,
                    entryPreview = entryPreview,
                    pageTurn = turn.takeUnless { targetFailed },
                    heldPage = turn?.takeIf { waitingForImage && it.frame != null },
                    showTurnProgress = waitingForImage && delayedProgress,
                    retryOpen = if (openedByPageTurn && displayState.error && displayState.draft == null) {
                        { vm.retryPageTurnOpen(pageId, session, initialPageIds) }
                    } else null,
                    onTargetDraw = {
                        if (openingTarget && turn === pageTurn) pageTurn = null
                    },
                    initialPagePosition = initialPagePosition,
                    initialPageTotal = initialPageTotal,
                    onUnavailableBrushClick = ::showBrushHint,
                    onBrushHintAvailabilityChanged = ::dismissBrushHintIfNot,
                    leave = ::leave,
                    back = ::back,
                    backWhileOpening = allowLoadingBack && displayState.opening != null &&
                        !displayState.openingBackRequested && !backBeforeOpen,
                    onDone = {
                        if (pageTurn == null && vm.state.value.sessionId == session && vm.state.value.pageId == pageId) {
                            destination = null
                            vm.finish(true)
                        }
                    },
                    onSize = { sizeOpen = true }
                )
                if (workspace.overlay == WorkspaceOverlay.HANDWRITING && snapshot != null) {
                    val feedback = remember(session, message) { vm.pendingMessage(displayState)?.takeIf { it.inSheet } }
                    AiMethodSheet(
                        feedback = feedback,
                        onShown = vm::messageShown,
                        state = displayState,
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

    val currentRenderer by rememberUpdatedState(render)
    val pop by rememberUpdatedState { popEditorPage() }
    ScanPageDisplay(listOfNotNull("draft", child), { pop() }) { route ->
        NavEntry(route) {
            when (route) {
                "draft" -> {
                    DisposableEffect(workspaceHost) { onDispose { workspaceHost.dispose() } }
                    currentRenderer(draftState, workspaceHost)
                }
                "compare" -> currentRenderer(childState.value, rememberEditorWorkspaceHost(snack))
                else -> currentRenderer(childState.value, workspaceHost)
            }
        }
    }
    BackHandler(enabled = workspace.mode == WorkspaceMode.COMPARE && displayState.busy) {}
}
