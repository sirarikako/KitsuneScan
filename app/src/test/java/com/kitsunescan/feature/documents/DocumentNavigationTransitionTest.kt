package com.kitsunescan.feature.documents

import com.kitsunescan.core.designsystem.ScanMotion
import com.kitsunescan.feature.settings.SettingsStart
import org.junit.Assert.*
import org.junit.Test

class DocumentNavigationTransitionTest {

    private val home = DocumentDestination.Home
    private val detailA = DocumentDestination.Detail("doc-a")
    private val detailB = DocumentDestination.Detail("doc-b")
    private val editorTap = DocumentDestination.Editor("p1", "s1", "doc-a", NavigationTrigger.USER_TAP)
    private val editorNextPage = DocumentDestination.Editor("p2", "s2", "doc-a", NavigationTrigger.USER_TAP)
    private val editorPostScan = DocumentDestination.Editor("p1", "s1", "doc-a", NavigationTrigger.POST_SCAN_HANDOFF)
    private val editorRecovery = DocumentDestination.Editor("p1", "s1", "doc-a", NavigationTrigger.RECOVERY)
    private val editorRestored = DocumentDestination.Editor("p1", "s1", "doc-a", NavigationTrigger.RESTORED)
    private val batch = DocumentDestination.Batch("job-1", "doc-a", NavigationTrigger.USER_TAP)
    private val batchRestored = DocumentDestination.Batch("job-1", "doc-a", NavigationTrigger.RESTORED)
    private val printOutput = DocumentDestination.Output("doc-a", true, emptyList(), emptyList(), "doc-a")
    private val exportOutput = DocumentDestination.Output("doc-a", false, emptyList(), emptyList(), "doc-a")
    private val settingsFromHome = DocumentDestination.Settings(SettingsStart.HOME, false, null)
    private val settingsFromEditor = DocumentDestination.Settings(SettingsStart.LOCAL_AI, true, "doc-a")

    @Test
    fun homeAndDetailUseHorizontalNavigation() {
        assertEquals(PageTransitionKind.HORIZONTAL_FORWARD, classifyNavigationTransition(home, detailA))
        assertEquals(PageTransitionKind.HORIZONTAL_BACKWARD, classifyNavigationTransition(detailA, home))
        assertEquals(PageTransitionKind.NONE, classifyNavigationTransition(detailA, detailA))
        assertEquals(PageTransitionKind.HORIZONTAL_FORWARD, classifyNavigationTransition(detailA, detailB))
    }

    @Test
    fun outputAndSettingsUseHorizontalNavigationAndReturnCleanly() {
        assertEquals(PageTransitionKind.HORIZONTAL_FORWARD, classifyNavigationTransition(detailA, printOutput))
        assertEquals(PageTransitionKind.HORIZONTAL_BACKWARD, classifyNavigationTransition(printOutput, detailA))
        assertEquals(PageTransitionKind.HORIZONTAL_FORWARD, classifyNavigationTransition(detailA, exportOutput))
        assertEquals(PageTransitionKind.HORIZONTAL_BACKWARD, classifyNavigationTransition(exportOutput, detailA))
        assertEquals(PageTransitionKind.HORIZONTAL_FORWARD, classifyNavigationTransition(home, settingsFromHome))
        assertEquals(PageTransitionKind.HORIZONTAL_BACKWARD, classifyNavigationTransition(settingsFromHome, home))
        assertEquals(PageTransitionKind.HORIZONTAL_FORWARD, classifyNavigationTransition(editorTap, settingsFromEditor))
        assertEquals(PageTransitionKind.HORIZONTAL_BACKWARD, classifyNavigationTransition(settingsFromEditor, editorTap))
    }

