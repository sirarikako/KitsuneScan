package com.kitsunescan.feature

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Insets
import android.view.WindowInsets
import androidx.activity.BackEventCompat
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.core.data.ScanDatabase
import com.kitsunescan.core.designsystem.UiPreferences
import com.kitsunescan.engine.output.LayoutRules
import com.kitsunescan.engine.output.Margins
import com.kitsunescan.engine.output.Paper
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
    private val motion = object : MotionDurationScale {
        override var scaleFactor = 1f
    }
    @get:Rule val ui = createAndroidComposeRule<MainActivity>(effectContext = motion)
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

    @Test fun storageSearchSelectionAndOpen() {
        val (id, pages) = seed("S24 target", 1)
        val (other, _) = seed("S24 other", 1)
        await("document-$id")
        click("settings-open")
        await("settings-storage")
        ui.onNodeWithTag("settings-storage").performScrollTo().performClick()
        await("storage-total")
        click("storage-documents")
        click("storage-sort")
        ui.onNodeWithTag("storage-search").performTextInput("S24 target")
        await("storage-row-$id")
        ui.onNodeWithTag("storage-row-$other").assertDoesNotExist()
        ui.onNodeWithTag("storage-row-$id").performSemanticsAction(SemanticsActions.OnLongClick)
        await("storage-delete")
        ui.onNodeWithTag("storage-row-$id").assertIsSelected()
        click("storage-all")
        ui.onNodeWithTag("storage-delete").assertDoesNotExist()
        click("storage-row-$id")
        await("page-" + pages.single())
        click("document-back")
        await("storage-row-$id")
        ui.onNodeWithTag("storage-search").assertTextContains("S24 target")
        ui.onNodeWithTag("storage-row-$other").assertDoesNotExist()
        ui.onNodeWithTag("storage-sort").assertTextEquals(ui.activity.getString(R.string.storage_ascending))
        click("storage-row-$id")
        await("document-back")
        previewOutputBack("document-back", "storage-search", BackEventCompat.EDGE_LEFT, true)
        previewOutputBack("document-back", "storage-search", BackEventCompat.EDGE_RIGHT, false)
        ui.onNodeWithTag("storage-row-$id").assertIsDisplayed()
        click("settings-back")
        await("storage-total")
    }

    @Test fun physicalSizeUpdatesOnlySelectedKnownAndUnknownPages() {
        val (doc, pages) = seed("Page sizes", 3)
        val repo = data().documents
        val before = runBlocking {
            val first = repo.renderSnapshot(pages.first())
            repo.setPhysicalSizes(doc, mapOf(first.page.id to first.revision.id), Paper.A5.mm, false)
            repo.outputSnapshots(doc)
        }
        click("document-$doc")
        await("page-" + pages[2])
        ui.onNodeWithTag("page-" + pages[0]).performSemanticsAction(SemanticsActions.OnLongClick)
        click("page-" + pages[2])
        fun openSizes() {
            click("selection-more")
            click("selection-size")
            ui.onNodeWithText(ui.activity.resources.getQuantityString(R.plurals.selected_size_title, 2, 2))
                .assertIsDisplayed()
        }
        openSizes()
        ui.onNodeWithText(ui.activity.getString(R.string.editor_apply)).assertIsNotEnabled()
        captureLayout("s04-selection-size")
        ui.onNodeWithText(ui.activity.getString(R.string.cancel)).performClick()
        assertEquals(before.map { it.revision.id }, runBlocking { repo.outputSnapshots(doc).map { it.revision.id } })
        openSizes()
        ui.onNodeWithText(ui.activity.getString(R.string.output_standard_paper)).performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.editor_apply)).performClick()
        ui.waitUntil(10_000) {
            runBlocking { repo.renderSnapshot(pages[2]).geometry.physicalWidthMm == Paper.A4.mm.width }
        }
        val after = runBlocking { repo.outputSnapshots(doc) }
        assertEquals(before[1].revision.id, after[1].revision.id)
        for (index in listOf(0, 2)) {
            assertEquals(Paper.A4.mm.width, after[index].geometry.physicalWidthMm)
            assertEquals(Paper.A4.mm.height, after[index].geometry.physicalHeightMm)
            ui.onNodeWithTag("page-" + pages[index]).assertIsSelected()
        }
        click("selection-all")
        click("selection-all")
        click("selection-more")
        ui.onNodeWithTag("selection-size").assertIsNotEnabled()
    }

    @Test fun renameSelectsOnceFromHomeAndDetail() {
        val name = "Scan 文档 01"
        val (doc, _) = seed(name, 1)
        val field = ui.onNodeWithTag("rename-input")
        fun openRename(screenshot: String) {
            ui.onNodeWithText(ui.activity.getString(R.string.rename)).performClick()
            ui.waitUntil(10_000) {
                ui.onAllNodes(hasTestTag("rename-input") and isFocused()).fetchSemanticsNodes().isNotEmpty()
            }
            field.assertTextEquals(name)
            assertEquals(TextRange(0, name.length),
                field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            captureLayout(screenshot)
            field.performTextInput("ABC")
            field.assertTextEquals("ABC")
            field.performTextInputSelection(TextRange(1))
            field.performTextInput("2")
            field.assertTextEquals("A2BC")
            assertEquals(TextRange(2), field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        }
        click("card-menu-$doc")
        openRename("s01-rename")
        ui.onNodeWithText(ui.activity.getString(R.string.cancel)).performClick()
        click("document-$doc")
        await("document-back")
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.more_actions)).performClick()
        openRename("s04-rename")
        ui.activityRule.scenario.recreate()
        await("rename-input")
        field.assertTextEquals("A2BC")
        assertEquals(TextRange(2), field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        field.performTextClearance()
        ui.onNodeWithText(ui.activity.getString(R.string.save)).assertIsNotEnabled()
        field.performTextInput("Renamed")
        ui.onNodeWithText(ui.activity.getString(R.string.save)).performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Renamed").fetchSemanticsNodes().isNotEmpty() }
        field.assertDoesNotExist()
    }

    @Test fun homeRestoresDisplayAndSortPreferences() {
        val unique = UUID.randomUUID().toString()
        val (a, _) = seed("Alpha-$unique", 1)
        val (b, _) = seed("Beta-$unique", 1)
        await("documents-grid")
        ui.onNodeWithTag("home-brand-icon").assertIsDisplayed()
        ui.onNodeWithTag("home-brand-title").assertIsDisplayed()
        await("document-$b")
        val total = runBlocking { data().documents.observeDocuments().first().size }
        ui.onNodeWithTag("home-count").assertTextEquals(
            ui.activity.resources.getQuantityString(R.plurals.home_documents, total, total))
        click("layout-toggle")
        await("documents-list")
        click("sort-open")
        ui.onNodeWithTag("home-recent").assertIsSelected()
        click("home-name")
        ui.waitForIdle()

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
        await("documents-grid")
        click("sort-open")
        ui.onNodeWithTag("home-name").assertIsSelected()
        click("home-recent")
        ui.waitForIdle()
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
        fun checkSearchLine(tag: String) {
            val field = ui.onNodeWithTag("document-search-input").fetchSemanticsNode().boundsInRoot
            val line = ui.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertEquals(tag, field.center.y, line.center.y, 1.5f)
            assertTrue("Clipped search text: $tag", line.height >= with(ui.density) { 20.dp.toPx() } - 1f)
        }
        checkSearchLine("home-search-hint")
        ui.onNodeWithTag("document-search-input").performTextInput("搜索文档")
        checkSearchLine("home-search-line")
        ui.onNodeWithTag("document-search-input").performTextReplacement("Alpha-$unique")
        await("document-$a")
        ui.onNodeWithTag("document-$b").assertDoesNotExist()
        click("layout-toggle")
        await("documents-list")
        ui.onNodeWithTag("home-count").assertTextEquals(
            ui.activity.resources.getQuantityString(R.plurals.home_matches, 1, 1))
        click("sort-open")
        click("home-name")
        ui.onNodeWithTag("document-search-input").assertTextContains("Alpha-$unique")
        ui.onNodeWithTag("document-$b").assertDoesNotExist()
        ui.onNodeWithTag("document-search-input").performTextReplacement("Missing-$unique")
        await("home-count")
        ui.onNodeWithTag("home-count").assertTextEquals(
            ui.activity.resources.getQuantityString(R.plurals.home_matches, 0, 0))
        click("search-close")
        await("document-$b")
        ui.onNodeWithTag("documents-grid").assertDoesNotExist()
        ui.onNodeWithTag("documents-list").performScrollToNode(hasTestTag("document-$a"))
        ui.onNodeWithTag("document-$a").performTouchInput { longClick() }
        await("home-selection-share")
        ui.onNodeWithTag("home-summary").assertIsDisplayed()
        ui.onNodeWithTag("sort-open").assertIsNotEnabled()
        ui.onNodeWithTag("layout-toggle").assertDoesNotExist()
        ui.onNodeWithTag("import-sources").assertDoesNotExist()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        await("import-sources")
        ui.onNodeWithTag("selection-close").assertDoesNotExist()
        ui.onNodeWithTag("documents-list").assertIsDisplayed()
    }

    @Test fun filteredSelectAllAndCardShareMenu() {
        val query = UUID.randomUUID().toString()
        val (first, _) = seed("Alpha-$query", 1)
        val (second, _) = seed("Beta-$query", 1)
        val (excluded, _) = seed("Excluded-" + UUID.randomUUID(), 1)
        await("document-$excluded")
        click("search-open")
        ui.onNodeWithTag("document-search-input").performTextInput(query)
        ui.onNodeWithTag("document-search-input").performImeAction()
        await("document-$first")
        await("document-$second")
        ui.onNodeWithTag("document-$excluded").assertDoesNotExist()
        click("card-menu-$first")
        ui.onNodeWithTag("card-share").assertIsDisplayed()
        click("card-share")
        ui.waitUntil(20_000) { ui.onNodeWithTag("share-pdf").isDisplayed() }
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("share-sheet").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithTag("document-$first").performSemanticsAction(SemanticsActions.OnLongClick)
        ui.onNodeWithTag("home-count").assertTextEquals(
            ui.activity.resources.getQuantityString(R.plurals.home_matches, 2, 2))
        ui.onNodeWithTag("sort-open").assertIsNotEnabled()
        click("selection-all")
        ui.onNodeWithTag("document-$first").assertIsSelected()
        ui.onNodeWithTag("document-$second").assertIsSelected()
        ui.onNodeWithTag("selection-all").assertContentDescriptionEquals(ui.activity.getString(R.string.selection_clear_all))
        click("selection-all")
        await("home-selection-share")
        ui.onNodeWithTag("selection-close").assertIsDisplayed()
        ui.onNodeWithTag("selection-all").assertContentDescriptionEquals(ui.activity.getString(R.string.selection_select_all))
        ui.onNodeWithTag("document-$first").assertIsNotSelected()
        ui.onNodeWithTag("document-$second").assertIsNotSelected()
        ui.onNodeWithTag("home-selection-share").assertIsNotEnabled()
        ui.onNodeWithTag("selection-delete").assertIsNotEnabled()
        ui.onNodeWithTag("home-fabs").assertDoesNotExist()
        click("document-$first")
        ui.onNodeWithTag("home-selection-share").assertIsEnabled()
        click("document-$first")
        ui.onNodeWithTag("home-selection-share").assertIsNotEnabled()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        await("document-search-input")
        ui.onNodeWithTag("selection-close").assertDoesNotExist()
        ui.onNodeWithTag("document-search-input").assertTextContains(query)
        ui.onNodeWithTag("document-$excluded").assertDoesNotExist()
    }

    @Test fun homeSearchKeepsSummaryAndFirstRowInPlace() {
        val first = "document-" + seed("Search position", 1).first
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        UiPreferences(context).update { it.copy(homeGrid = true, homeSortByName = false) }
        ui.activityRule.scenario.recreate()
        await(first)
        val tags = listOf("home-summary", "sort-open", first)
        fun top(tag: String) = ui.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.top
        for (layout in listOf("documents-grid", "documents-list")) {
            if (layout == "documents-list") click("layout-toggle")
            await(layout)
            val initial = tags.associateWith { top(it) }
            val centerY = ui.onNodeWithTag("search-open").fetchSemanticsNode().boundsInRoot.center.y
            fun checkCenter(tag: String) {
                val bounds = ui.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
                assertEquals("$layout center of $tag", centerY, bounds.center.y, 1.5f)
            }
            fun sampleTransition(button: String) {
                ui.mainClock.autoAdvance = false
                try {
                    ui.onNodeWithTag(button).performClick()
                    repeat(3) {
                        ui.mainClock.advanceTimeBy(64)
                        checkCenter("home-search-capsule")
                        initial.forEach { (tag, y) -> assertEquals("$layout during $button: $tag", y, top(tag), 1f) }
                    }
                } finally {
                    ui.mainClock.autoAdvance = true
                }
            }
            sampleTransition("search-open")
            await("document-search-input")
            for (tag in listOf("home-search-capsule", "document-search-input")) {
                checkCenter(tag)
                val height = ui.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.height
                assertEquals(tag, with(ui.density) { 48.dp.toPx() }, height, 1f)
            }
            initial.forEach { (tag, y) -> assertEquals("$layout opening search: $tag", y, top(tag), 1f) }
            sampleTransition("search-close")
            await("search-open")
            initial.forEach { (tag, y) -> assertEquals("$layout closing search: $tag", y, top(tag), 1f) }
        }
    }

    @Test fun homeLastRowStaysAboveTheBarThroughoutBothStages() {
        repeat(24) { seed("Row $it", 1) }
        val docs = runBlocking { data().documents.observeDocuments().first() }
        val last = "document-" + docs.last().id
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        UiPreferences(context).update { it.copy(homeGrid = true, homeSortByName = false) }
        ui.activityRule.scenario.recreate()
        await("document-" + docs.first().id)
        val clock = ui.mainClock
        for (tag in listOf("documents-grid", "documents-list")) {
            if (tag == "documents-list") click("layout-toggle")
            await(tag)
            val first = ui.onNodeWithTag("document-" + docs.first().id)
            ui.onNodeWithTag(tag).performScrollToIndex(0)
            val top = first.fetchSemanticsNode().boundsInRoot.top
            first.performSemanticsAction(SemanticsActions.OnLongClick)
            await("home-selection-share")
            ui.onNodeWithTag("sort-open").assertIsNotEnabled()
            assertEquals("First row moved entering selection in $tag", top, first.fetchSemanticsNode().boundsInRoot.top, 2f)
            click("selection-close")
            await("home-fabs")
            ui.onNodeWithTag("sort-open").assertIsEnabled()
            assertEquals("First row moved leaving selection in $tag", top, first.fetchSemanticsNode().boundsInRoot.top, 2f)
            ui.onNodeWithTag(tag).performScrollToIndex(docs.lastIndex)
            await(last)
            val card = ui.onNodeWithTag(last)
            val original = card.fetchSemanticsNode().boundsInRoot
            fun checkLastRow() {
                val bounds = card.fetchSemanticsNode().boundsInRoot
                assertEquals("Last row moved in $tag", original.bottom, bounds.bottom, 2f)
                assertEquals("Last row clipped in $tag", original.height, bounds.height, 2f)
                val bar = ui.onAllNodesWithTag("home-selection-toolbar").fetchSemanticsNodes().singleOrNull()
                if (bar != null) assertTrue(bounds.bottom < bar.boundsInRoot.top)
            }
            clock.autoAdvance = false
            try {
                card.performSemanticsAction(SemanticsActions.OnLongClick)
                repeat(16) { clock.advanceTimeBy(32); checkLastRow() }
                ui.onNodeWithTag("home-selection-share").assertIsDisplayed()
                ui.onNodeWithTag("selection-close").performSemanticsAction(SemanticsActions.OnClick) { it() }
                repeat(16) { clock.advanceTimeBy(32); checkLastRow() }
                ui.onNodeWithTag("home-fabs").assertIsDisplayed()
            } finally {
                clock.autoAdvance = true
            }
        }
    }

    @Test fun homeControlsRunInSequenceAndReverseMidStage() {
        val (doc, _) = seed("Motion-" + UUID.randomUUID(), 1)
        await("document-$doc")
        val clock = ui.mainClock
        clock.autoAdvance = false
        try {
            ui.onNodeWithTag("home-fabs").assertExists()
            ui.onNodeWithTag("document-$doc").performSemanticsAction(SemanticsActions.OnLongClick)
            clock.advanceTimeBy(96)
            ui.onNodeWithTag("home-fabs").assertExists()
            ui.onNodeWithTag("home-selection-toolbar").assertDoesNotExist()
            clock.advanceTimeBy(160)
            ui.onNodeWithTag("home-fabs").assertDoesNotExist()
            ui.onNodeWithTag("home-selection-toolbar").assertExists()
            val intermediate = ui.onNodeWithTag("home-selection-toolbar").fetchSemanticsNode().boundsInRoot.height
            ui.onNodeWithTag("selection-close").performSemanticsAction(SemanticsActions.OnClick) { it() }
            clock.advanceTimeBy(64)
            ui.onNodeWithTag("selection-close").assertDoesNotExist()
            val reversed = ui.onNodeWithTag("home-selection-toolbar").fetchSemanticsNode().boundsInRoot.height
            assertTrue("Toolbar reversed from $intermediate to $reversed", reversed < intermediate)
            ui.onNodeWithTag("home-fabs").assertDoesNotExist()
            clock.advanceTimeBy(340)
            ui.onNodeWithTag("home-selection-toolbar").assertDoesNotExist()
            ui.onNodeWithTag("home-fabs").assertExists()

            ui.onNodeWithTag("document-$doc").performSemanticsAction(SemanticsActions.OnLongClick)
            clock.advanceTimeBy(500)
            ui.onNodeWithTag("home-selection-share").assertExists()
            ui.onNodeWithTag("selection-delete").assertExists()
            ui.onNodeWithTag("home-fabs").assertDoesNotExist()
            ui.onNodeWithTag("selection-close").performSemanticsAction(SemanticsActions.OnClick) { it() }
            clock.advanceTimeBy(160)
            ui.onNodeWithTag("home-selection-toolbar").assertExists()
            ui.onNodeWithTag("home-fabs").assertDoesNotExist()
            clock.advanceTimeBy(400)
            ui.onNodeWithTag("home-selection-toolbar").assertDoesNotExist()
            ui.onNodeWithTag("home-fabs").assertExists()

            motion.scaleFactor = 0f
            ui.onNodeWithTag("document-$doc").performSemanticsAction(SemanticsActions.OnLongClick)
            clock.advanceTimeBy(80)
            ui.onNodeWithTag("home-selection-toolbar").assertExists()
            ui.onNodeWithTag("home-fabs").assertDoesNotExist()
            ui.onNodeWithTag("selection-close").performSemanticsAction(SemanticsActions.OnClick) { it() }
            clock.advanceTimeBy(80)
            ui.onNodeWithTag("home-selection-toolbar").assertDoesNotExist()
            ui.onNodeWithTag("home-fabs").assertExists()
        } finally {
            motion.scaleFactor = 1f
            clock.autoAdvance = true
        }
    }

    @Test fun detailToolbarKeepsFirstThreeSlotsAndTopBarOnlySelects() {
        val (doc, pages) = seed("Selection-" + UUID.randomUUID(), 2)
        await("document-artwork")
        val homeArtwork = ui.onNodeWithTag("document-artwork").fetchSemanticsNode().boundsInRoot
        click("document-$doc")
        val tags = listOf("document-ai", "document-share", "document-print", "document-add")
        fun bounds(tag: String) = ui.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        tags.forEach(::await)
        assertEquals(homeArtwork, bounds("document-artwork"))
        val normal = tags.map(::bounds)
        val minTouch = with(ui.density) { 48.dp.toPx() }
        normal.forEach {
            assertTrue(it.width >= minTouch && it.height >= minTouch)
            assertEquals(normal.first().top, it.top, 1f)
            assertEquals(normal.first().bottom, it.bottom, 1f)
        }
        // Compare an interior point outside the glyph, away from the rounded corners.
        fun background(tag: String): androidx.compose.ui.graphics.Color {
            val image = ui.onNodeWithTag(tag).captureToImage()
            return image.toPixelMap()[image.width / 8, image.height / 3]
        }
        assertEquals(background("document-share"), background("document-add"))
        assertTrue(normal.zipWithNext().all { (a, b) -> a.left < b.left && kotlin.math.abs(a.width - b.width) <= 1 })
        ui.onNodeWithTag("page-${pages.first()}").performSemanticsAction(SemanticsActions.OnLongClick)
        await("selection-delete")
        assertEquals(homeArtwork, bounds("document-artwork"))
        assertEquals(normal, (tags.take(3) + "selection-delete").map(::bounds))
        ui.onNodeWithTag("document-add").assertDoesNotExist()
        ui.onNodeWithTag("document-back").assertDoesNotExist()
        ui.onNodeWithTag("selection-close").assertIsDisplayed()
        ui.onNodeWithTag("selection-all").assertContentDescriptionEquals(ui.activity.getString(R.string.selection_select_all))
        click("selection-all")
        ui.onNodeWithTag("selection-all").assertContentDescriptionEquals(ui.activity.getString(R.string.selection_clear_all))
        click("selection-all")
        val zero = ui.activity.resources.getQuantityString(R.plurals.selected_pages, 0, 0)
        ui.onNodeWithText(zero).assertIsDisplayed()
        ui.onNodeWithTag("selection-all").assertContentDescriptionEquals(ui.activity.getString(R.string.selection_select_all))
        ui.onNodeWithTag("document-add").assertDoesNotExist()
        ui.onNodeWithTag("drag-${pages.first()}").assertDoesNotExist()
        (tags.take(3) + "selection-delete").forEach { ui.onNodeWithTag(it).assertIsNotEnabled() }
        ui.activityRule.scenario.recreate()
        await("page-${pages.first()}")
        ui.onNodeWithText(zero).assertIsDisplayed()
        click("page-${pages.first()}")
        ui.onNodeWithTag("document-share").assertIsEnabled()
        click("page-${pages.first()}")
        ui.onNodeWithTag("document-share").assertIsNotEnabled()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        await("document-back")
        ui.onNodeWithTag("document-share").assertIsEnabled()
        ui.onNodeWithTag("page-${pages.first()}").performSemanticsAction(SemanticsActions.OnLongClick)
        await("selection-delete")
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        await("document-add")
        ui.onNodeWithTag("selection-close").assertDoesNotExist()
        ui.onNodeWithTag("page-${pages.first()}").assertIsDisplayed()
        ui.onNodeWithTag("document-add").performTouchInput { click(center) }
        await("import-pdf")
    }

    @Test fun detailDragAndSelectionKeepCommittedPageOrder() {
        val (doc, pages) = seed("Reorder-" + UUID.randomUUID(), 3)
        click("document-$doc")
        pages.forEach { await("page-$it") }
        fun page(i: Int) = ui.onNodeWithTag("page-" + pages[i])
        fun order() = runBlocking { data().documents.observePages(doc).first().map { it.id } }
        fun centerOf(i: Int) = page(i).fetchSemanticsNode().boundsInRoot.center
        val distance = centerOf(1) - centerOf(0)
        val firstHeight = page(0).fetchSemanticsNode().boundsInRoot.height
        ui.onNodeWithTag("detail-summary").assertTextEquals(ui.activity.getString(R.string.page_count, 3))
        ui.onNodeWithText(ui.activity.getString(R.string.document_saved)).assertDoesNotExist()
        ui.onNodeWithTag("drag-" + pages[0]).assertDoesNotExist()

        // Long press on the preview itself. Make room before release, without writing to Room.
        page(0).performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveBy(distance * .8f)
        }
        await("selection-delete")
        page(0).assertIsSelected()
        assertTrue(centerOf(0).x > centerOf(1).x)
        assertEquals(pages, order())
        ui.onNodeWithTag("pages-grid").performTouchInput { up() }
        val swapped = listOf(pages[1], pages[0], pages[2])
        ui.waitUntil(20_000) { order() == swapped }
        ui.waitForIdle()
        assertEquals(firstHeight, page(0).fetchSemanticsNode().boundsInRoot.height, 1f)
        page(0).assertIsSelected()
        click("page-" + pages[2])

        // Selection survives lift. Moving again without a fresh hold cannot reorder.
        page(0).performTouchInput { swipe(center, center - distance, durationMillis = 160) }
        assertEquals(swapped, order())
        page(0).performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveBy(-distance)
            cancel()
        }
        ui.waitForIdle()
        assertEquals(swapped, order())
        assertTrue(centerOf(0).x > centerOf(1).x)
        page(0).performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveBy(-distance)
            up()
        }
        ui.waitUntil(20_000) { order() == pages }
        page(0).assertIsSelected()
        page(2).assertIsSelected()
        page(1).assertIsNotSelected()
        click("selection-close")
        await("document-add")
        assertEquals(pages, order())
    }

    @Test fun detailEdgeScrollKeepsViewportOnCancelAndRejectedWrite() {
        val (doc, pages) = seed("Rollback-" + UUID.randomUUID(), 16)
        click("document-$doc")
        await("page-" + pages.first())
        val grid = ui.onNodeWithTag("pages-grid")
        val first = ui.onNodeWithTag("page-" + pages.first())
        val ninth = ui.onNodeWithTag("page-" + pages[8])
        val origin = grid.fetchSemanticsNode().boundsInRoot.topLeft
        val slot = first.fetchSemanticsNode().boundsInRoot.center - origin
        fun scroll() = grid.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        fun dragToFirst() {
            grid.performScrollToIndex(6)
            val start = ninth.fetchSemanticsNode().boundsInRoot.center - origin
            assertTrue(scroll() > 0f)
            grid.performTouchInput {
                down(start)
                advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
                moveTo(Offset(slot.x, 4f))
            }
            ui.waitUntil(10_000) { scroll() == 0f }
            grid.performTouchInput { moveTo(slot) }
            ui.waitForIdle()
            ninth.assertIsSelected()
            assertTrue(first.fetchSemanticsNode().boundsInRoot.left > origin.x + slot.x)
        }
        fun checkRollback() {
            ui.waitForIdle()
            assertEquals(0f, scroll(), .1f)
            assertEquals(slot, first.fetchSemanticsNode().boundsInRoot.center - origin)
            assertEquals(pages, runBlocking { data().documents.observePages(doc).first().map { it.id } })
            grid.performScrollToIndex(6)
            ninth.assertIsSelected()
        }

        dragToFirst()
        grid.performTouchInput { cancel() }
        checkRollback()

        // Reject the first final position after the transaction has staged temporary positions.
        val room = ScanDatabase.open(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            val db = room.openHelper.writableDatabase
            db.execSQL("""CREATE TRIGGER reject_grid_reorder BEFORE UPDATE OF position ON pages
                WHEN NEW.documentId = '$doc' AND NEW.position = 0
                BEGIN SELECT RAISE(ABORT, 'reject reorder'); END""")
            try {
                dragToFirst()
                grid.performTouchInput { up() }
                val error = ui.activity.getString(R.string.operation_failed)
                ui.waitUntil(10_000) { ui.onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
                checkRollback()
            } finally {
                db.execSQL("DROP TRIGGER reject_grid_reorder")
            }
        } finally {
            room.close()
        }
    }

    @Test fun detailLongPressAloneSelectsAndSubsequentSwipeScrolls() {
        val (doc, pages) = seed("Scroll-" + UUID.randomUUID(), 16)
        click("document-$doc")
        await("page-" + pages.first())
        val first = ui.onNodeWithTag("page-" + pages.first())
        first.performTouchInput { longClick() }
        await("selection-delete")
        first.assertIsSelected()
        ui.onNodeWithTag("pages-grid").performTouchInput { swipeUp() }
        ui.waitForIdle()
        first.assertIsNotDisplayed()
        assertEquals(pages, runBlocking { data().documents.observePages(doc).first().map { it.id } })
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
        await("home-selection-share")
        ui.onNodeWithTag("documents-list").performScrollToNode(hasTestTag("document-$second"))
        click("document-$second")
        val selectedText = ui.activity.resources.getQuantityString(R.plurals.selected_documents, 2, 2)
        ui.onNodeWithText(selectedText).assertIsDisplayed()
        click("home-selection-share")
        click("share-files")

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

    @Test fun nUpSelectorNavigatesBySheetAndStrictCellsBlockOversize() {
        val (doc, _) = seed("NUp-"+UUID.randomUUID(), 5)
        click("document-$doc")
        click("document-print")
        await("paper-selector")
        ui.onNodeWithTag("output-nup-FOUR").performScrollTo().performClick()
        ui.onNodeWithTag("output-gutter").performScrollTo().assertExists()
        ui.onNodeWithTag("output-order-COLUMNS").performScrollTo().assertExists()
        ui.onNodeWithText("1 / 2").assertExists()
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.action_next)).performScrollTo().performClick()
        ui.onNodeWithText("2 / 2").assertExists()
        ui.onNodeWithTag("output-print").assertIsEnabled()
        // A 100 × 150 mm strict size cannot fit a 4-up A4 cell (95 × 138 mm): blocked, never shrunk.
        ui.onNodeWithTag("output-mode-CUSTOM_SIZE").performScrollTo().performClick()
        ui.onNodeWithTag("output-custom-length").performScrollTo().performTextReplacement("150")
        ui.onNodeWithTag("output-print").assertIsNotEnabled()
        ui.onNodeWithTag("output-nup-ONE").performScrollTo().performClick()
        ui.onNodeWithTag("output-print").assertIsEnabled()
        ui.onNodeWithTag("output-gutter").assertDoesNotExist()
    }

    @Test fun nUpCorrectionHintsSummarizeAllCellsAndKeepOneUp() {
        val unique = "NUpCorr-" + UUID.randomUUID()
        val (doc, pageIds) = runBlocking {
            val d = data()
            val created = d.documents.createDocument(unique)
            ids.add(created.id)
            val bitmap = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.LTGRAY)
            val bytes = ByteArrayOutputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                bitmap.recycle()
                it.toByteArray()
            }
            repeat(6) { d.importer.import(created.id, "IMAGE") { ByteArrayInputStream(bytes) } }
            val rows = d.documents.observePages(created.id).first()
            val sizes = listOf(
                com.kitsunescan.engine.output.MmSize(50.0, 50.0),   // page 1: 0.0%
                com.kitsunescan.engine.output.MmSize(52.5, 50.0),   // page 2: +5.0% exact
                com.kitsunescan.engine.output.MmSize(47.5, 50.0),   // page 3: -5.0% exact
                com.kitsunescan.engine.output.MmSize(50.2, 50.0),   // page 4: +0.4% (no hint)
                com.kitsunescan.engine.output.MmSize(50.0, 50.0),   // page 5: 0.0% (partial last sheet)
                com.kitsunescan.engine.output.MmSize(49.0, 50.0)    // page 6: -2.0% (partial last sheet)
            )
            rows.forEachIndexed { i, row ->
                val draft = d.documents.beginDraft(row.id)
                val next = d.documents.savePhysicalSize(draft, sizes[i])
                d.documents.commitDraft(row.id, next.token, next.generation)
            }
            created.id to rows.map { it.id }
        }
        assertEquals(6, pageIds.size)
        click("document-$doc")
        click("document-print")
        await("paper-selector")
        ui.onNodeWithTag("output-mode-ORIGINAL_SIZE").performScrollTo().performClick()
        ui.onNodeWithTag("output-print").assertIsEnabled()

        // One-up reports the mismatch without stretching.
        ui.onNodeWithTag("output-original-deviation").assertDoesNotExist()
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.action_next)).performScrollTo().performClick()
        ui.onNodeWithTag("output-original-deviation").performScrollTo()
            .assertTextEquals(ui.activity.getString(R.string.output_original_deviation, 5.0))
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.action_previous)).performScrollTo().performClick()

        // 2-up: sheet 1 has correction only on cell 2; sheet 2 has -5.0% on cell 1; sheet 3 has -2.0% on cell 2.
        ui.onNodeWithTag("output-nup-TWO").performScrollTo().performClick()
        ui.onNodeWithTag("output-print").assertIsEnabled()
        ui.onNodeWithTag("output-corrected-page-1").assertDoesNotExist()
        ui.onNodeWithTag("output-corrected-page-2").performScrollTo()
            .assertTextEquals(ui.activity.getString(R.string.output_corrected_page_ratio, 2, 5.0))
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.action_next)).performScrollTo().performClick()
        ui.onNodeWithTag("output-corrected-page-3").performScrollTo()
            .assertTextEquals(ui.activity.getString(R.string.output_corrected_page_ratio, 3, -5.0))
        ui.onNodeWithTag("output-corrected-page-4").assertDoesNotExist()
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.action_next)).performScrollTo().performClick()
        ui.onNodeWithTag("output-corrected-page-5").assertDoesNotExist()
        ui.onNodeWithTag("output-corrected-page-6").performScrollTo()
            .assertTextEquals(ui.activity.getString(R.string.output_corrected_page_ratio, 6, -2.0))

        // 4-up: partial last sheet (pages 5-6) preserves page 6 hint in both ROWS and COLUMNS order.
        ui.onNodeWithTag("output-nup-FOUR").performScrollTo().performClick()
        ui.onNodeWithTag("output-print").assertIsEnabled()
        ui.onNodeWithText("2 / 2").assertExists()
        ui.onNodeWithTag("output-corrected-page-5").assertDoesNotExist()
        ui.onNodeWithTag("output-corrected-page-6").performScrollTo()
            .assertTextEquals(ui.activity.getString(R.string.output_corrected_page_ratio, 6, -2.0))
        ui.onNodeWithTag("output-order-COLUMNS").performScrollTo().performClick()
        ui.onNodeWithTag("output-corrected-page-6").performScrollTo()
            .assertTextEquals(ui.activity.getString(R.string.output_corrected_page_ratio, 6, -2.0))

        // 4-up sheet 1 shows multiple corrected pages simultaneously with signed percentages.
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.action_previous)).performScrollTo().performClick()
        ui.onNodeWithText("1 / 2").assertExists()
        ui.onNodeWithTag("output-corrected-page-1").assertDoesNotExist()
        ui.onNodeWithTag("output-corrected-page-2").performScrollTo()
            .assertTextEquals(ui.activity.getString(R.string.output_corrected_page_ratio, 2, 5.0))
        ui.onNodeWithTag("output-corrected-page-3").performScrollTo()
            .assertTextEquals(ui.activity.getString(R.string.output_corrected_page_ratio, 3, -5.0))
        ui.onNodeWithTag("output-corrected-page-4").assertDoesNotExist()
        ui.onNodeWithTag("output-order-ROWS").performScrollTo().performClick()
        ui.onNodeWithTag("output-corrected-page-2").performScrollTo()
            .assertTextEquals(ui.activity.getString(R.string.output_corrected_page_ratio, 2, 5.0))
        ui.onNodeWithTag("output-corrected-page-3").performScrollTo()
            .assertTextEquals(ui.activity.getString(R.string.output_corrected_page_ratio, 3, -5.0))
    }

    @Test fun partialSelectionShowsOriginalPageNumberInCorrectionHint() {
        val unique = "PartialCorr-" + UUID.randomUUID()
        val (doc, pageIds) = runBlocking {
            val d = data()
            val created = d.documents.createDocument(unique)
            ids.add(created.id)
            val bitmap = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.LTGRAY)
            val bytes = ByteArrayOutputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                bitmap.recycle()
                it.toByteArray()
            }
            repeat(7) { d.importer.import(created.id, "IMAGE") { ByteArrayInputStream(bytes) } }
            val rows = d.documents.observePages(created.id).first()
            rows.forEachIndexed { i, row ->
                val size = if (i == 6) com.kitsunescan.engine.output.MmSize(51.0, 50.0)
                else com.kitsunescan.engine.output.MmSize(50.0, 50.0)
                val draft = d.documents.beginDraft(row.id)
                val next = d.documents.savePhysicalSize(draft, size)
                d.documents.commitDraft(row.id, next.token, next.generation)
            }
            created.id to rows.map { it.id }
        }
        click("document-$doc")
        await("pages-grid")
        // Select original pages 3 (index 2) and 7 (index 6).
        ui.onNodeWithTag("pages-grid").performScrollToNode(hasTestTag("page-${pageIds[2]}"))
        ui.onNodeWithTag("page-${pageIds[2]}").performSemanticsAction(SemanticsActions.OnLongClick)
        await("selection-delete")
        ui.onNodeWithTag("pages-grid").performScrollToNode(hasTestTag("page-${pageIds[6]}"))
        click("page-${pageIds[6]}")
        click("document-print")
        await("paper-selector")
        ui.onNodeWithTag("output-mode-ORIGINAL_SIZE").performScrollTo().performClick()
        ui.onNodeWithTag("output-nup-TWO").performScrollTo().performClick()
        ui.onNodeWithTag("output-corrected-page-2").assertDoesNotExist()
        ui.onNodeWithTag("output-corrected-page-3").assertDoesNotExist()
        ui.onNodeWithTag("output-corrected-page-7").performScrollTo()
            .assertTextEquals(ui.activity.getString(R.string.output_corrected_page_ratio, 7, 2.0))
    }

    @Test fun oneUpOriginalRequiresFreshConsentForOversizeOnly() {
        val (doc, ids) = seed("Crop-" + UUID.randomUUID(), 1)
        runBlocking {
            val repo = data().documents
            val draft = repo.beginDraft(ids.single())
            val next = repo.savePhysicalSize(draft, com.kitsunescan.engine.output.MmSize(240.0, 360.0))
            repo.commitDraft(ids.single(), next.token, next.generation)
        }
        click("document-$doc")
        click("document-print")
        await("paper-selector")
        ui.onNodeWithTag("output-mode-ORIGINAL_SIZE").performScrollTo().performClick()
        ui.onNodeWithTag("output-aspect").assertDoesNotExist()
        ui.onNodeWithTag("output-print").assertIsNotEnabled()
        ui.onNodeWithTag("output-save-pdf").assertIsNotEnabled()
        ui.onNodeWithTag("output-allow-crop").performScrollTo().performClick()
        ui.onNodeWithTag("output-print").assertIsEnabled()
        ui.onNodeWithTag("output-save-pdf").assertIsEnabled()
        ui.onNodeWithTag("output-nup-TWO").performScrollTo().performClick()
        ui.onNodeWithTag("output-allow-crop").assertDoesNotExist()
        ui.onNodeWithTag("output-print").assertIsNotEnabled()
        ui.onNodeWithTag("output-nup-ONE").performScrollTo().performClick()
        ui.onNodeWithTag("output-allow-crop").assertExists()
        ui.onNodeWithTag("output-print").assertIsNotEnabled()
    }

    private fun previewOutputBack(tag: String, destination: String, edge: Int, cancel: Boolean) {
        val dispatcher = ui.activity.onBackPressedDispatcher
        val page = ui.onNodeWithTag(tag)
        val start = page.fetchSemanticsNode().positionInRoot.x
        val left = edge == BackEventCompat.EDGE_LEFT
        ui.runOnIdle { dispatcher.dispatchOnBackStarted(BackEventCompat(if (left) 0f else 900f, 120f, 0f, edge)) }
        ui.runOnIdle { dispatcher.dispatchOnBackProgressed(BackEventCompat(if (left) 180f else 720f, 120f, 0.5f, edge)) }
        val x = page.fetchSemanticsNode().positionInRoot.x
        assertTrue(if (left) x > start else x < start)
        ui.onNodeWithTag(destination).assertExists()
        if (cancel) {
            ui.runOnIdle { dispatcher.dispatchOnBackCancelled() }
            assertEquals(start, page.fetchSemanticsNode().positionInRoot.x, 1f)
            ui.onNodeWithTag(destination).assertDoesNotExist()
        } else {
            ui.runOnIdle { dispatcher.onBackPressed() }
            page.assertDoesNotExist()
            ui.onNodeWithTag(destination).assertIsDisplayed()
        }
    }

    @Test fun directPrintReturnsToDetailWithoutExport() {
        val (doc, _) = seed("PrintBack-"+UUID.randomUUID(), 1)
        click("document-$doc")
        click("document-print")
        await("paper-selector")
        previewOutputBack("print-content", "document-print", BackEventCompat.EDGE_LEFT, true)
        previewOutputBack("print-content", "document-print", BackEventCompat.EDGE_RIGHT, false)
        ui.onNodeWithTag("export-content").assertDoesNotExist()
    }

    @Test fun outputLayoutRoundTripAndStrictModeValidation() {
        val (doc, _) = seed("Output-"+UUID.randomUUID(), 1)
        click("document-$doc")
        click("document-share")
        click("share-files")
        await("output-paper-layout")
        ui.onNodeWithTag("output-filename").performScrollTo().performTextReplacement("review-output")
        ui.onNodeWithTag("output-paper-layout").performScrollTo()
        ui.onNodeWithTag("output-paper-layout").assertIsDisplayed().performClick()
        await("print-content")
        previewOutputBack("print-content", "export-content", BackEventCompat.EDGE_RIGHT, true)
        ui.onNodeWithText(ui.activity.getString(R.string.output_scope,1)).assertIsDisplayed()
        ui.onNodeWithTag("output-print").assertIsDisplayed()
        ui.onNodeWithTag("output-save-pdf").assertIsDisplayed()
        ui.onNodeWithTag("output-pages").assertDoesNotExist()
        ui.onNodeWithTag("output-original").assertDoesNotExist()
        ui.onNodeWithTag("output-guides").assertDoesNotExist()
        ui.onNodeWithTag("output-calibration-entry").assertDoesNotExist()
        val autoDirection=ui.onNodeWithTag("paper-auto")
        autoDirection.performScrollTo().assertIsSelected()
        for(label in listOf(R.string.output_landscape,R.string.output_portrait)){
            ui.onNodeWithText(ui.activity.getString(label)).performScrollTo().performClick().assertIsSelected()
            autoDirection.assertIsNotSelected()
        }
        autoDirection.performClick().assertIsSelected()
        ui.onNodeWithTag("paper-selector").performScrollTo().performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.output_custom_paper)).performClick()
        ui.onNodeWithTag("paper-custom-width").assertExists()
        ui.onNodeWithTag("paper-selector").performScrollTo().performClick()
        ui.onNodeWithText("A4",substring=false).performClick()
        ui.onNodeWithTag("paper-custom-width").assertDoesNotExist()
        val original=ui.activity.getString(R.string.output_mode_original)
        ui.onNodeWithText(original).performScrollTo().performClick()
        ui.onNodeWithTag("output-original").assertExists()
        ui.onNodeWithTag("output-fit-note").assertExists()
        ui.onNodeWithTag("output-manage-sizes").performScrollTo().performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.output_batch_size)).assertExists()
        ui.onNodeWithTag("output-manage-sizes").performScrollTo().performClick()
        ui.onNodeWithTag("output-layout-error").assertDoesNotExist()
        for ((tag,label) in listOf("output-print" to R.string.output_continue_print,
            "output-save-pdf" to R.string.output_continue_export)){
            ui.onNodeWithTag(tag).assertIsEnabled().performClick()
            ui.onNodeWithTag("output-fit-confirm").assertTextEquals(ui.activity.getString(label))
            if(tag=="output-print")captureLayout("s10-fit-confirm")
            ui.onNodeWithTag("output-fit-cancel").performClick()
            ui.onNodeWithTag("output-fit-confirm").assertDoesNotExist()
        }
        ui.onNodeWithText(ui.activity.getString(R.string.output_mode_custom)).performScrollTo().performClick()
        ui.onNodeWithTag("output-basis-BOTH").performScrollTo().performClick()
        // Unlock explicitly to isolate the size limit from an aspect mismatch.
        ui.onNodeWithTag("output-aspect").performScrollTo()
        if(ui.onNodeWithTag("output-aspect").fetchSemanticsNode().config[SemanticsProperties.ToggleableState]==ToggleableState.On){
            ui.onNodeWithTag("output-aspect").performClick()
        }
        ui.onNodeWithTag("output-custom-width").performScrollTo().performTextReplacement("1000")
        ui.onNodeWithTag("output-custom-width").performImeAction()
        ui.onNodeWithTag("output-layout-error").performScrollTo()
            .assertTextEquals(ui.activity.getString(R.string.output_too_large))
        ui.onNodeWithTag("output-print").assertIsDisplayed().assertIsNotEnabled()
        ui.onNodeWithTag("output-more").performScrollTo().assertIsDisplayed().performClick()
        await("output-guides")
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
        previewOutputBack("export-content", "document-share", BackEventCompat.EDGE_LEFT, false)
    }

    @Test fun compactPrintLayoutAndAdvancedControls() {
        val (doc, _) = seed("Print-"+UUID.randomUUID(), 2)
        click("document-$doc")
        click("document-print")
        await("paper-selector")
        ui.onNodeWithTag("output-pages").assertExists()
        val next = ui.onNodeWithContentDescription(ui.activity.getString(R.string.action_next))
        val previous = ui.onNodeWithContentDescription(ui.activity.getString(R.string.action_previous))
        previous.assertIsNotEnabled()
        next.performScrollTo().performClick()
        ui.onNodeWithText("2 / 2").assertIsDisplayed()
        next.assertIsNotEnabled()
        previous.performScrollTo().performClick()
        ui.onNodeWithText("1 / 2").assertIsDisplayed()
        ui.onNodeWithTag("output-mode-FIT").performScrollTo().performClick()
        ui.onNodeWithTag("output-more").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("output-print").assertIsDisplayed()
        captureLayout("s10-print")
        ui.onNodeWithTag("output-more").performClick()
        ui.onNodeWithTag("output-margin").performScrollTo().performTextReplacement("110")
        ui.onNodeWithTag("output-print").assertIsNotEnabled()
        ui.onNodeWithTag("output-margin").performTextReplacement("5")
        ui.onNodeWithTag("output-print").assertIsEnabled()
        ui.onNodeWithTag("output-separate").performScrollTo().performClick()
        ui.onNodeWithTag("output-margin").assertDoesNotExist()
        ui.onNodeWithTag("output-manual").performScrollTo().performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.output_horizontal),substring=true).performScrollTo()
        captureLayout("s10-position")
        ui.onNodeWithTag("output-manual").performScrollTo().performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.output_horizontal),substring=true).assertDoesNotExist()
        ui.onNodeWithTag("output-more").performScrollTo().performClick()
        ui.onNodeWithTag("output-guides").assertDoesNotExist()
        ui.onNodeWithTag("output-mode-CUSTOM_SIZE").performScrollTo().performClick()
        // New default basis is the long edge: one length, the other edge derived per page.
        ui.onNodeWithTag("output-custom-length").performScrollTo().assertExists()
        ui.onNodeWithTag("output-custom-width").assertDoesNotExist()
        ui.onNodeWithTag("output-print").assertIsEnabled()
        ui.onNodeWithTag("output-basis-BOTH").performScrollTo().performClick()
        val width = ui.onNodeWithTag("output-custom-width")
        val height = ui.onNodeWithTag("output-custom-height")
        width.performScrollTo().assertTextContains("66.67")
        height.performScrollTo().assertTextContains("100.00")
        ui.onNodeWithTag("output-print").assertIsEnabled()
        captureLayout("s10-custom")
        width.performScrollTo().performTextReplacement("90")
        ui.onNodeWithTag("output-mode-FIT").performScrollTo().performClick()
        ui.onNodeWithTag("output-mode-CUSTOM_SIZE").performScrollTo().performClick()
        width.assertTextContains("90")
        height.assertTextContains("135.00")
    }

    private fun captureLayout(name: String) {
        if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") != "true") return
        ui.waitForIdle()
        ui.awaitScreenshotFrames(name)
        val bitmap = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            val folder = java.io.File(ui.activity.cacheDir, "comparison-screenshots").apply { mkdirs() }
            java.io.File(folder, "$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    private fun assertCalibrationPage() {
        await("calibration-pdf")
        ui.onAllNodes(isDialog(), useUnmergedTree = true).assertCountEquals(0)
        ui.onAllNodes(isRoot()).assertCountEquals(1)
        ui.onNodeWithTag("settings-back").assertIsDisplayed()
        ui.onNodeWithText(ui.activity.getString(R.string.output_calibration)).assertIsDisplayed()
        ui.onNodeWithTag("output-calibration-entry").assertDoesNotExist()
    }

    @Test fun calibrationSharesSettingsWindowAndRestoresFormOnlyUntilBack() {
        click("settings-open")
        val entry = ui.onNodeWithTag("output-calibration-entry")
        val selector = ui.onNodeWithTag("paper-selector")
        await("output-calibration-entry")
        val root = ui.onRoot().fetchSemanticsNode().id
        entry.performScrollTo().performClick()
        assertCalibrationPage()
        assertEquals(root, ui.onRoot().fetchSemanticsNode().id)
        selector.performScrollTo().performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.output_custom_paper)).performClick()
        ui.onNodeWithTag("paper-custom-width").performScrollTo().performTextReplacement("188")
        val orientation = ui.runOnIdle { ui.activity.resources.configuration.orientation }
        val original = ui.runOnIdle { ui.activity.requestedOrientation }
        try {
            ui.activityRule.scenario.onActivity {
                it.requestedOrientation = if (orientation == Configuration.ORIENTATION_LANDSCAPE)
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            ui.waitUntil(30_000) { ui.runOnIdle { ui.activity.resources.configuration.orientation != orientation } }
            assertCalibrationPage()
            ui.onNodeWithTag("paper-custom-width").performScrollTo().assertTextContains("188")
            click("settings-back")
            await("output-calibration-entry")
            selector.assertDoesNotExist()
            entry.performScrollTo().performClick()
            assertCalibrationPage()
            ui.onNodeWithTag("paper-custom-width").assertDoesNotExist()
            ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            await("output-calibration-entry")
            selector.assertDoesNotExist()
        } finally {
            ui.activityRule.scenario.onActivity { it.requestedOrientation = original }
        }
    }

    @Test fun calibrationFormScrollsAboveKeyboardWithoutDoubleBottomPadding() {
        click("settings-open")
        await("output-calibration-entry")
        ui.onNodeWithTag("output-calibration-entry").performScrollTo().performClick()
        assertCalibrationPage()
        // Inject IME insets into the Activity; CI emulators can have a hardware keyboard.
        val decor = ui.runOnIdle { ui.activity.window.decorView }
        val original = ui.runOnIdle { checkNotNull(decor.rootWindowInsets) }
        val keyboard = ui.runOnIdle { decor.height / 3 }
        val nav = original.getInsets(WindowInsets.Type.navigationBars()).bottom
        val print = ui.onNodeWithTag("calibration-print")
        val scroll = ui.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag("calibration-print")))
        // Restoring the viewport need not align an already visible button to the same pixel.
        fun viewportHeight(): Float {
            print.performScrollTo().assertIsDisplayed()
            val viewport = scroll.fetchSemanticsNode().boundsInRoot
            val button = print.fetchSemanticsNode().boundsInRoot
            assertTrue(button.top >= viewport.top && button.bottom <= viewport.bottom)
            return viewport.height
        }
        val before = viewportHeight()
        try {
            ui.runOnIdle {
                decor.dispatchApplyWindowInsets(WindowInsets.Builder(original)
                    .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, keyboard))
                    .setVisible(WindowInsets.Type.ime(), true).build())
            }
            assertEquals((keyboard - nav).toFloat(), before - viewportHeight(), 2f)
        } finally {
            ui.runOnIdle { decor.dispatchApplyWindowInsets(original) }
        }
        assertEquals(before, viewportHeight(), 2f)
    }

    @Test fun calibrationMarginsAreTemporary() {
        val prefs = data().outputPreferences
        val previous = prefs.defaultPreset()
        val history = prefs.calibrations()
        val name = "Calibration-" + UUID.randomUUID()
        val preset = LayoutRules(margins = Margins(50.0, 50.0, 50.0, 50.0))
        try {
            prefs.savePreset(name, preset)
            prefs.setDefaultPreset(name)
            click("settings-open")
            await("output-calibration-entry")
            val entry = ui.onNodeWithTag("output-calibration-entry")
            entry.performScrollTo().assertIsDisplayed()
            captureLayout("s30-settings-entry")
            entry.performClick()
            await("calibration-limit")
            assertCalibrationPage()
            val limit = ui.onNodeWithTag("calibration-limit")
            val recover = ui.onNodeWithTag("calibration-recover")
            val preview = ui.onNodeWithTag("calibration-preview")
            val pdf = ui.onNodeWithTag("calibration-pdf")
            val print = ui.onNodeWithTag("calibration-print")
            limit.assertTextEquals(ui.activity.getString(R.string.output_calibration_margin_limit, 110.0, 197.0))
            preview.assertDoesNotExist()
            pdf.assertIsNotEnabled()
            print.performScrollTo().assertIsNotEnabled()
            captureLayout("s30-margins")
            recover.performScrollTo().performClick()
            limit.assertDoesNotExist()
            ui.onNodeWithTag("calibration-session").assertTextEquals(
                ui.activity.getString(R.string.output_calibration_session, 5))
            pdf.assertIsEnabled()
            print.performScrollTo().assertIsEnabled()
            preview.assertIsDisplayed()
            captureLayout("s30-recovered")

            ui.onNodeWithTag("calibration-undo").performScrollTo().performClick()
            pdf.assertIsNotEnabled()
            recover.performScrollTo().performClick()
            print.assertIsEnabled()
            if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") != "true") {
                ui.activityRule.scenario.recreate()
                assertCalibrationPage()
                ui.onNodeWithTag("calibration-session").assertExists()
                print.assertIsEnabled()
            }
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            await("output-calibration-entry")
            ui.onNodeWithTag("calibration-pdf").assertDoesNotExist()
            ui.onAllNodes(isDialog(), useUnmergedTree = true).assertCountEquals(0)
            entry.performScrollTo().assertIsDisplayed()
            captureLayout("s30-settings-return")
            entry.performClick()
            await("calibration-recover")
            pdf.assertIsNotEnabled()
            ui.onNodeWithTag("paper-selector").performScrollTo().performClick()
            ui.onNodeWithText("A6").performClick()
            limit.assertTextEquals(ui.activity.getString(R.string.output_calibration_small))
            recover.assertDoesNotExist()
            preview.assertDoesNotExist()
            pdf.assertIsNotEnabled()
            print.performScrollTo().assertIsNotEnabled()
            captureLayout("s30-small-paper")
            assertEquals(name, prefs.defaultPreset())
            assertEquals(preset, prefs.presets().single { it.name == name }.rules)
            assertEquals(history, prefs.calibrations())
        } finally {
            prefs.setDefaultPreset(previous)
            prefs.deletePreset(name)
        }
    }

    @Test fun printAccuracyTestShowsInstructionsAndOutputOnly() {
        click("settings-open")
        await("output-calibration-entry")
        ui.onNodeWithTag("output-calibration-entry").performScrollTo().performClick()
        assertCalibrationPage()
        ui.onNodeWithTag("paper-selector").assertIsDisplayed()
        captureLayout("s30-calibration")
        ui.onNodeWithTag("calibration-preview").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(ui.activity.getString(R.string.output_calibration_notice)).performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("calibration-pdf").performScrollTo().assertIsEnabled()
        ui.onNodeWithTag("calibration-print").performScrollTo().assertIsEnabled()
        listOf("calibration-printer", "calibration-x", "calibration-y", "calibration-error", "calibration-save-record")
            .forEach { ui.onNodeWithTag(it).assertDoesNotExist() }
        captureLayout("s30-instructions")
    }
}
