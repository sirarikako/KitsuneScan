package com.kitsunescan.feature.editor

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.runBlocking
import com.kitsunescan.core.imaging.PreviewLifetime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.kitsunescan.core.data.EditDraftRow
import com.kitsunescan.engine.renderer.Adjustment
import com.kitsunescan.engine.renderer.PageFilter

class EditorWorkspaceTest {
    @Test fun sliderCallbacksBeforeRecompositionPreserveBothFields() {
        val draft = EditDraftRow("page", "base", 2L, "working", "token", 3L, 0L)
        val captured = Adjustment(filter = PageFilter.GRAYSCALE)
        var tool = ParameterEditSession(draft, captured)
        val brightness = SliderGesture(AdjustmentField.BRIGHTNESS)
        val contrast = SliderGesture(AdjustmentField.CONTRAST)
        tool = tool.begin(brightness, 35).begin(contrast, -9)
        val beforeLateEvent = tool
        tool = tool.end(brightness).update(brightness, 99)
        assertTrue(tool === beforeLateEvent)
        tool = tool.end(contrast)
        assertEquals(captured.copy(brightness = 35, contrast = -9), tool.value)
        assertEquals(2, tool.history.past.size)
    }

    @Test fun switchingInterruptingAndResettingDragsKeepsOrderedHistory() {
        val draft = EditDraftRow("page", "base", 2L, "working", "token", 3L, 0L)
        val initial = Adjustment(filter = PageFilter.ENHANCE)
        val first = SliderGesture(AdjustmentField.BRIGHTNESS)
        val second = SliderGesture(AdjustmentField.CONTRAST)
        val third = SliderGesture(AdjustmentField.SHARPEN)
        val bright = initial.copy(brightness = 17)
        val contrasted = bright.copy(contrast = -21)
        val sharp = contrasted.copy(sharpen = 31)
        val tool = ParameterEditSession(draft, initial).begin(first, 17)
            .begin(second, -21).begin(third, 29).end(second).update(third, 31)
        assertEquals(sharp, tool.value)
        assertEquals(listOf(initial, bright, contrasted), tool.finish().history.past)
        val undone = tool.undo().end(third)
        assertEquals(contrasted, undone.value)
        assertEquals(sharp, undone.redo().value)
        assertEquals(undone.history, undone.begin(first, 17).end(first).history)
        val reset = tool.finish().finish(initial)
        assertEquals(reset, reset.update(third, 70).end(third))
        assertEquals(listOf(initial, bright, contrasted, sharp), reset.history.past)
        val next = SliderGesture(AdjustmentField.SHARPEN)
        assertEquals(45, reset.begin(next, 45).end(third).end(next).value.sharpen)
    }

    @Test fun gesturesResetAndRedoAreLocalToOneVisit() {
        val draft = EditDraftRow("page", "base", 2L, "working", "token", 3L, 0L)
        val initial = Adjustment(filter = PageFilter.GRAYSCALE)
        var tool = ParameterEditSession(draft, initial)
        val gesture = SliderGesture(AdjustmentField.BRIGHTNESS)
        tool = tool.begin(gesture, 0)
        repeat(100) { tool = tool.update(gesture, it) }
        assertTrue(tool.history.past.isEmpty())
        tool = tool.finish()
        val bright = tool.value
        val contrasted = bright.copy(contrast = -6)
        val sharp = contrasted.copy(sharpen = 27)
        tool = tool.finish(contrasted).finish(sharp).finish(initial).finish(initial)
        assertEquals(listOf(initial, bright, contrasted, sharp), tool.history.past)
        var history = tool.history
        for (value in listOf(sharp, contrasted, bright, initial, initial)) {
            history = history.undo()
            assertEquals(value, history.value)
        }
        assertEquals(history, history.change(initial))
        repeat(4) { history = history.redo() }
        assertEquals(tool.history, history)
        assertTrue(history.undo().change(bright).future.isEmpty())
        assertTrue(ParameterEditSession(draft, bright).history.past.isEmpty())
    }

    @Test fun parameterIdentityAndGenerationBothGatePublication() {
        val requests = PreviewRequests()
        val entry = PreviewIdentity("session", "page", "geometry", "revision", null, Adjustment())
        val gray = entry.copy(parameters = Adjustment(filter = PageFilter.GRAYSCALE))
        val first = requests.begin(entry)
        assertFalse(requests.accepts(first, gray))
        requests.begin(gray)
        val undo = requests.begin(entry)
        assertFalse(requests.accepts(first, entry))
        assertTrue(requests.accepts(undo, entry))
        assertFalse(requests.accepts(undo, entry.copy(parameters = null)))
        requests.invalidate()
        assertFalse(requests.accepts(undo, entry))
    }