    @Test
    fun batchUsesVerticalExpandAndCollapse() {
        assertEquals(PageTransitionKind.VERTICAL_EXPAND, classifyNavigationTransition(detailA, batch))
        assertEquals(PageTransitionKind.VERTICAL_COLLAPSE, classifyNavigationTransition(batch, detailA))
        assertEquals(PageTransitionKind.VERTICAL_EXPAND, classifyNavigationTransition(home, batch))
        assertEquals(PageTransitionKind.VERTICAL_COLLAPSE, classifyNavigationTransition(batch, home))
        assertEquals(PageTransitionKind.NONE, classifyNavigationTransition(detailA, batchRestored))
    }

    @Test
    fun editorDistinguishesTriggersAndSharedImageReadiness() {
        // Without shared image ready, tap falls back to horizontal forward.
        assertEquals(
            PageTransitionKind.HORIZONTAL_FORWARD,
            classifyNavigationTransition(detailA, editorTap, sharedImageOpenReady = false)
        )
        // With shared image ready, detail user tap uses shared image open.
        assertEquals(
            PageTransitionKind.SHARED_IMAGE_OPEN,
            classifyNavigationTransition(detailA, editorTap, sharedImageOpenReady = true)
        )
        // Post-scan handoff and recovery always use ordinary horizontal transition, never shared image.
        assertEquals(
            PageTransitionKind.HORIZONTAL_FORWARD,
            classifyNavigationTransition(detailA, editorPostScan, sharedImageOpenReady = true)
        )
        assertEquals(
            PageTransitionKind.HORIZONTAL_FORWARD,
            classifyNavigationTransition(detailA, editorRecovery, sharedImageOpenReady = true)
        )
        // Restored activity state does not replay entry animation.
        assertEquals(
            PageTransitionKind.NONE,
            classifyNavigationTransition(detailA, editorRestored, sharedImageOpenReady = true)
        )
        // In-editor page-to-page switching keeps existing behavior (no full page transition).
        assertEquals(PageTransitionKind.NONE, classifyNavigationTransition(editorTap, editorNextPage))
        // Editor exit uses shared image close only when ready and returning to detail.
        assertEquals(
            PageTransitionKind.SHARED_IMAGE_CLOSE,
            classifyNavigationTransition(editorTap, detailA, sharedImageCloseReady = true)
        )
        assertEquals(
            PageTransitionKind.HORIZONTAL_BACKWARD,
            classifyNavigationTransition(editorTap, detailA, sharedImageCloseReady = false)
        )
    }

    @Test
    fun reversePairsAndDurationsMatchMotionSpec() {
        assertTrue(isReversePair(PageTransitionKind.HORIZONTAL_FORWARD, PageTransitionKind.HORIZONTAL_BACKWARD))
        assertTrue(isReversePair(PageTransitionKind.VERTICAL_EXPAND, PageTransitionKind.VERTICAL_COLLAPSE))
        assertTrue(isReversePair(PageTransitionKind.SHARED_IMAGE_OPEN, PageTransitionKind.SHARED_IMAGE_CLOSE))
        assertFalse(isReversePair(PageTransitionKind.HORIZONTAL_FORWARD, PageTransitionKind.VERTICAL_COLLAPSE))

        assertEquals(ScanMotion.pageMillis, transitionDurationMillis(PageTransitionKind.HORIZONTAL_FORWARD))
        assertEquals(ScanMotion.batchMillis, transitionDurationMillis(PageTransitionKind.VERTICAL_EXPAND))
        assertEquals(ScanMotion.sharedImageMillis, transitionDurationMillis(PageTransitionKind.SHARED_IMAGE_OPEN))
        assertEquals(0, transitionDurationMillis(PageTransitionKind.NONE))
    }

