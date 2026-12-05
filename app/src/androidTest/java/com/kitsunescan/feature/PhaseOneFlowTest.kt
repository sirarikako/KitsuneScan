package com.kitsunescan.feature

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.renderer.Adjustment
import com.kitsunescan.engine.renderer.PageFilter
import com.kitsunescan.R
import androidx.compose.ui.geometry.Offset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID

/** Uses real UI, Room, asset storage and renderer; seeds an image instead of driving an external picker. */
@RunWith(AndroidJUnit4::class)
class PhaseOneFlowTest {
    // v2 queues composition coroutines instead of resuming them inline during measure/layout.
    // Keep the existing semantic waits and assertions; do not retry layout exceptions.
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private var documentId: String? = null
    private fun data() = runBlocking {
        ScanData.get(InstrumentationRegistry.getInstrumentation().targetContext)
    }

    private fun seedPage(count: Int = 1, width: Int = 80, height: Int = 120): String = runBlocking {
        val data = data()
        val doc = data.documents.createDocument("CI-" + UUID.randomUUID())
        documentId = doc.id
        val bitmap = Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.LTGRAY)
        val bytes = ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG,100,it)
            bitmap.recycle(); it.toByteArray()
        }
        repeat(count) { data.importer.import(doc.id,"IMAGE") { ByteArrayInputStream(bytes) } }
        data.documents.observePages(doc.id).first().first().id
    }

    private fun awaitEnabled(tag:String) {
        try {
            ui.waitUntil(20_000) {
                ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("Timed out waiting for enabled $tag\n" + ui.onRoot().printToString(), e)
        }
    }
    private fun click(tag:String) {
        awaitEnabled(tag)
        ui.onNodeWithTag(tag).performClick()
    }
    private fun enterGeometry() {
        awaitEnabled("editor-tab-0")
        ui.onNodeWithTag("editor-tab-0").assertIsDisplayed().performTouchInput { click(center) }
        awaitGeometry()
    }

    private fun awaitGeometry() {
        awaitEnabled("editor-rotate")
        ui.onNodeWithTag("geometry-tools", useUnmergedTree = true).assertExists()
        ui.onNodeWithTag("editor-tab-0").assertDoesNotExist()
    }
    private fun open(page:String) {
        click("document-" + checkNotNull(documentId))
        click("page-" + page)
        awaitEnabled("editor-done")
    }
    private fun currentWidth(page:String) = runBlocking { data().documents.renderSnapshot(page).geometry.width }

    @After fun clean() {
        documentId?.let { id -> runBlocking { data().documents.deleteDocuments(setOf(id)) } }
    }

    @Test fun editUndoRedoCommitAndReopen() {
        val page=seedPage()
        open(page)
        enterGeometry()
        click("editor-rotate")
        click("geometry-apply")
        awaitEnabled("editor-undo")
        assertEquals(80,currentWidth(page)) // draft is not the official version
        click("editor-undo")
        awaitEnabled("editor-redo")
        click("editor-redo")
        awaitEnabled("editor-done")
        click("editor-done")
        awaitEnabled("page-"+page)
        assertEquals(120,currentWidth(page))
        click("page-"+page)
        awaitEnabled("editor-done")
        enterGeometry()
        click("editor-rotate")
        click("geometry-apply")
        awaitEnabled("editor-undo")
        click("editor-back")
        click("editor-discard")
        awaitEnabled("page-"+page)
        assertEquals(120,currentWidth(page))
    }

    @Test fun mockRejectThenApplyAndCommit() {
        val page=seedPage()
        open(page)
        click("editor-tab-3")
        click("mock-run")
        awaitEnabled("mock-reject")
        ui.onNodeWithTag("compare-handle").assertExists()
        ui.onNodeWithTag("compare-handle").performTouchInput { swipe(center, center + Offset(30f, 0f)) }
        click("mock-reject")
        awaitEnabled("mock-run")
        assertNull(runBlocking { data().documents.renderSnapshot(page).restoration })
        click("mock-run")
        click("mock-apply")
        awaitEnabled("editor-undo")
        click("editor-done")
        awaitEnabled("page-"+page)
        assertEquals("MOCK",runBlocking { data().documents.renderSnapshot(page).restoration?.actualBackend })
    }

    @Test fun cropCancelAndNavigatePages() {
        val page = seedPage(2)
        open(page)
        ui.onNodeWithTag("editor-previous").assertIsNotEnabled()
        enterGeometry()
        click("editor-rotate")
        click("geometry-cancel")
        awaitEnabled("editor-done")
        ui.onNodeWithTag("editor-undo").assertIsNotEnabled()
        click("editor-next")
        awaitEnabled("editor-done")
        awaitEnabled("editor-previous")
        ui.onNodeWithTag("editor-next").assertIsNotEnabled()
        click("editor-previous")
        awaitEnabled("editor-next")
        click("editor-done")
        awaitEnabled("page-" + page)
        assertEquals(80, currentWidth(page))
    }

    @Test fun dirtyPageNavigationSaveDiscardContinue() {
        val page = seedPage(2)
        open(page)
        fun rotate() {
            enterGeometry(); click("editor-rotate"); click("geometry-apply"); awaitEnabled("editor-undo")
        }
        rotate()
        click("editor-next")
        click("editor-continue")
        awaitEnabled("editor-undo")
        assertEquals(80, currentWidth(page))
        click("editor-next")
        click("editor-save")
        awaitEnabled("editor-previous")
        assertEquals(120, currentWidth(page))
        click("editor-previous")
        awaitEnabled("editor-next")
        rotate()
        click("editor-next")
        click("editor-discard")
        awaitEnabled("editor-previous")
        assertEquals(120, currentWidth(page))
        click("editor-done")
        awaitEnabled("page-" + page)
    }

    @Test fun adjustmentCancelAndFilterUndoRedo() {
        val page = seedPage()
        open(page)
        click("editor-tab-2")
        click("filter-GRAYSCALE")
        awaitEnabled("filter-GRAYSCALE")
        // Undo/redo enabled only outside the filter panel.
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        click("editor-undo")
        click("editor-redo")
        awaitEnabled("editor-undo")
        click("editor-tab-1")
        fun setSlider(tag: String) {
            awaitEnabled(tag)
            ui.onNodeWithTag(tag).performTouchInput { swipe(center, Offset(width * .8f, center.y)) }
        }
        setSlider("adjust-slider-" + R.string.editor_brightness)
        setSlider("adjust-slider-" + R.string.editor_contrast)
        click("adjust-cancel")
        awaitEnabled("editor-undo")
        click("editor-done")
        awaitEnabled("page-" + page)
        val a = runBlocking { Adjustment.parse(data().documents.renderSnapshot(page).adjustment?.parametersJson) }
        assertEquals(Adjustment(filter = PageFilter.GRAYSCALE), a)
    }

    @Test fun zoomRequestsNativeResolution() {
        val page = seedPage(width = 1800, height = 2400)
        open(page)
        ui.waitUntil(20_000) { ui.onAllNodesWithTag("editor-preview", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("editor-canvas").performTouchInput { doubleClick() }
        ui.waitUntil(20_000) { ui.onAllNodesWithTag("editor-native-1800x2400", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        click("editor-done")
        awaitEnabled("page-" + page)
    }

    @Test fun cropAccessibilityActionOpensGeometry() {
        val page = seedPage()
        open(page)
        awaitEnabled("editor-tab-0")
        ui.onNodeWithTag("editor-tab-0").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        awaitGeometry()
        click("geometry-cancel")
        awaitEnabled("editor-done")
        click("editor-done")
        awaitEnabled("page-" + page)
        assertEquals(80, currentWidth(page))
    }

    @Test fun recreateActivityKeepsSavedDraftAndSelectedDocument() {
        val page=seedPage()
        open(page)
        enterGeometry()
        click("editor-rotate")
        click("geometry-apply")
        awaitEnabled("editor-undo")
        ui.activityRule.scenario.recreate()
        awaitEnabled("editor-done")
        click("editor-done")
        awaitEnabled("page-"+page)
        assertEquals(120,currentWidth(page))
    }
}
