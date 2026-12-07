package com.kitsunescan.feature

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.core.designsystem.UiPreferences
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
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        UiPreferences(context).update { it.copy(homeGrid = true, homeSortByName = false) }
        if (ids.isNotEmpty()) data().documents.deleteDocuments(ids.toSet())
    }

    @Test fun homeRestoresDisplayAndSortPreferences() {
        val unique = UUID.randomUUID().toString()
        val (a, _) = seed("Alpha-$unique", 1)
        val (b, _) = seed("Beta-$unique", 1)
        await("documents-grid")
        ui.onNodeWithTag("home-brand-icon").assertIsDisplayed()
        click("layout-toggle")
        click("sort-open")
        ui.onNodeWithText(ui.activity.getString(R.string.sort_name)).performClick()

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        with(UiPreferences(context).settings) {
            assertFalse(homeGrid)
            assertTrue(homeSortByName)
        }

        ui.activityRule.scenario.recreate()
        await("documents-list")
        ui.onNodeWithTag("documents-grid").assertDoesNotExist()
        await("document-$a")
        await("document-$b")
        val first = ui.onNodeWithTag("document-$a").fetchSemanticsNode().boundsInRoot.top
        val second = ui.onNodeWithTag("document-$b").fetchSemanticsNode().boundsInRoot.top
        assertTrue(first < second)

        click("layout-toggle")
        click("sort-open")
        ui.onNodeWithText(ui.activity.getString(R.string.sort_recent)).performClick()
        with(UiPreferences(context).settings) {
            assertTrue(homeGrid)
            assertFalse(homeSortByName)
        }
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

    @Test fun outputLayoutRoundTripAndStrictModeValidation() {
        val (doc, _) = seed("Output-"+UUID.randomUUID(), 1)
        click("document-$doc")
        click("document-export")
        await("output-paper-layout")
        ui.onNodeWithTag("output-filename").performScrollTo().performTextReplacement("review-output")
        ui.onNodeWithTag("output-paper-layout").performScrollTo()
        ui.onNodeWithTag("output-paper-layout").assertIsDisplayed().performClick()
        await("print-content")
        ui.onNodeWithText(ui.activity.getString(R.string.output_scope,1)).assertIsDisplayed()
        ui.onNodeWithTag("output-print").assertIsDisplayed()
        ui.onNodeWithTag("output-save-pdf").assertIsDisplayed()
        ui.onNodeWithTag("paper-selector").performScrollTo().performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.output_custom_paper)).performClick()
        ui.onNodeWithTag("paper-custom-width").assertExists()
        ui.onNodeWithTag("paper-selector").performScrollTo().performClick()
        ui.onNodeWithText("A4",substring=false).performClick()
        ui.onNodeWithTag("paper-custom-width").assertDoesNotExist()
        val original=ui.activity.getString(R.string.output_mode_original)
        ui.onNodeWithText(original).performScrollTo().performClick()
        ui.onNodeWithTag("output-print").assertIsNotEnabled()
        ui.onNodeWithTag("output-save-pdf").assertIsNotEnabled()
        ui.onNodeWithTag("output-layout-error").performScrollTo()
            .assertTextEquals(ui.activity.getString(R.string.output_unknown_error))
        ui.onNodeWithText(ui.activity.getString(R.string.output_mode_custom)).performScrollTo().performClick()
        // Unlock explicitly to isolate the size limit from an aspect mismatch.
        ui.onNodeWithTag("output-aspect").performScrollTo()
        if(ui.onNodeWithTag("output-aspect").fetchSemanticsNode().config[SemanticsProperties.ToggleableState]==ToggleableState.On){
            ui.onNodeWithTag("output-aspect").performClick()
        }
        ui.onNodeWithTag("output-custom-width").performScrollTo().performTextReplacement("1000")
        ui.onNodeWithTag("output-layout-error").performScrollTo()
            .assertTextEquals(ui.activity.getString(R.string.output_too_large))
        ui.onNodeWithTag("output-print").assertIsDisplayed().assertIsNotEnabled()
        ui.onNodeWithTag("output-guides").performScrollTo()
        if(ui.onNodeWithTag("output-guides").fetchSemanticsNode().config[SemanticsProperties.ToggleableState]==ToggleableState.On){
            ui.onNodeWithTag("output-guides").performClick()
        }
        ui.onNodeWithTag("output-print").assertIsNotEnabled()
        ui.onNodeWithTag("output-layout-error").assertTextEquals(ui.activity.getString(R.string.output_too_large))
        click("output-back")
        await("export-content")
        ui.onNodeWithTag("output-paper-layout").assertIsDisplayed()
        ui.onNodeWithTag("output-filename").assertTextContains("review-output")
    }

    @Test fun calibrationFormValidatesMeasurement() {
        val (doc, _) = seed("Calibration-"+UUID.randomUUID(), 1)
        click("document-$doc")
        click("document-print")
        await("output-calibration-entry")
        ui.onNodeWithTag("output-calibration-entry").performScrollTo().performClick()
        await("calibration-printer")
        ui.onNodeWithTag("calibration-printer").performScrollTo().performTextReplacement("CI printer")
        ui.onNodeWithTag("calibration-x").performScrollTo().performTextReplacement("98.5")
        ui.onNodeWithTag("calibration-y").performScrollTo().performTextReplacement("101")
        ui.onNodeWithTag("calibration-error").performScrollTo().assertTextEquals(
            ui.activity.getString(R.string.output_calibration_error,-1.5,1.0))
        ui.onNodeWithTag("calibration-save-record").performScrollTo().assertIsEnabled()
        ui.onNodeWithTag("calibration-x").performScrollTo().performTextReplacement("0")
        ui.onNodeWithTag("calibration-save-record").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithTag("calibration-error").assertDoesNotExist()
    }
}
