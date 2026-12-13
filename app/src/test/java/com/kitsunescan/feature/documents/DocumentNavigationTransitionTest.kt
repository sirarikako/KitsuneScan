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
}
