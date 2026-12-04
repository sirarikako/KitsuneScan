package com.kitsunescan.feature

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.R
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

@RunWith(AndroidJUnit4::class)
class DocumentHomeDetailTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val ids = mutableListOf<String>()
    private fun data() = runBlocking { ScanData.get(InstrumentationRegistry.getInstrumentation().targetContext) }

    private fun seed(name: String, count: Int): Pair<String, List<String>> = runBlocking {
        val d = data()
        val doc = d.documents.createDocument(name)
        ids.add(doc.id)
        val bitmap = Bitmap.createBitmap(80, 120, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.LTGRAY)
        val bytes = ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            bitmap.recycle()
            it.toByteArray()
        }
        repeat(count) { d.importer.import(doc.id, "IMAGE") { ByteArrayInputStream(bytes) } }
        doc.id to d.documents.observePages(doc.id).first().map { it.id }
    }

    private fun await(tag: String) {
        ui.waitUntil(20_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun click(tag: String) {
        ui.waitUntil(20_000) { ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag(tag).performClick()
    }

    @After fun clean() = runBlocking {
        if (ids.isNotEmpty()) data().documents.deleteDocuments(ids.toSet())
    }

    @Test fun homeSearchHorizontalListAndContextualSelection() {
        val unique = UUID.randomUUID().toString()
        val (a, _) = seed("Alpha-$unique", 1)
        val (b, _) = seed("Beta-$unique", 1)
        await("document-$b")
        click("search-open")
        ui.onNodeWithTag("document-search-input").performTextInput("Alpha-$unique")
        await("document-$a")
        ui.onNodeWithTag("document-$b").assertDoesNotExist()
        click("search-close")
        click("layout-toggle")
        await("documents-list")
        ui.onNodeWithTag("documents-grid").assertDoesNotExist()
        ui.onNodeWithTag("documents-list").performScrollToNode(hasTestTag("document-$a"))
        ui.onNodeWithTag("document-$a").performTouchInput { longClick() }
        await("selection-export")
        ui.onNodeWithTag("import-sources").assertDoesNotExist()
        click("selection-close")
        await("import-sources")
    }

    @Test fun detailDragAndSelectionKeepCommittedPageOrder() {
        val (doc, pages) = seed("Reorder-" + UUID.randomUUID(), 2)
        click("document-$doc")
        await("drag-${pages[0]}")
        await("drag-${pages[1]}")
        val first = ui.onNodeWithTag("drag-${pages[0]}")
        val second = ui.onNodeWithTag("drag-${pages[1]}")
        val distance = second.fetchSemanticsNode().boundsInRoot.center - first.fetchSemanticsNode().boundsInRoot.center
        first.performTouchInput { swipe(center, center + distance, durationMillis = 650) }
        ui.waitUntil(20_000) {
            runBlocking { data().documents.observePages(doc).first().map { it.id } } == pages.reversed()
        }
        ui.onNodeWithTag("page-${pages[0]}").performTouchInput { longClick() }
        await("selection-print")
        ui.onNodeWithTag("add-pages").assertDoesNotExist()
        click("selection-close")
        await("document-print")
        await("add-pages")
        assertEquals(pages.reversed(), runBlocking { data().documents.observePages(doc).first().map { it.id } })
    }

    @Test fun homeMultiDocumentExportShowsOnlySelectedTotalPages() {
        val unique = UUID.randomUUID().toString()
        val (first, _) = seed("First-$unique", 2)
        val (second, _) = seed("Second-$unique", 3)
        val (excluded, _) = seed("Excluded-$unique", 1)
        await("document-$excluded")
        click("layout-toggle")
        await("documents-list")
        ui.onNodeWithTag("documents-list").performScrollToNode(hasTestTag("document-$first"))
        ui.onNodeWithTag("document-$first").performTouchInput { longClick() }
        await("selection-export")
        ui.onNodeWithTag("documents-list").performScrollToNode(hasTestTag("document-$second"))
        click("document-$second")
        val selectedText = ui.activity.getString(R.string.selected_count, 2)
        ui.onNodeWithText(selectedText).assertIsDisplayed()
        click("selection-export")

        val title = ui.activity.getString(R.string.output_export)
        val expected = ui.activity.getString(R.string.output_scope, 5)
        ui.waitUntil(20_000) {
            ui.onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText(title).assertIsDisplayed()
        ui.onNodeWithTag("output-save").assertIsDisplayed()
        ui.onNodeWithTag("output-share").assertIsDisplayed()
        ui.onNodeWithTag("output-print").assertDoesNotExist()
        ui.onNodeWithText(expected).assertIsDisplayed()
        ui.onNodeWithText(ui.activity.getString(R.string.output_scope, 6)).assertDoesNotExist()
        ui.onNodeWithText(ui.activity.getString(R.string.output_scope, 2)).assertDoesNotExist()
        ui.onNodeWithText(ui.activity.getString(R.string.output_scope, 3)).assertDoesNotExist()
    }
}
