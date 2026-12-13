package com.kitsunescan.feature.editor

import android.app.Application
import android.graphics.Bitmap
import com.kitsunescan.R
import com.kitsunescan.core.data.*
import com.kitsunescan.engine.ai.*
import com.kitsunescan.engine.renderer.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal data class RestorationRun(
    val isMock: Boolean,
    val modelName: String?,
    val progress: RestorationEvent = RestorationEvent.Preparing
)

internal enum class CandidatePreview { READY, UPDATING, FAILED }

/** The candidate owns the leased pair. Retry advances the request, not the stroke revision. */
internal data class CandidateSession(
    val result: RestorationCandidate,
    val history: ToolHistory<List<BrushStroke>> = ToolHistory(emptyList()),
    val revision: Long = 0,
    val request: Long = 0,
    val preview: CandidatePreview = CandidatePreview.READY
) {
    val strokes get() = history.value
    val id get() = result.row.id

    fun updating(next: ToolHistory<List<BrushStroke>>) = copy(
        history = next,
        revision = if (next.value == strokes) revision else revision + 1,
        request = request + 1,
        preview = CandidatePreview.UPDATING
    )

    fun snapshot(input: RenderSnapshot): RenderSnapshot {
        require(input.revision.id == result.inputRevisionId && input.geometry.id == result.row.geometryId)
        return input.copy(restoration = result.row, mask = BrushStrokes.mask(result.row.geometryId, strokes,
            id = "candidate-mask-preview"))
    }
}