    @Test fun onlyTheVisibleMessageCanAcknowledgeItsOwnOccurrence() = runBlocking {
        val session = EditorSession(this, SavedStateHandle())
        try {
            val first = EditorMessage(inSheet = true)
            val sheet = EditorState(sessionId = "one", workspace = EditorWorkspace.main.openPanel(EditorPanel.AI),
                message = first)
            session.current = sheet
            repeat(2) { assertEquals(first, session.pendingMessage(sheet)) }
            session.messageShown(first)
            assertEquals(null, session.pendingMessage(sheet))
            val retry = EditorMessage(inSheet = true)
            session.current = sheet.copy(message = retry)
            session.messageShown(first)
            assertEquals(retry, session.pendingMessage(session.current))
            session.reset(EditorState(sessionId = "two"))
            assertEquals(null, session.pendingMessage(sheet))
            session.messageShown(retry)
            assertEquals(null, session.pendingMessage(session.current))
        } finally {
            session.scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test fun routesCannotSkipRequiredSessionPayloadsOrStartProcessingOutsideTheSheet() {
        val edit = EditorWorkspace.main
        assertEquals(edit, edit.startProcessing())
        assertEquals(edit, edit.showCandidate("unexpected"))
        val processing = edit.openPanel(EditorPanel.AI).startProcessing()
        assertEquals(processing, processing.startProcessing())
        assertEquals(processing, processing.showCandidate(""))
        listOf(edit.openBrush(), edit.openPanel(EditorPanel.GEOMETRY), edit.openPanel(EditorPanel.ADJUST),
            processing, processing.showCandidate("candidate")).forEach { route ->
            assertTrue(runCatching { EditorState(workspace = route) }.exceptionOrNull() is IllegalArgumentException)
        }
        repeat(50) {
            assertEquals(edit, edit.openBrush().closeBrush().closeBrush())
        }
    }

    @Test fun handwritingAndProcessingKeepTheDraftAsTheTarget() {
        val edit = EditorWorkspace.main
        val sheet = edit.openPanel(EditorPanel.AI)
        assertEquals(WorkspaceMode.EDIT, sheet.mode)
        assertEquals(WorkspaceObject.Draft, sheet.target)
        assertEquals(WorkspaceOverlay.HANDWRITING, sheet.overlay)
        val processing = sheet.startProcessing()
        assertEquals(WorkspaceOverlay.PROCESSING, processing.overlay)
        assertEquals(processing, processing.openPanel(EditorPanel.GEOMETRY))
        assertEquals(sheet, processing.finishProcessing())
        assertEquals(edit, sheet.openPanel(EditorPanel.MAIN))
    }

    @Test fun candidateToolsShareTheirCandidateAndHaveExplicitReturnTargets() {
        val sheet = EditorWorkspace.main.openPanel(EditorPanel.AI)
        val compare = sheet.startProcessing().showCandidate("candidate-1")
        assertEquals(WorkspaceMode.COMPARE, compare.mode)
        assertEquals(WorkspaceObject.Candidate("candidate-1"), compare.target)
        EditorPanel.entries.forEach { panel ->
            assertEquals(compare, compare.openPanel(panel))
        }

        val brush = compare.openBrush()
        assertEquals(WorkspaceMode.BRUSH, brush.mode)
        assertEquals(compare.target, brush.target)
        assertEquals(compare, brush.closeBrush(applied = true))
        assertEquals(compare, brush.closeBrush())
        assertEquals(EditorWorkspace.main, compare.rejectCandidate(reprocess = false))
        assertEquals(sheet, compare.rejectCandidate(reprocess = true))
    }

    @Test fun ordinaryBrushAlwaysReturnsToEditAndCanOnlyOpenFromTheToolbar() {
        val sheet = EditorWorkspace.main.openPanel(EditorPanel.AI)
        assertEquals(sheet, sheet.openBrush())
        val brush = EditorWorkspace.main.openBrush()
        assertEquals(WorkspaceObject.Draft, brush.target)
        assertEquals(EditorWorkspace.main, brush.closeBrush())
        assertEquals(EditorWorkspace.main, brush.closeBrush(applied = true))
    }

    @Test fun previewRequestsCannotPublishAfterReplacementOrInputChange() {
        val requests = PreviewRequests()
        val input = PreviewIdentity("editing", "page", "geometry", "revision", "candidate")
        val first = requests.begin(input)
        assertTrue(requests.accepts(first, input))
        assertFalse(requests.accepts(first, input.copy(session = "new session")))
        assertFalse(requests.accepts(first, input.copy(page = "new page")))
        assertFalse(requests.accepts(first, input.copy(geometry = "new geometry")))
        assertFalse(requests.accepts(first, input.copy(revision = "new draft")))
        assertFalse(requests.accepts(first, input.copy(candidate = "new candidate")))
        val second = requests.begin(input)
        assertFalse(requests.accepts(first, input))
        assertTrue(requests.accepts(second, input))
        requests.invalidate()
        assertFalse(requests.accepts(second, input))
    }

    @Test fun commitFailureAndRenderingFailureHaveDifferentResults() {
        assertEquals(EditorTransactionResult.UNCHANGED, EditorTransactionResult.afterOperation(false, false))
        assertEquals(EditorTransactionResult.COMMITTED, EditorTransactionResult.afterOperation(true, false))
        assertEquals(EditorTransactionResult.COMMIT_FAILED, EditorTransactionResult.afterOperation(false, true))
        assertEquals(EditorTransactionResult.COMMITTED_PREVIEW_FAILED, EditorTransactionResult.afterOperation(true, true))
    }

    @Test fun retiringAFrameDisposesItAfterTheLastDrawAndOnlyOnce() {
        val events = mutableListOf<String>()
        val frame = PreviewLifetime { events += "disposed" }
        assertTrue(frame.acquire())
        assertTrue(frame.acquire())
        frame.retire()
        assertFalse(frame.acquire())
        frame.release()
        assertTrue(events.isEmpty())
        events += "draw finished"
        frame.release()
        frame.retire()
        assertEquals(listOf("draw finished", "disposed"), events)
    }

    @Test fun fitAndHitTestShareImageBoundsIndependentlyOfBitmapResolution() {
        val fit = CanvasDisplay.fit(Rect(12f, 20f, 412f, 220f), 2000f, 4000f)
        assertEquals(Rect(162f, 20f, 262f, 220f), fit.image)
        val point = Offset(.25f, .75f)
        assertEquals(Offset(187f, 170f), fit.screen(point))
        assertEquals(point, fit.normalized(fit.screen(point)))
        assertEquals(fit, CanvasDisplay.fit(Rect(12f, 20f, 412f, 220f), 250f, 500f))
    }

    @Test fun maximumFitAndActualZoomSurviveAChangeInToolHeight() {
        val pixels = Size(1000f, 1000f)
        val ordinary = WorkspaceCanvasLayout(Size(400f, 500f), pixels, 8f)
        val adjusted = WorkspaceCanvasLayout(Size(400f, 320f), pixels, 8f)
        assertEquals(384f, ordinary.display(CanvasAnchor()).image.width, .001f)
        assertEquals(304f, adjusted.display(CanvasAnchor()).image.width, .001f)
        val observation = CanvasAnchor(Offset(.38f, .55f), 1.2f)
        val ordinaryDisplay = ordinary.display(observation)
        val adjustedDisplay = adjusted.display(observation)
        assertEquals(1200f, ordinaryDisplay.image.width, .001f)
        assertEquals(ordinaryDisplay.image.width, adjustedDisplay.image.width, .001f)
        assertEquals(observation.center.x, adjustedDisplay.normalized(Offset(200f, 160f)).x, .001f)
        assertEquals(observation.center.y, adjustedDisplay.normalized(Offset(200f, 160f)).y, .001f)
        val zoomOnShortCanvas = CanvasAnchor(scale = .34f)
        assertEquals(340f, adjusted.display(zoomOnShortCanvas).image.width, .001f)
        assertEquals(340f, ordinary.display(zoomOnShortCanvas).image.width, .001f)
    }

    @Test fun appliedCropUsesTheNewFitAndZoomLimit() {
        val canvas = Size(416f, 416f)
        val small = WorkspaceCanvasLayout(canvas, Size(100f, 100f), 8f)
        val full = WorkspaceCanvasLayout(canvas, Size(1000f, 1000f), 8f)
        val inherited = CanvasAnchor(Offset(.45f, .55f), small.fitScale * 8f)
        val limited = full.constrainCropReturn(inherited)
        assertEquals(full.fitScale * 8f, limited.scale, .001f)
        assertEquals(inherited.center.x, limited.center.x, .001f)
        assertEquals(inherited.center.y, limited.center.y, .001f)
        assertEquals(limited.scale, full.transform(limited, Offset(208f, 208f), Offset.Zero, 2f).scale, .001f)
        assertEquals(CanvasAnchor(), small.constrainCropReturn(limited))
        assertEquals(CanvasAnchor(), full.constrainCropReturn(CanvasAnchor()))
        val compatible = CanvasAnchor(scale = full.fitScale * 2f)
        assertEquals(compatible, full.constrainCropReturn(compatible))
    }

    @Test fun zoomKeepsTheTouchedImageCoordinateAndFitClearsPan() {
        val layout = WorkspaceCanvasLayout(Size(400f, 400f), Size(1000f, 1000f), 8f)
        val touch = Offset(145f, 125f)
        val source = layout.display(CanvasAnchor()).normalized(touch)
        val zoomed = layout.transform(CanvasAnchor(), touch, Offset.Zero, 3f)
        val destination = layout.display(zoomed).normalized(touch)
        assertEquals(source.x, destination.x, .001f)
        assertEquals(source.y, destination.y, .001f)
        assertEquals(CanvasAnchor(), layout.transform(zoomed, touch, Offset.Zero, .1f))
    }

    @Test fun expandingTheSourceKeepsSavedCropCornersOnTheRenderedPage() {
        val l1 = Rect(42f, 64f, 242f, 304f)
        val selection = Rect(.25f, .125f, .75f, .875f)
        val expanded = checkNotNull(expandCropBounds(l1, selection))
        val display = CanvasDisplay(expanded)
        assertEquals(l1.topLeft, display.screen(selection.topLeft))
        assertEquals(l1.bottomRight, display.screen(selection.bottomRight))
        assertEquals(selection.topLeft, display.normalized(l1.topLeft))
        val target = Rect(12f, 24f, 332f, 424f)
        assertEquals(expanded, rectBetween(expanded, target, 0f))
        assertEquals(target, rectBetween(expanded, target, 1f))
    }

    @Test fun fullFrameUsesTheSameBoundsWhileTrapezoidsRequireAVisualHandoff() {
        val full = checkNotNull(axisAlignedSelection(listOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)))
        val frame = Rect(8f, 24f, 332f, 484f)
        assertEquals(frame, expandCropBounds(frame, full))
        assertEquals(null, axisAlignedSelection(listOf(.1f, 0f, .9f, 0f, 1f, 1f, 0f, 1f)))
    }

    @Test fun initialLoadingEditorStateAllowsBottomMainPanelWhileToolsRemainDisabled() {
        val loading = EditorState(
            sessionId = "session-1",
            pageId = "page-1",
            pageIds = listOf("page-1", "page-2")
        )
        assertTrue(loading.busy)
        assertEquals(EditorPanel.MAIN, loading.draftPanel)
        assertFalse(loading.canNavigateDraft)
        assertFalse(loading.toolsEnabled)
        assertFalse(loading.dirty)
        assertEquals(listOf("page-1", "page-2"), loading.pageIds)
    }

    @Test fun closingEditorStateDisablesToolsAndNavigationWhileKeepingVisualFrame() {
        val closing = EditorState(
            sessionId = "session-1",
            pageId = "page-1",
            busy = false,
            previewFailed = false,
            closed = true,
            pageIds = listOf("page-1", "page-2")
        )
        assertEquals(EditorPanel.MAIN, closing.draftPanel)
        assertFalse(closing.canNavigateDraft)
        assertFalse(closing.toolsEnabled)
        assertFalse(closing.dirty)
        assertEquals(listOf("page-1", "page-2"), closing.pageIds)
    }

    @Test fun resolveEditorPageCountPrefersAuthoritativeListFallsBackToSavedCountsAndAvoidsFakeDefaults() {
        assertEquals(
            2 to 3,
            resolveEditorPageCount(
                pageId = "page-2",
                pageIds = listOf("page-1", "page-2", "page-3"),
                initialPosition = 1,
                initialTotal = 1
            )
        )
        assertEquals(
            2 to 3,
            resolveEditorPageCount(
                pageId = "page-2",
                pageIds = emptyList(),
                initialPosition = 2,
                initialTotal = 3
            )
        )
        assertEquals(null, resolveEditorPageCount("page-2", emptyList(), 0, 0))
        assertEquals(null, resolveEditorPageCount("page-2", emptyList(), 3, 2))
        assertEquals(null, resolveEditorPageCount("page-2", emptyList(), -1, 2))
        assertEquals(null, resolveEditorPageCount("missing", listOf("page-1", "page-2"), 0, 0))
        assertEquals(null, resolveEditorPageCount("missing", listOf("page-1", "page-2"), 2, 2))
        assertEquals(null, resolveEditorPageCount(null, listOf("page-1", "page-2"), 1, 2))
    }
}