    @Test
    fun buildNavigationLayersKeepsActiveAndLeavingInSingleListAndExcludesEditor() {
        val settled = buildNavigationLayers(active = detailA, leaving = home, animating = false)
        assertEquals(1, settled.size)
        assertEquals(detailA, settled.single().destination)
        assertFalse(settled.single().isLeaving)

        val transitioning = buildNavigationLayers(active = detailA, leaving = home, animating = true)
        assertEquals(2, transitioning.size)
        assertEquals(home, transitioning[0].destination)
        assertTrue(transitioning[0].isLeaving)
        assertEquals(detailA, transitioning[1].destination)
        assertFalse(transitioning[1].isLeaving)

        // Exiting Editor is excluded from live composable layers (rendered by EditorExitBackdrop).
        val exitingEditor = buildNavigationLayers(active = detailA, leaving = editorTap, animating = true)
        assertEquals(1, exitingEditor.size)
        assertEquals(detailA, exitingEditor.single().destination)
        assertFalse(exitingEditor.single().isLeaving)
    }

    @Test
    fun reversalContinuesFromExactLastDisplayedVisualState() {
        val midProgress = 0.4f
        val forwardActiveAtMid = computeLayerVisual(PageTransitionKind.HORIZONTAL_FORWARD, isLeaving = false, progress = midProgress)
        val forwardLeavingAtMid = computeLayerVisual(PageTransitionKind.HORIZONTAL_FORWARD, isLeaving = true, progress = midProgress)

        // When reversing mid-flight (HORIZONTAL_FORWARD -> HORIZONTAL_BACKWARD), roles swap:
        // previous active becomes new leaving, previous leaving becomes new active.
        val reversedLeavingAtStart = computeLayerVisual(
            kind = PageTransitionKind.HORIZONTAL_BACKWARD,
            isLeaving = true,
            progress = 0f,
            startOverride = forwardActiveAtMid
        )
        val reversedActiveAtStart = computeLayerVisual(
            kind = PageTransitionKind.HORIZONTAL_BACKWARD,
            isLeaving = false,
            progress = 0f,
            startOverride = forwardLeavingAtMid
        )
        assertEquals(forwardActiveAtMid.txFraction, reversedLeavingAtStart.txFraction, 1e-5f)
        assertEquals(forwardActiveAtMid.alpha, reversedLeavingAtStart.alpha, 1e-5f)
        assertEquals(forwardLeavingAtMid.txFraction, reversedActiveAtStart.txFraction, 1e-5f)
        assertEquals(forwardLeavingAtMid.alpha, reversedActiveAtStart.alpha, 1e-5f)

        // At completion (progress == 1f), both reach their exact target endpoints.
        val reversedActiveAtEnd = computeLayerVisual(
            kind = PageTransitionKind.HORIZONTAL_BACKWARD,
            isLeaving = false,
            progress = 1f,
            startOverride = forwardLeavingAtMid
        )
        assertEquals(0f, reversedActiveAtEnd.txFraction, 1e-5f)
        assertEquals(1f, reversedActiveAtEnd.alpha, 1e-5f)
    }

    @Test
    fun reversalPreservesFrontPageTranslationOpacityAndStacking() {
        for ((forward, back) in listOf(
            PageTransitionKind.HORIZONTAL_FORWARD to PageTransitionKind.HORIZONTAL_BACKWARD,
            PageTransitionKind.VERTICAL_EXPAND to PageTransitionKind.VERTICAL_COLLAPSE,
            PageTransitionKind.SHARED_IMAGE_OPEN to PageTransitionKind.SHARED_IMAGE_CLOSE,
            PageTransitionKind.SHARED_IMAGE_OPEN to PageTransitionKind.HORIZONTAL_BACKWARD
        )) {
            assertFalse(forward.leavingOnTop)
            assertTrue(back.leavingOnTop)
            for (leaving in listOf(true, false)) {
                val displayed = computeLayerVisual(forward, leaving, .31f)
                assertEquals(displayed, computeLayerVisual(back, !leaving, 0f, displayed))
            }
        }
        assertEquals(PageTransitionKind.NONE, classifyNavigationTransition(editorTap, editorNextPage))
        assertEquals(NavigationLayerVisual(), computeLayerVisual(PageTransitionKind.HORIZONTAL_FORWARD, true, 0f))
    }
}