internal class EditorRestorationController(
    private val app: Application,
    private val editor: EditorSession,
    private val previews: EditorPreviewController,
    private val transactions: EditorTransactionController
) {
    private companion object {
        // A destroyed ViewModel cannot own cleanup of unpublished candidate assets.
        val candidateCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
    @Volatile var beforeRestoration: suspend () -> Unit = {}
    private var restorationJob: Job? = null
    private var candidatePreviewJob: Job? = null
    private var modelsObserverJob: Job? = null
    private var prefsObserverJob: Job? = null

    fun stopObservers() {
        modelsObserverJob?.cancel()
        modelsObserverJob = null
        prefsObserverJob?.cancel()
        prefsObserverJob = null
        candidatePreviewJob?.cancel()
        candidatePreviewJob = null
    }

    fun startAiObservers(source: ScanData) {
        modelsObserverJob?.cancel()
        modelsObserverJob = editor.scope.launch {
            source.models.observeModels().collect { models ->
                val defaultModel = models.firstOrNull { it.isDefault } ?: models.firstOrNull()
                editor.current = editor.current.copy(
                    defaultModel = defaultModel,
                    installedModelCount = models.size
                )
            }
        }
        prefsObserverJob?.cancel()
        prefsObserverJob = editor.scope.launch {
            source.aiPreferences.state.collect { params ->
                editor.current = editor.current.copy(aiParams = params)
            }
        }
    }

    val mockAvailable: Boolean get() = DevelopmentRestoration.available

    fun setSheetChoice(choice: ProcessingChoice) {
        val current = editor.current
        if (current.workspace.overlay != WorkspaceOverlay.HANDWRITING) return
        if (current.importChoice != null) {
            editor.saveAutoChoice(editor.id, choice)
            editor.current = current.copy(importChoice = choice)
        } else {
            editor.data?.aiPreferences?.setChoice(choice)
        }
    }

    fun startLocalAi(overrideParameters: LocalRestorationParameters? = null) {
        val source = editor.data ?: return
        val active = editor.draft ?: return
        val snapshot = editor.current.snapshot ?: return
        val model = editor.current.defaultModel ?: return
        val params = overrideParameters ?: source.aiPreferences.current.let { params ->
            editor.current.importChoice?.let(params::withChoice) ?: params
        }
        startRestoration(isMock = false, modelName = model.displayName) { progress ->
            source.restoration.process(
                draft = active,
                snapshot = snapshot,
                model = ModelReference(model.id, model.version, model.sha256),
                config = params.toRestorationConfig(),
                engine = source.localEngine,
                retainForEditor = false,
                onEvent = progress
            )
        }
    }

    fun startMock(fail: Boolean = false) {
        if (!mockAvailable) return
        val source = editor.data ?: return
        val active = editor.draft ?: return
        val snapshot = editor.current.snapshot ?: return
        startRestoration(isMock = true, modelName = null) { progress ->
            val engine = DevelopmentRestoration.create(app, source, snapshot, fail)
            source.restoration.process(
                active, snapshot, ModelReference("debug-mock", "1", "not-a-model"),
                RestorationConfig("MOCK", "{}"), engine, onEvent = progress
            )
        }
    }

    private fun startRestoration(
        isMock: Boolean,
        modelName: String?,
        process: suspend ((RestorationEvent) -> Unit) -> RestorationCandidate
    ) {
        val current = editor.current
        val identity = editor.current.previewIdentity ?: return
        if (current.busy || current.closed || current.candidate != null ||
            current.workspace.overlay != WorkspaceOverlay.HANDWRITING) return
        previews.cancelPreview()
        editor.saveAutoChoice(editor.id, null)
        editor.current = current.copy(
            busy = true,
            error = false,
            message = null,
            bitmap = previews.stableBitmap,
            transientPreview = false,
            workspace = current.workspace.startProcessing(),
            importChoice = null,
            run = RestorationRun(isMock, modelName)
        )
        val scope = editor.scope
        restorationJob = scope.launch {
            try {
                beforeRestoration()
                val result = process { event ->
                    val run = editor.current.run
                    if (run != null && editor.scope === scope && editor.current.previewIdentity == identity) {
                        editor.current = editor.current.copy(run = run.copy(progress = event))
                    }
                }
                if (!currentCoroutineContext().isActive || editor.current.previewIdentity != identity) {
                    disposeCandidate(result)
                    currentCoroutineContext().ensureActive()
                    return@launch
                }
                editor.current = editor.current.copy(
                    candidateSession = CandidateSession(result),
                    run = null,
                    workspace = editor.current.workspace.showCandidate(result.row.id)
                )
            } catch (e: CancellationException) {
                if (editor.scope === scope) editor.current = editor.current.copy(
                    message = EditorMessage(if (isMock) R.string.mock_cancelled else R.string.ai_cancelled, inSheet = true)
                )
                throw e
            } catch (e: Exception) {
                if (editor.scope === scope) editor.current = editor.current.copy(
                    error = true,
                    message = EditorMessage(reason = e.message?.takeIf { it.isNotBlank() }, inSheet = true),
                    errorNonce = editor.current.errorNonce + 1
                )
            } finally {
                if (editor.scope === scope) editor.current = editor.current.copy(
                    busy = false,
                    workspace = editor.current.workspace.finishProcessing(),
                    run = null
                )
            }
        }
    }

    fun cancelRestoration() {
        if (editor.current.restorationRunning) restorationJob?.cancel()
    }

    fun releaseCandidate(state: EditorState) {
        candidatePreviewJob?.cancel()
        candidatePreviewJob = null
        state.candidate?.let {
            previews.cache.forgetCandidate(it.row.id)
            disposeCandidate(it)
        }
    }

    private fun disposeCandidate(candidate: RestorationCandidate) {
        candidate.retireBitmaps()
        val retained = candidate.retained
        if (retained != null) retained.close()
        else editor.data?.localEngine?.let { engine ->
            candidateCleanupScope.launch {
                engine.discardCandidateAssets(candidate.row.outputAssetId, candidate.row.binaryReferenceAssetId ?: candidate.row.rgbReferenceAssetId)
            }
        }
    }

    fun rejectCandidate(reprocess: Boolean) {
        val current = editor.current
        val candidate = current.candidate ?: return
        if (current.busy || current.workspace.mode != WorkspaceMode.COMPARE) return
        clearCandidate(current.workspace.rejectCandidate(reprocess && candidate.row.actualBackend != "MOCK"))
    }

    private fun clearCandidate(destination: EditorWorkspace) {
        val current = editor.current
        editor.saveAutoChoice(editor.id, null)
        editor.current = current.copy(
            candidateSession = null,
            workspace = destination,
            importChoice = null
        )
        releaseCandidate(current)
    }

    fun moveCandidate(redo: Boolean) {
        val state = editor.current
        val session = state.candidateSession ?: return
        if (state.workspace.mode != WorkspaceMode.COMPARE || state.busy) return
        val next = if (redo) session.history.redo() else session.history.undo()
        if (next !== session.history) refreshCandidatePreview(next)
    }

    fun refreshCandidatePreview(history: ToolHistory<List<BrushStroke>>): Boolean {
        val current = editor.current
        val session = current.candidateSession ?: return false
        val snapshot = current.snapshot ?: return false
        val source = editor.data ?: return false
        if (current.draft != session.result.draft || current.closed || current.busy) return false
        editor.brushPresentation = null
        val request = session.updating(history)
        if (request.revision != session.revision) previews.cache.forgetCandidate(session.id)
        candidatePreviewJob?.cancel()
        editor.current = current.copy(
            workspace = current.workspace.closeBrush(applied = true),
            tool = null, brushExitPending = false, exitFailed = false,
            candidateSession = request
        )
        fun failIfCurrent() {
            if (editor.current.candidateSession === request) {
                editor.current = editor.current.copy(candidateSession = request.copy(preview = CandidatePreview.FAILED))
            }
        }
        candidatePreviewJob = editor.scope.launch {
            var owned: Bitmap? = null
            try {
                editor.beforePreview(EditorPreviewStage.CANDIDATE)
                val after = source.renderer.render(request.snapshot(snapshot), RenderSpec(maxEdge = 1024))
                owned = after
                currentCoroutineContext().ensureActive()
                if (editor.current.candidateSession === request) {
                    editor.current = editor.current.copy(candidateSession = request.copy(
                        result = request.result.withAfter(after), preview = CandidatePreview.READY
                    ))
                    owned = null
                    request.result.afterLease?.retire()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failIfCurrent()
            } catch (_: OutOfMemoryError) {
                failIfCurrent()
            } finally {
                owned?.recycle()
            }
        }
        return true
    }

    fun retryCandidatePreview() {
        val session = editor.current.candidateSession ?: return
        if (session.preview == CandidatePreview.FAILED) refreshCandidatePreview(session.history)
    }

    fun applyCandidate() {
        val current = editor.current
        val session = current.candidateSession ?: return
        val editorSessionId = editor.id ?: return
        if (current.workspace.mode != WorkspaceMode.COMPARE || session.preview != CandidatePreview.READY) return
        val mask = BrushStrokes.mask(session.result.row.geometryId, session.strokes)
        transactions.applyCandidate(
            candidate = session.result,
            mask = mask,
            onApplied = { persistedSnapshot ->
                val latest = editor.current
                if (latest.candidateSession === session && session.preview == CandidatePreview.READY) {
                    previews.cache.promoteCandidate(
                        candidateId = session.id,
                        candidateRevision = session.revision,
                        targetSnapshot = persistedSnapshot,
                        session = editorSessionId
                    )
                }
            },
            clearCandidate = {
                clearCandidate(EditorWorkspace.main)
            }
        )
    }
}
