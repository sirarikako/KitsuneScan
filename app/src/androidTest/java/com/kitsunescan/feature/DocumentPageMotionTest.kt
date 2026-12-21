package com.kitsunescan.feature

import android.graphics.Bitmap
import androidx.activity.BackEventCompat
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextRange
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.core.designsystem.UiPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DocumentPageMotionTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun detailPreviewCancelAndPopKeepScrolledGridAndList() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val data = runBlocking { ScanData.get(context) }
        val prefs = UiPreferences(context)
        val ids = mutableListOf<String>()
        try {
            runBlocking {
                val bitmap = Bitmap.createBitmap(80, 120, Bitmap.Config.ARGB_8888)
                val bytes = ByteArrayOutputStream().use {
                    bitmap.eraseColor(android.graphics.Color.CYAN)
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    it.toByteArray()
                }
                bitmap.recycle()
                repeat(28) {
                    val id = data.documents.createDocument("Motion-$it").id
                    ids += id
                    data.importer.import(id, "IMAGE") { ByteArrayInputStream(bytes) }
                }
            }
            prefs.update { it.copy(homeGrid = true, homeSortByName = false) }
            ui.activityRule.scenario.recreate()
            ui.waitUntil(20_000) { ui.onAllNodesWithTag("documents-grid").fetchSemanticsNodes().isNotEmpty() }
            val dispatcher = ui.activity.onBackPressedDispatcher
            for (layout in listOf("documents-grid", "documents-list")) {
                if (layout == "documents-list") {
                    ui.onNodeWithTag("home-display-open").performClick()
                    ui.onNodeWithTag("home-list").performClick()
                    ui.waitUntil(20_000) { ui.onAllNodesWithTag(layout).fetchSemanticsNodes().isNotEmpty() }
                }
                val tag = "document-" + ids[10]
                ui.onNodeWithTag(layout).performScrollToNode(hasTestTag(tag))
                val card = ui.onNodeWithTag(tag)
                val top = card.fetchSemanticsNode().positionInRoot.y
                card.performSemanticsAction(SemanticsActions.OnClick) { it() }
                val arrow = ui.onNodeWithTag("document-back")
                val start = arrow.fetchSemanticsNode().positionInRoot.x
                ui.runOnIdle { dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT)) }
                ui.runOnIdle { dispatcher.dispatchOnBackProgressed(BackEventCompat(180f, 100f, 0.5f, BackEventCompat.EDGE_LEFT)) }
                assertTrue(arrow.fetchSemanticsNode().positionInRoot.x > start)
                assertEquals(top, card.fetchSemanticsNode().positionInRoot.y, 1f)
                ui.runOnIdle { dispatcher.dispatchOnBackCancelled() }
                assertEquals(start, arrow.fetchSemanticsNode().positionInRoot.x, 1f)
                if (layout == "documents-grid") arrow.performClick()
                else ui.runOnIdle { dispatcher.onBackPressed() }
                assertEquals(top, card.assertIsDisplayed().fetchSemanticsNode().positionInRoot.y, 1f)
            }
            ui.onNodeWithTag("search-open").performClick()
            val input = ui.onNodeWithTag("document-search-input")
            val query = "Motion-10"
            input.performTextInput(query)
            input.performTextInputSelection(TextRange(0))
            input.performImeAction()
            ui.onNodeWithTag("document-" + ids[10]).performClick()
            ui.onNodeWithTag("document-back").performClick()
            input.assertTextContains(query)
            assertEquals(TextRange(query.length),
                input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            input.performTextInputSelection(TextRange(2))
            input.performTextInput("X")
            input.assertTextContains("MoXtion-10")
        } finally {
            prefs.update { it.copy(homeGrid = true, homeSortByName = false) }
            runBlocking { data.documents.deleteDocuments(ids.toSet()) }
        }
    }

    @Test fun homeSettingsCancelThenReturnThroughOuterStack() {
        ui.waitUntil(20_000) { ui.onAllNodesWithTag("settings-open").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("settings-open").performClick()
        val arrow = ui.onNodeWithTag("settings-back")
        val origin = arrow.fetchSemanticsNode().positionInRoot
        val dispatcher = ui.activity.onBackPressedDispatcher
        ui.runOnIdle { dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT)) }
        ui.runOnIdle { dispatcher.dispatchOnBackProgressed(BackEventCompat(150f, 100f, 0.5f, BackEventCompat.EDGE_LEFT)) }
        assertTrue(arrow.fetchSemanticsNode().positionInRoot.x > origin.x)
        ui.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        assertEquals(origin.x, arrow.fetchSemanticsNode().positionInRoot.x, 1f)
        ui.onNodeWithTag("settings-appearance").performScrollTo().performClick()
        ui.runOnIdle { dispatcher.onBackPressed() }
        ui.onNodeWithTag("settings-appearance").assertExists()
        ui.runOnIdle { dispatcher.onBackPressed() }
        ui.onNodeWithTag("settings-open").assertIsDisplayed()
    }
}
