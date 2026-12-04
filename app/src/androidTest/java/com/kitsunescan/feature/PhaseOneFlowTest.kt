package com.kitsunescan.feature

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.core.data.ScanData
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
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private var documentId: String? = null
    private fun data() = runBlocking {
        ScanData.get(InstrumentationRegistry.getInstrumentation().targetContext)
    }

    private fun seedPage(count: Int = 1): String = runBlocking {
        val data = data()
        val doc = data.documents.createDocument("CI-" + UUID.randomUUID())
        documentId = doc.id
        val bitmap = Bitmap.createBitmap(80,120,Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.LTGRAY)
        val bytes = ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG,100,it)
            bitmap.recycle(); it.toByteArray()
        }
        repeat(count) { data.importer.import(doc.id,"IMAGE") { ByteArrayInputStream(bytes) } }
        data.documents.observePages(doc.id).first().first().id
    }

    private fun awaitEnabled(tag:String) {
        ui.waitUntil(20_000) {
            ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
    }
    private fun click(tag:String) {
        awaitEnabled(tag)
        ui.onNodeWithTag(tag).performClick()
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
        click("editor-tab-0")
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
        click("editor-tab-0")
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
        click("editor-tab-0")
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

    @Test fun recreateActivityKeepsSavedDraftAndSelectedDocument() {
        val page=seedPage()
        open(page)
        click("editor-tab-0")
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
