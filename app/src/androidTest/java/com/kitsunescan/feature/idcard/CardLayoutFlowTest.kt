package com.kitsunescan.feature.idcard

import android.app.Activity
import androidx.activity.BackEventCompat
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.provider.MediaStore
import android.provider.MediaStore.Images.Media
import android.view.WindowInsets
import android.view.inspector.WindowInspector
import android.print.PrintAttributes
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.intent.IntentCallback
import androidx.test.runner.intent.IntentMonitorRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.output.*
import com.kitsunescan.engine.renderer.Adjustment
import com.kitsunescan.engine.renderer.PageFilter
import com.kitsunescan.feature.awaitScreenshotFrames
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CardLayoutFlowTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val data get() = runBlocking { ScanData.get(app) }
    private var doc = ""
    private var ids = emptyList<String>()
    private val artifacts = File(app.cacheDir, "comparison-screenshots")
    private val capture get() = InstrumentationRegistry.getArguments().getString("comparisonScreenshots") == "true"

    // Deliberately non-personal synthetic test charts, with a corner orientation fiducial.
    private fun chart(index: Int): ByteArray {
        val portrait = index == 1
        val w = if (portrait) 540 else 856
        val h = if (portrait) 856 else 540
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            if (portrait) { canvas.translate(0f, h.toFloat()); canvas.rotate(-90f) }
            canvas.drawColor(listOf(0xffc7def5.toInt(), 0xffc4e7d8.toInt(), 0xfff7d5af.toInt())[index])
            val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff203549.toInt() }
            canvas.drawRect(0f, 0f, 48f, 48f, ink)
            ink.textSize = 38f
            canvas.drawText("TEST CHART   /   0" + (index + 1), 65f, 110f, ink)
            ink.textSize = 26f
            canvas.drawText("KitsuneScan    •    SAMPLE ONLY", 65f, 475f, ink)
            for (x in 0..8) {
                ink.color = Color.rgb(40 + x * 19, 98 + x * 13, 170 - x * 9)
                canvas.drawRect(65f + x * 82, 370f, 132f + x * 82, 410f, ink)
            }
            return ByteArrayOutputStream().use {
                check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally { bmp.recycle() }
    }

    private fun seed(count: Int) = runBlocking {
        val source = data
        doc = source.documents.createDocument("Sample charts").id
        repeat(count) { i ->
            val png = chart(i)
            source.importer.import(doc, "IMAGE") { ByteArrayInputStream(png) }
        }
        ids = source.documents.pages(doc).map { it.id }
    }

    @After fun cleanup() {
        if (doc.isNotBlank()) runBlocking { data.documents.deleteDocuments(setOf(doc)) }
    }

    private fun await(tag: String) {
        ui.waitUntil(30_000) { ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun click(tag: String) {
        await(tag)
        ui.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick) { it() }
    }

    private fun shot(name: String, tag: String? = null) {
        if (!capture) return
        if (tag != null) ui.onNodeWithTag(tag).performScrollTo()
        ui.waitForIdle()
        ui.awaitScreenshotFrames(name)
        artifacts.mkdirs()
        val bmp = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(artifacts, "$name.png").outputStream().use { check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bmp.recycle() }
    }

    private fun checkPage(side: Side, number: Int) {
        val label = app.getString(if (side == Side.FRONT) R.string.card_front else R.string.card_back)
        ui.onNodeWithTag("card-$side-label").assertTextEquals(app.getString(R.string.card_page, label, number))
    }

    @Test fun lightingSettingsCanPreviewALocalDocument() {
        seed(1)
        click("settings-open")
        click("settings-lighting")
        await("lighting-page")
        ui.onNodeWithTag("lighting-done").assertDoesNotExist()
        ui.onNodeWithTag("lighting-reset-all").assertExists()
        click("lighting-documents")
        await("card-doc-$doc")
        ui.onNodeWithTag("card-doc-$doc").assertTextContains(app.getString(R.string.page_count, 1))
        click("card-doc-$doc")
        click("card-pick-" + ids.single())
        await("lighting-preview")
        ui.waitForIdle()
        val preview = ui.onNodeWithTag("lighting-preview")
        val bounds = preview.fetchSemanticsNode().boundsInRoot
        click("lighting-advanced")
        ui.onNodeWithTag("lighting-TARGET").performScrollTo().assertIsDisplayed()
        assertEquals(bounds, preview.fetchSemanticsNode().boundsInRoot)
        click("settings-back")
        await("settings-lighting")
        click("settings-lighting")
        await("lighting-page")
        ui.waitForIdle()
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        await("settings-lighting")
    }

    @Test fun homeToolbarCanCombineDocumentsAndReopenEmpty() {
        seed(1)
        await("home-cards")
        ui.onNodeWithTag("home-cards").assertContentDescriptionEquals(app.getString(R.string.home_cards))
        ui.onNodeWithTag("home-scan").assertContentDescriptionEquals(app.getString(R.string.scan))
        ui.onNodeWithTag("import-sources").assertContentDescriptionEquals(app.getString(R.string.home_import))
        val second = runBlocking { data.documents.createDocument("Second").id }
        try {
            val page = runBlocking {
                data.importer.import(second, "IMAGE") { ByteArrayInputStream(chart(1)) }
                data.documents.pages(second).single().id
            }
            click("home-cards")
            await("card-FRONT")
            ui.onNodeWithTag("card-save").assertIsNotEnabled()
            click("card-FRONT")
            await("card-capture")
            ui.onNodeWithTag("card-album").assertIsDisplayed()
            await("card-doc-$doc")
            ui.onNodeWithTag("card-cover-$doc", useUnmergedTree = true).assertIsDisplayed()
            fun browserBounds() = ui.onNodeWithTag("card-browser").fetchSemanticsNode().boundsInRoot
            val before = browserBounds()
            click("card-doc-$doc")
            await("card-pick-" + ids.single())
            assertEquals(before, browserBounds())
            ui.onNodeWithTag("card-all-docs").assertContentDescriptionEquals(app.getString(R.string.back))
            ui.onNodeWithTag("card-detail-title").assertIsDisplayed().assertTextEquals("Sample charts")
            ui.onNodeWithTag("card-search-open").assertDoesNotExist()
            ui.onNodeWithTag("card-search-input").assertDoesNotExist()
            ui.mainClock.autoAdvance = false
            var sawExitingTitle = false
            try {
                click("card-all-docs")
                repeat(3) {
                    ui.mainClock.advanceTimeBy(64)
                    assertEquals(before, browserBounds())
                    val exitingTitles = ui.onAllNodesWithTag("card-detail-title").fetchSemanticsNodes()
                    if (exitingTitles.isNotEmpty()) {
                        sawExitingTitle = true
                        assertEquals(
                            listOf("Sample charts"),
                            exitingTitles.single().config[SemanticsProperties.Text].map { it.text }
                        )
                    }
                }
            } finally {
                ui.mainClock.autoAdvance = true
            }
            assertTrue("Expected outgoing detail title during exit transition", sawExitingTitle)
            await("card-doc-$doc")
            assertEquals(before, browserBounds())
            click("card-doc-$doc")
            await("card-pick-" + ids.single())
            ui.onNodeWithTag("card-detail-title").assertIsDisplayed().assertTextEquals("Sample charts")
            ui.waitForIdle()
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            await("card-doc-$doc")
            assertEquals(before, browserBounds())
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            ui.waitUntil(10_000) { ui.onAllNodesWithTag("card-browser").fetchSemanticsNodes().isEmpty() }
            click("card-FRONT")
            click("card-doc-$doc")
            click("card-pick-" + ids.single())
            await("card-save")
            click("card-BACK")
            click("card-doc-$second")
            await("card-pick-$page")
            ui.onNodeWithTag("card-detail-title").assertIsDisplayed().assertTextEquals("Second")
            click("card-pick-$page")
            await("card-BACK-rotate")
            checkPage(Side.FRONT, 1)
            checkPage(Side.BACK, 1)
            click("card-back")
            click("home-cards")
            await("card-FRONT")
            ui.onNodeWithTag("card-save").assertIsNotEnabled()
        } finally {
            runBlocking { data.documents.deleteDocuments(setOf(second)) }
        }
    }

    @Test fun cardPickerSearchExpandCollapseFilteringAndStableHeight() {
        val tag = UUID.randomUUID().toString().take(6)
        val created = mutableListOf<String>()
        fun seedDoc(name: String, chartIndex: Int): Pair<String, String> = runBlocking {
            val id = data.documents.createDocument(name).id
            created += id
            data.importer.import(id, "IMAGE") { ByteArrayInputStream(chart(chartIndex)) }
            id to data.documents.pages(id).single().id
        }
        try {
            val (zhDoc, _) = seedDoc("身份证件照-$tag", 0)
            val (enDoc, enPage) = seedDoc("Passport Front-$tag", 1)
            val (lowerDoc, _) = seedDoc("driver license-$tag", 2)
            val (otherDoc, _) = seedDoc("社保卡资料-$tag", 0)
            val topDoc = runBlocking { data.documents.observeDocuments().first().first().id }

            await("home-cards")
            click("home-cards")
            await("card-FRONT")
            click("card-FRONT")
            await("card-capture")
            ui.onNodeWithTag("card-album").assertIsDisplayed()
            await("card-search-open")
            await("card-doc-$topDoc")

            fun boundsSnapshot(vararg tags: String): Map<String, androidx.compose.ui.geometry.Rect> {
                val matcher = tags.map { hasTestTag(it) }.reduce { acc, m -> acc or m }
                return ui.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().associate { node ->
                    node.config[SemanticsProperties.TestTag] to node.boundsInRoot
                }
            }
            fun browserBounds() = ui.onNodeWithTag("card-browser").fetchSemanticsNode().boundsInRoot
            val initial = boundsSnapshot("card-browser", "card-browser-header", "card-doc-$topDoc")
            val restingBrowser = initial.getValue("card-browser")
            val restingHeader = initial.getValue("card-browser-header")
            val restingHeaderHeight = restingHeader.height
            val firstRowTop = initial.getValue("card-doc-$topDoc").top
            val restingListOffset = firstRowTop - restingHeader.bottom

            fun sampleTransition(button: String, expectRestingBounds: Boolean) {
                ui.mainClock.autoAdvance = false
                try {
                    ui.onNodeWithTag(button).performClick()
                    repeat(3) {
                        ui.mainClock.advanceTimeBy(64)
                        val snap = boundsSnapshot("card-browser", "card-browser-header", "card-search-capsule")
                        val browser = snap.getValue("card-browser")
                        val header = snap.getValue("card-browser-header")
                        assertEquals("header height changed during $button", restingHeaderHeight, header.height, 1.5f)
                        assertEquals("header detached during $button", browser.top, header.top, 1.5f)
                        if (expectRestingBounds) {
                            assertEquals("browser moved during $button", restingBrowser, browser)
                            assertEquals("header moved during $button", restingHeader, header)
                        }
                        snap["card-search-capsule"]?.let { capsule ->
                            assertEquals("capsule center during $button", header.center.y, capsule.center.y, 1.5f)
                        }
                    }
                } finally {
                    ui.mainClock.autoAdvance = true
                }
            }

            sampleTransition("card-search-open", expectRestingBounds = false)
            await("card-search-input")
            ui.onNodeWithTag("card-search-input").assertIsFocused()
            ui.onNodeWithTag("card-search-clear").assertDoesNotExist()
            ui.waitForIdle()
            val afterOpen = boundsSnapshot("card-browser-header", "card-doc-$topDoc")
            val searchHeader = afterOpen.getValue("card-browser-header")
            assertEquals(restingHeaderHeight, searchHeader.height, 1.5f)
            assertEquals(
                restingListOffset,
                afterOpen.getValue("card-doc-$topDoc").top - searchHeader.bottom,
                1.5f
            )
            fun checkSearchLine(nodeTag: String) {
                val snap = boundsSnapshot("card-search-input", nodeTag)
                val field = snap.getValue("card-search-input")
                val line = snap.getValue(nodeTag)
                assertEquals(nodeTag, field.center.y, line.center.y, 1.5f)
                assertTrue("Clipped search text: $nodeTag", line.height >= with(ui.density) { 20.dp.toPx() } - 1f)
            }
            checkSearchLine("card-search-hint")

            // English case-insensitive + leading/trailing spaces
            ui.onNodeWithTag("card-search-input").performTextInput("  passport  ")
            await("card-doc-$enDoc")
            await("card-search-clear")
            ui.waitForIdle()
            val searchBrowser = browserBounds()
            ui.onNodeWithTag("card-doc-$zhDoc").assertDoesNotExist()
            ui.onNodeWithTag("card-doc-$lowerDoc").assertDoesNotExist()
            ui.onNodeWithTag("card-doc-$otherDoc").assertDoesNotExist()
            checkSearchLine("card-search-line")

            // Chinese matching
            ui.onNodeWithTag("card-search-input").performTextReplacement("身份证")
            await("card-doc-$zhDoc")
            ui.onNodeWithTag("card-doc-$enDoc").assertDoesNotExist()
            ui.onNodeWithTag("card-doc-$otherDoc").assertDoesNotExist()
            assertEquals(searchBrowser, browserBounds())

            // Pure whitespace shows all documents
            ui.onNodeWithTag("card-search-input").performTextReplacement("   ")
            await("card-doc-$topDoc")
            ui.onNodeWithTag("card-search-clear").assertIsDisplayed()
            assertEquals(searchBrowser, browserBounds())

            // No search results keeps sheet height stable
            ui.onNodeWithTag("card-search-input").performTextReplacement("不存在的文档-$tag")
            await("card-search-empty")
            ui.onNodeWithTag("card-search-empty").assertTextEquals(app.getString(R.string.card_search_no_results))
            assertEquals(searchBrowser, browserBounds())

            // Clear button empties keyword while keeping search open and focused
            click("card-search-clear")
            await("card-doc-$topDoc")
            ui.onNodeWithTag("card-search-clear").assertDoesNotExist()
            ui.onNodeWithTag("card-search-input").assertIsFocused()
            assertEquals(searchBrowser, browserBounds())

            // IME Search action hides keyboard/clears focus while keeping search results and restoring resting height
            ui.onNodeWithTag("card-search-input").performTextInput("driver")
            await("card-doc-$lowerDoc")
            ui.onNodeWithTag("card-search-input").performImeAction()
            ui.waitUntil(10_000) { browserBounds() == restingBrowser }
            ui.onNodeWithTag("card-search-input").assertIsNotFocused()
            ui.onNodeWithTag("card-doc-$lowerDoc").assertIsDisplayed()
            ui.onNodeWithTag("card-doc-$enDoc").assertDoesNotExist()

            // Collapse animation keeps header and list stable
            sampleTransition("card-search-close", expectRestingBounds = true)
            await("card-search-open")
            await("card-doc-$topDoc")
            ui.onNodeWithTag("card-search-input").assertDoesNotExist()
            assertEquals(restingBrowser, browserBounds())
            assertEquals(firstRowTop, ui.onNodeWithTag("card-doc-$topDoc").fetchSemanticsNode().boundsInRoot.top, 1.5f)

            // Pick a page from search results, verify detail header name & height, then verify reopen resets search
            click("card-search-open")
            await("card-search-input")
            ui.onNodeWithTag("card-search-input").performTextInput("Passport")
            await("card-doc-$enDoc")
            click("card-doc-$enDoc")
            await("card-pick-$enPage")
            ui.waitUntil(10_000) { browserBounds() == restingBrowser }
            ui.onNodeWithTag("card-search-input").assertDoesNotExist()
            ui.onNodeWithTag("card-search-open").assertDoesNotExist()
            ui.onNodeWithTag("card-all-docs").assertContentDescriptionEquals(app.getString(R.string.back))
            ui.onNodeWithTag("card-detail-title").assertIsDisplayed().assertTextEquals("Passport Front-$tag")
            val detailHeader = ui.onNodeWithTag("card-detail-header").fetchSemanticsNode().boundsInRoot
            assertEquals(restingHeaderHeight, detailHeader.height, 1.5f)
            assertEquals(restingBrowser.top, detailHeader.top, 1.5f)
            click("card-pick-$enPage")
            await("card-save")
            checkPage(Side.FRONT, 1)

            click("card-BACK")
            await("card-search-open")
            await("card-doc-$topDoc")
            ui.onNodeWithTag("card-search-input").assertDoesNotExist()
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            ui.waitUntil(10_000) { ui.onAllNodesWithTag("card-browser").fetchSemanticsNodes().isEmpty() }

            click("card-back")
            await("search-open")
            ui.onNodeWithTag("document-search-input").assertDoesNotExist()
        } finally {
            if (created.isNotEmpty()) runBlocking { data.documents.deleteDocuments(created.toSet()) }
        }
    }

    private data class VisibleListScroll(
        val viewportHeight: Float,
        val firstVisibleTag: String,
        val firstVisibleOffsetPx: Float
    )

    private fun captureListScroll(listTag: String): VisibleListScroll {
        ui.waitForIdle()
        val listBounds = ui.onNodeWithTag(listTag).fetchSemanticsNode().boundsInRoot
        val visibleItems = ui.onAllNodes(
            SemanticsMatcher("card-doc-item") { node ->
                node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("card-doc-") == true
            }
        ).fetchSemanticsNodes()
            .filter { node ->
                val clipped = node.boundsInRoot
                clipped.height > 0.5f &&
                    clipped.bottom > listBounds.top + 0.5f &&
                    clipped.top < listBounds.bottom - 0.5f
            }
            .sortedBy { it.positionInRoot.y }
        assertTrue("Expected visible items in $listTag", visibleItems.isNotEmpty())
        val first = visibleItems.first()
        val firstTag = first.config[SemanticsProperties.TestTag]
        val offsetPx = listBounds.top - first.positionInRoot.y
        return VisibleListScroll(listBounds.height, firstTag, offsetPx)
    }

    @Test fun cardPickerSearchPreservesScrollCursorAndBackPriority() {
        val tag = UUID.randomUUID().toString().take(6)
        val created = mutableListOf<String>()
        val pagesByDoc = mutableMapOf<String, String>()
        fun seedDoc(name: String, chartIndex: Int): String = runBlocking {
            val id = data.documents.createDocument(name).id
            created += id
            data.importer.import(id, "IMAGE") { ByteArrayInputStream(chart(chartIndex)) }
            pagesByDoc[id] = data.documents.pages(id).single().id
            id
        }
        try {
            repeat(4) { i -> seedDoc("Alpha-$tag-$i", i % 3) }
            repeat(10) { i -> seedDoc("MatchDoc-$tag-${"%02d".format(i)}", i % 3) }
            val ordered = runBlocking { data.documents.observeDocuments().first() }
            val matchDocs = filterCardDocuments(ordered, "MatchDoc-$tag")
            assertEquals(10, matchDocs.size)
            val entryDoc = ordered.first()
            val normalTarget = ordered.last()
            val matchTarget = matchDocs.last()
            val matchSuffix = matchTarget.name.removePrefix("MatchDoc-$tag")

            // Entering S38 from an existing document still opens its detail directly with its document name and no search bar
            ui.waitUntil(30_000) {
                ui.onAllNodesWithTag("documents-grid").fetchSemanticsNodes().isNotEmpty() ||
                    ui.onAllNodesWithTag("documents-list").fetchSemanticsNodes().isNotEmpty()
            }
            val homeListTag = if (ui.onAllNodesWithTag("documents-grid").fetchSemanticsNodes().isNotEmpty()) {
                "documents-grid"
            } else {
                "documents-list"
            }
            ui.onNodeWithTag(homeListTag).performScrollToNode(hasTestTag("document-${entryDoc.id}"))
            click("document-${entryDoc.id}")
            await("page-${pagesByDoc.getValue(entryDoc.id)}")
            click("document-more")
            click("card-layout-open")
            await("card-save")
            click("card-FRONT")
            await("card-all-docs")
            ui.waitUntil(30_000) {
                ui.onAllNodes(hasTestTag("card-detail-title") and hasText(entryDoc.name)).fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("card-all-docs").assertContentDescriptionEquals(app.getString(R.string.back))
            ui.onNodeWithTag("card-detail-title").assertIsDisplayed().assertTextEquals(entryDoc.name)
            val entryPageTag = "card-pick-${pagesByDoc.getValue(entryDoc.id)}"
            ui.waitUntil(30_000) { ui.onAllNodesWithTag(entryPageTag).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag(entryPageTag).assertIsDisplayed().assertIsNotEnabled()
            ui.onNodeWithTag("card-search-open").assertDoesNotExist()
            ui.onNodeWithTag("card-search-input").assertDoesNotExist()
            val initialDetailHeaderHeight = ui.onNodeWithTag("card-detail-header").fetchSemanticsNode().boundsInRoot.height

            // System back from initial detail returns to normal document list
            ui.waitForIdle()
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            await("card-docs-list")
            await("card-search-open")

            // Scroll normal list down before opening search and capture exact scroll state under resting viewport
            val restingBrowser = ui.onNodeWithTag("card-browser").fetchSemanticsNode().boundsInRoot
            val normalHeaderHeight = ui.onNodeWithTag("card-browser-header").fetchSemanticsNode().boundsInRoot.height
            assertEquals(normalHeaderHeight, initialDetailHeaderHeight, 1.5f)
            ui.onNodeWithTag("card-docs-list").performScrollToNode(hasTestTag("card-doc-${normalTarget.id}"))
            ui.onNodeWithTag("card-doc-${normalTarget.id}").assertIsDisplayed()
            val normalScrollBefore = captureListScroll("card-docs-list")
            assertNotEquals("Normal list should scroll away from first document", "card-doc-${ordered.first().id}", normalScrollBefore.firstVisibleTag)

            val sheetDecor = ui.runOnIdle {
                val activityDecor = ui.activity.window.decorView
                WindowInspector.getGlobalWindowViews().lastOrNull { it !== activityDecor } ?: activityDecor
            }

            // Open search, type keyword, dismiss IME so viewport matches post-return resting viewport, scroll search results, enter detail
            click("card-search-open")
            await("card-search-input")
            ui.onNodeWithTag("card-search-input").performTextInput("MatchDoc-$tag")
            await("card-search-list")
            ui.onNodeWithTag("card-search-input").performImeAction()
            ui.waitUntil(10_000) {
                ui.onNodeWithTag("card-browser").fetchSemanticsNode().boundsInRoot == restingBrowser &&
                    ui.runOnUiThread { sheetDecor.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) != true }
            }
            val searchHeaderHeight = ui.onNodeWithTag("card-browser-header").fetchSemanticsNode().boundsInRoot.height
            assertEquals(normalHeaderHeight, searchHeaderHeight, 1.5f)
            ui.onNodeWithTag("card-doc-${matchDocs.first().id}").assertIsDisplayed()
            ui.onNodeWithTag("card-search-list").performScrollToNode(hasTestTag("card-doc-${matchTarget.id}"))
            ui.onNodeWithTag("card-doc-${matchTarget.id}").assertIsDisplayed()
            val searchScrollBefore = captureListScroll("card-search-list")
            assertNotEquals("Search list should scroll away from first match", "card-doc-${matchDocs.first().id}", searchScrollBefore.firstVisibleTag)
            assertEquals(normalScrollBefore.viewportHeight, searchScrollBefore.viewportHeight, 1.5f)

            click("card-doc-${matchTarget.id}")
            await("card-pick-${pagesByDoc.getValue(matchTarget.id)}")
            ui.onNodeWithTag("card-search-input").assertDoesNotExist()
            ui.onNodeWithTag("card-search-open").assertDoesNotExist()
            ui.onNodeWithTag("card-detail-title").assertIsDisplayed().assertTextEquals(matchTarget.name)
            assertEquals(normalHeaderHeight, ui.onNodeWithTag("card-detail-header").fetchSemanticsNode().boundsInRoot.height, 1.5f)
            assertEquals(restingBrowser, ui.onNodeWithTag("card-browser").fetchSemanticsNode().boundsInRoot)

            // Back arrow button: Detail -> Search list restores keyword, unfocused state, and exact scroll position
            click("card-all-docs")
            await("card-search-list")
            ui.onNodeWithTag("card-search-input").assertIsDisplayed().assertTextContains("MatchDoc-$tag")
            ui.onNodeWithTag("card-search-input").assertIsNotFocused()
            assertEquals(restingBrowser, ui.onNodeWithTag("card-browser").fetchSemanticsNode().boundsInRoot)
            val searchScrollAfterArrow = captureListScroll("card-search-list")
            assertEquals(searchScrollBefore.viewportHeight, searchScrollAfterArrow.viewportHeight, 1.5f)
            assertEquals(searchScrollBefore.firstVisibleTag, searchScrollAfterArrow.firstVisibleTag)
            assertEquals(searchScrollBefore.firstVisibleOffsetPx, searchScrollAfterArrow.firstVisibleOffsetPx, 1.5f)

            // Priority 2 Back (system back): Detail -> Search list restores keyword & exact scroll without auto-focusing IME
            click("card-doc-${matchTarget.id}")
            await("card-pick-${pagesByDoc.getValue(matchTarget.id)}")
            ui.onNodeWithTag("card-detail-title").assertIsDisplayed().assertTextEquals(matchTarget.name)
            ui.waitForIdle()
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            await("card-search-list")
            ui.onNodeWithTag("card-search-input").assertIsDisplayed().assertTextContains("MatchDoc-$tag")
            ui.onNodeWithTag("card-search-input").assertIsNotFocused()
            ui.onNodeWithTag("card-doc-${matchTarget.id}").assertIsDisplayed()
            assertEquals(restingBrowser, ui.onNodeWithTag("card-browser").fetchSemanticsNode().boundsInRoot)
            val searchScrollAfterBack = captureListScroll("card-search-list")
            assertEquals(searchScrollBefore.viewportHeight, searchScrollAfterBack.viewportHeight, 1.5f)
            assertEquals(searchScrollBefore.firstVisibleTag, searchScrollAfterBack.firstVisibleTag)
            assertEquals(searchScrollBefore.firstVisibleOffsetPx, searchScrollAfterBack.firstVisibleOffsetPx, 1.5f)

            // Re-editing appends at preserved cursor position instead of jumping to index 0
            ui.onNodeWithTag("card-search-input").performTextInput(matchSuffix)
            ui.onNodeWithTag("card-search-input").assertTextContains(matchTarget.name)
            await("card-doc-${matchTarget.id}")
            ui.onNodeWithTag("card-doc-${matchDocs.first().id}").assertDoesNotExist()

            // Verify Priority 1 Back with real IME (when visible) and simulated IME insets
            if (ui.runOnUiThread { sheetDecor.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true }) {
                instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                ui.waitUntil(10_000) {
                    ui.runOnUiThread { sheetDecor.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) != true }
                }
                ui.onNodeWithTag("card-search-input").assertIsDisplayed().assertTextContains(matchTarget.name)
            } else {
                ui.onNodeWithTag("card-search-input").performImeAction()
                ui.waitForIdle()
            }
            ui.waitUntil(10_000) {
                ui.runOnUiThread { sheetDecor.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) != true }
            }
            val originalInsets = ui.runOnIdle { checkNotNull(sheetDecor.rootWindowInsets) }
            val imeHeight = (sheetDecor.height / 3).coerceAtLeast(120)
            try {
                ui.runOnIdle {
                    sheetDecor.dispatchApplyWindowInsets(
                        WindowInsets.Builder(originalInsets)
                            .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, imeHeight))
                            .setVisible(WindowInsets.Type.ime(), true)
                            .build()
                    )
                }
                ui.waitForIdle()
                val inputBounds = ui.onNodeWithTag("card-search-input").fetchSemanticsNode().boundsInRoot
                assertTrue("Search input covered by IME: $inputBounds", inputBounds.bottom <= sheetDecor.height - imeHeight + 2f)

                // Priority 1 Back: IME visible only hides IME without exiting search or dismissing sheet
                instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                ui.waitForIdle()
                ui.onNodeWithTag("card-search-input").assertIsDisplayed().assertTextContains(matchTarget.name)
            } finally {
                ui.runOnIdle { sheetDecor.dispatchApplyWindowInsets(originalInsets) }
            }
            ui.waitForIdle()

            // Priority 3 Back: Search open without IME exits search and restores exact normal list scroll position
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            await("card-docs-list")
            await("card-search-open")
            ui.onNodeWithTag("card-search-input").assertDoesNotExist()
            ui.waitUntil(10_000) { ui.onNodeWithTag("card-browser").fetchSemanticsNode().boundsInRoot == restingBrowser }
            ui.onNodeWithTag("card-doc-${normalTarget.id}").assertIsDisplayed()
            val normalScrollAfter = captureListScroll("card-docs-list")
            assertEquals(normalScrollBefore.viewportHeight, normalScrollAfter.viewportHeight, 1.5f)
            assertEquals(normalScrollBefore.firstVisibleTag, normalScrollAfter.firstVisibleTag)
            assertEquals(normalScrollBefore.firstVisibleOffsetPx, normalScrollAfter.firstVisibleOffsetPx, 1.5f)

            // Priority 4 Back: Normal list dismisses sheet
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            ui.waitUntil(10_000) { ui.onAllNodesWithTag("card-browser").fetchSemanticsNodes().isEmpty() }

            // Reopening sheet from same document-based S38 session returns directly to initialDocument detail with its name
            click("card-FRONT")
            await("card-all-docs")
            ui.waitUntil(30_000) {
                ui.onAllNodes(hasTestTag("card-detail-title") and hasText(entryDoc.name)).fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("card-detail-title").assertIsDisplayed().assertTextEquals(entryDoc.name)
            ui.waitUntil(30_000) { ui.onAllNodesWithTag(entryPageTag).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag(entryPageTag).assertIsDisplayed().assertIsNotEnabled()
            ui.onNodeWithTag("card-search-input").assertDoesNotExist()
        } finally {
            if (created.isNotEmpty()) runBlocking { data.documents.deleteDocuments(created.toSet()) }
        }
    }

    @Test fun cardPickerDetailTitleEllipsizesLongNameAndKeepsHeaderHeightConsistent() {
        val tag = UUID.randomUUID().toString().take(6)
        val longName = "超长证件扫描文档名称用于验证单行省略显示与返回按钮不被挤压-VeryLongDocumentTitleForSingleLineEllipsisCheck-$tag-0123456789"
        val created = mutableListOf<String>()
        try {
            val (longDoc, longPage) = runBlocking {
                val id = data.documents.createDocument(longName).id
                created += id
                data.importer.import(id, "IMAGE") { ByteArrayInputStream(chart(0)) }
                id to data.documents.pages(id).single().id
            }

            await("home-cards")
            click("home-cards")
            await("card-FRONT")
            click("card-FRONT")
            await("card-search-open")
            await("card-doc-$longDoc")

            val normalHeader = ui.onNodeWithTag("card-browser-header").fetchSemanticsNode().boundsInRoot
            val normalTitle = ui.onNodeWithTag("card-all-docs-title").fetchSemanticsNode().boundsInRoot
            val restingBrowser = ui.onNodeWithTag("card-browser").fetchSemanticsNode().boundsInRoot

            // Measure search header height in resting state
            click("card-search-open")
            await("card-search-input")
            ui.onNodeWithTag("card-search-input").performImeAction()
            ui.waitUntil(10_000) { ui.onNodeWithTag("card-browser").fetchSemanticsNode().boundsInRoot == restingBrowser }
            val searchHeader = ui.onNodeWithTag("card-browser-header").fetchSemanticsNode().boundsInRoot
            assertEquals("Search header height must match normal list header", normalHeader.height, searchHeader.height, 1.5f)
            click("card-search-close")
            await("card-doc-$longDoc")

            // Enter detail and verify single-line ellipsis, unsqueezed back button, and header height/alignment consistency
            click("card-doc-$longDoc")
            await("card-pick-$longPage")
            ui.waitUntil(10_000) { ui.onNodeWithTag("card-browser").fetchSemanticsNode().boundsInRoot == restingBrowser }
            ui.onNodeWithTag("card-search-open").assertDoesNotExist()
            ui.onNodeWithTag("card-search-input").assertDoesNotExist()
            ui.onNodeWithTag("card-all-docs").assertContentDescriptionEquals(app.getString(R.string.back))
            ui.onNodeWithTag("card-detail-title").assertIsDisplayed().assertTextEquals(longName)

            val detailHeader = ui.onNodeWithTag("card-detail-header").fetchSemanticsNode().boundsInRoot
            val backBounds = ui.onNodeWithTag("card-all-docs").fetchSemanticsNode().boundsInRoot
            val titleNode = ui.onNodeWithTag("card-detail-title").fetchSemanticsNode()
            val titleBounds = titleNode.boundsInRoot
            val minTouchPx = with(ui.density) { 48.dp.toPx() }

            assertEquals("Detail header height must match normal list header", normalHeader.height, detailHeader.height, 1.5f)
            assertEquals("Detail header height must match search header", searchHeader.height, detailHeader.height, 1.5f)
            assertEquals("Detail header top must match resting browser top", restingBrowser.top, detailHeader.top, 1.5f)
            assertTrue("Back button width squeezed: $backBounds", backBounds.width >= minTouchPx - 1f)
            assertTrue("Back button height squeezed: $backBounds", backBounds.height >= minTouchPx - 1f)
            assertTrue("Detail title overlaps back button: back=$backBounds title=$titleBounds", titleBounds.left >= backBounds.right - 1f)
            assertTrue("Detail title overflows header right: header=$detailHeader title=$titleBounds", titleBounds.right <= detailHeader.right + 1f)
            assertEquals("Back button must be vertically centered in header", detailHeader.center.y, backBounds.center.y, 1.5f)
            assertEquals("Detail title must align vertically with normal list title", normalTitle.center.y, titleBounds.center.y, 2f)

            ui.onNodeWithTag("card-detail-title").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { readLayout ->
                val layouts = mutableListOf<TextLayoutResult>()
                assertTrue(readLayout(layouts))
                val layout = layouts.single()
                assertEquals("Long detail title must remain single-line", 1, layout.lineCount)
                assertTrue("Long detail title must be ellipsized", layout.isLineEllipsized(0))
            }
        } finally {
            if (created.isNotEmpty()) runBlocking { data.documents.deleteDocuments(created.toSet()) }
        }
    }

    @Test fun cardPickerEmptyStatesDistinguishNoDocumentsFromNoSearchResults() {
        val tag = UUID.randomUUID().toString().take(6)
        val created = mutableListOf<String>()
        assertTrue(
            "Expected clean document repository before empty-state test",
            runBlocking { data.documents.observeDocuments().first() }.isEmpty()
        )
        try {
            await("home-cards")
            click("home-cards")
            await("card-FRONT")
            click("card-FRONT")

            // No documents at all -> show empty_documents
            await("card-docs-empty")
            ui.onNodeWithTag("card-docs-empty").assertTextEquals(app.getString(R.string.empty_documents))
            ui.onNodeWithTag("card-search-empty").assertDoesNotExist()

            // Searching with a non-empty keyword when there are zero documents must still show empty_documents
            click("card-search-open")
            await("card-search-input")
            ui.onNodeWithTag("card-docs-empty").assertTextEquals(app.getString(R.string.empty_documents))
            ui.onNodeWithTag("card-search-input").performTextInput("不存在的关键词-$tag")
            ui.waitForIdle()
            ui.onNodeWithTag("card-docs-empty").assertIsDisplayed().assertTextEquals(app.getString(R.string.empty_documents))
            ui.onNodeWithTag("card-search-empty").assertDoesNotExist()

            // Once a document exists, the same unmatched search query transitions to card_search_no_results
            val docId = runBlocking {
                val id = data.documents.createDocument("已有文档-$tag").id
                created += id
                data.importer.import(id, "IMAGE") { ByteArrayInputStream(chart(0)) }
                id
            }
            await("card-search-empty")
            ui.onNodeWithTag("card-search-empty").assertTextEquals(app.getString(R.string.card_search_no_results))
            ui.onNodeWithTag("card-docs-empty").assertDoesNotExist()

            // Clearing the query shows the document
            click("card-search-clear")
            await("card-doc-$docId")
        } finally {
            if (created.isNotEmpty()) runBlocking { data.documents.deleteDocuments(created.toSet()) }
        }
    }

    @Test fun temporaryPhotoSurvivesCameraFileRemovalForOutput() {
        val file = File.createTempFile("test-card", ".png", app.cacheDir)
        val photo = try {
            file.writeBytes(chart(0))
            CardPhoto.read(file)
        } finally { file.delete() }
        val face = Face(photo.id, photo.width, photo.height)
        val plan = CardPlan(Faces(face), Paper.A6.mm, emptyList())
        val bytes = ByteArrayOutputStream()
        runBlocking {
            CardArtwork(data.renderer, plan, emptyMap(), mapOf(photo.id to photo)).pdf(bytes)
        }
        assertTrue(bytes.size() > 0)
    }

    @Test fun selectionReplacementSwapAndNoSourceMutation() {
        seed(3)
        val before = runBlocking { data.documents.outputSnapshots(doc) }
        click("document-$doc")
        await("page-" + ids[2])
        ui.onNodeWithTag("page-" + ids[2]).performSemanticsAction(SemanticsActions.OnLongClick)
        click("page-" + ids[1])
        click("selection-more")
        click("card-layout-open")
        await("card-save")
        checkPage(Side.FRONT, 2)
        checkPage(Side.BACK, 3)
        for (side in Side.entries) {
            ui.onNodeWithTag("card-$side-tune").assertDoesNotExist()
            val row = buildList {
                add("card-$side-label")
                if (side == Side.BACK) add("card-swap")
                add("card-$side-lighting")
                add("card-$side-rotate")
                add("card-$side-remove")
            }.map {
                ui.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot
            }
            row.zipWithNext().forEach { (left, right) ->
                assertEquals(left.center.y, right.center.y, 1f)
                assertTrue(left.right <= right.left)
            }
        }
        val frontLight = ui.onNodeWithTag("card-FRONT-lighting")
        val backLight = ui.onNodeWithTag("card-BACK-lighting")
        frontLight.assertIsOn().performClick().assertIsOff()
        backLight.assertIsOn()
        fun frameSize(side: Side) = ui.onNodeWithTag("card-$side").fetchSemanticsNode().size
        val originalSize = frameSize(Side.FRONT)
        assertEquals(originalSize.height * identityCard.aspect, originalSize.width.toDouble(), 1.0)
        assertEquals(originalSize, frameSize(Side.BACK))
        click("card-FRONT-rotate")
        ui.onNodeWithTag("card-FRONT-hint").assertTextEquals(app.getString(R.string.card_wrong_ratio))
        ui.onNodeWithTag("card-BACK-hint").assertDoesNotExist()
        ui.onNodeWithTag("card-warning").assertDoesNotExist()
        for (tag in listOf("card-save", "card-share", "card-print")) ui.onNodeWithTag(tag).assertIsEnabled()
        assertEquals(originalSize, frameSize(Side.FRONT))
        click("card-swap")
        checkPage(Side.FRONT, 3)
        checkPage(Side.BACK, 2)
        frontLight.assertIsOn()
        backLight.assertIsOff()
        ui.onNodeWithTag("card-FRONT-hint").assertDoesNotExist()
        ui.onNodeWithTag("card-BACK-hint").assertExists()
        click("card-BACK-rotate")
        ui.onNodeWithTag("card-BACK-hint").assertDoesNotExist()
        await("card-save")
        click("card-FRONT")
        await("card-pick-" + ids[0])
        ui.onNodeWithTag("card-pick-" + ids[1]).assertIsNotEnabled()
        click("card-pick-" + ids[0])
        await("card-save")
        checkPage(Side.FRONT, 1)
        assertEquals(originalSize, frameSize(Side.FRONT))
        click("card-FRONT-remove")
        assertEquals(originalSize, frameSize(Side.FRONT))
        assertEquals(originalSize, frameSize(Side.BACK))
        ui.onNodeWithTag("card-save").assertIsEnabled()
        click("card-FRONT")
        click("card-pick-" + ids[2])
        await("card-save")
        checkPage(Side.FRONT, 3)
        val dispatcher = ui.activity.onBackPressedDispatcher
        val arrow = ui.onNodeWithTag("card-back")
        val startX = arrow.fetchSemanticsNode().positionInRoot.x
        ui.runOnIdle { dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT)) }
        ui.runOnIdle { dispatcher.dispatchOnBackProgressed(BackEventCompat(150f, 100f, 0.5f, BackEventCompat.EDGE_LEFT)) }
        assertTrue(arrow.fetchSemanticsNode().positionInRoot.x > startX)
        ui.onNodeWithTag("selection-close").assertExists()
        ui.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        assertEquals(startX, arrow.fetchSemanticsNode().positionInRoot.x, 1f)
        checkPage(Side.FRONT, 3)
        ui.onNodeWithTag("card-save").assertIsEnabled()
        click("card-back")
        await("selection-close")
        assertEquals(before, runBlocking { data.documents.outputSnapshots(doc) })
    }

    @Test fun onePageKeepsItsBackSlotAndRejectsPrinterReflow() {
        seed(1)
        click("document-$doc")
        await("page-" + ids[0])
        click("document-more")
        click("card-layout-open")
        await("card-save")
        checkPage(Side.FRONT, 1)
        ui.onNodeWithTag("card-BACK-rotate").assertIsNotEnabled()
        click("card-swap")
        checkPage(Side.BACK, 1)
        val face = Face(ids.single(), 856, 540)
        val plan = CardPlan(Faces(back = face), Paper.A6.mm, emptyList())
        val driver = PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A6)
            .setMinMargins(PrintAttributes.Margins(0, 236, 0, 157)).build()
        assertNull(plan.checkPrinter(driver))
        assertEquals(LayoutProblem.MARGINS, plan.copy(faces = Faces(face)).checkPrinter(driver))
        assertEquals(LayoutProblem.PAPER_CHANGED, plan.checkPrinter(ScanPrintAdapter.attributes(Paper.A4.mm)))
        assertEquals(LayoutProblem.PAPER_CHANGED, plan.checkPrinter(ScanPrintAdapter.attributes(Paper.A6.mm.landscape())))
        val bytes = runBlocking {
            val page = data.documents.outputSnapshots(doc).single()
            ByteArrayOutputStream().use {
                CardArtwork(data.renderer, plan, mapOf(face.id to page)).png(it)
                it.toByteArray()
            }
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        try {
            assertEquals(Color.WHITE, bmp.getPixel(bmp.width / 2, rasterPixels(30.0)))
            assertNotEquals(Color.WHITE, bmp.getPixel(bmp.width / 2, rasterPixels(114.0)))
        } finally { bmp.recycle() }
    }

    private data class CardFrame(
        val top: Float, val actionBottom: Float, val barTop: Float, val height: Int,
        val nav: Int, val status: Int
    )

    private fun frame(): CardFrame {
        ui.waitForIdle()
        val top = ui.onNodeWithTag("card-back").fetchSemanticsNode().boundsInRoot.top
        val button = ui.onNodeWithTag("card-save").fetchSemanticsNode().boundsInRoot.bottom
        val bar = ui.onNodeWithTag("card-bottom-bar").fetchSemanticsNode().boundsInRoot
        return ui.runOnIdle {
            val decor = ui.activity.window.decorView
            val content = ui.activity.findViewById<android.view.ViewGroup>(android.R.id.content)
            val position = IntArray(2)
            content.getChildAt(0).getLocationOnScreen(position)
            val bounds = ui.activity.windowManager.currentWindowMetrics.bounds
            // Window pan can move every Compose node together, leaving root-relative checks green.
            val y = position[1] - bounds.top
            assertEquals("window panned", 0, y)
            val insets = decor.rootWindowInsets
            CardFrame(top + y, button + y, bar.top + y, bounds.height(),
                insets.getInsets(WindowInsets.Type.navigationBars()).bottom,
                insets.getInsets(WindowInsets.Type.statusBars()).top)
        }
    }

    private fun assertFrame(before: CardFrame, keyboard: Int) {
        val now = frame()
        assertTrue("top bar under status bar: $now", now.top >= now.status)
        assertEquals("top bar moved", before.top, now.top, 1f)
        assertEquals(before.height, now.height)
        // The normal button-to-navigation gap must be identical above the IME, not doubled.
        val edge = now.height - maxOf(keyboard, now.nav)
        val rest = before.height - before.nav
        assertEquals("action gap, ime=$keyboard", rest - before.actionBottom, edge - now.actionBottom, 2f)
        assertEquals("toolbar gap, ime=$keyboard", rest - before.barTop, edge - now.barTop, 2f)
        val scroll = ui.onNodeWithTag("card-scroll").fetchSemanticsNode().boundsInRoot
        assertTrue("scroll overlaps toolbar", scroll.bottom <= now.barTop + 1f)
    }

    @Suppress("DEPRECATION")
    @Test fun cardOnlyScrollsTheFormDuringImeOpenAndClose() {
        seed(2)
        click("document-$doc")
        await("page-" + ids[0])
        click("document-more")
        click("card-layout-open")
        await("card-save")
        val decor = ui.runOnIdle {
            val flags = android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST
            assertEquals(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
                ui.activity.window.attributes.softInputMode and flags)
            ui.activity.window.decorView
        }
        val original = ui.runOnIdle { checkNotNull(decor.rootWindowInsets) }
        val before = frame()
        assertFrame(before, 0)
        // Deterministic intermediate frames even on runners with hardware keyboard/animations off.
        val full = before.height / 3
        try {
            for (h in listOf(full / 4, full / 2, full, full / 2, full / 4)) {
                ui.runOnIdle {
                    decor.dispatchApplyWindowInsets(WindowInsets.Builder(original)
                        .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, h))
                        .setVisible(WindowInsets.Type.ime(), true).build())
                }
                assertFrame(before, h)
            }
        } finally { ui.runOnIdle { decor.dispatchApplyWindowInsets(original) } }
        assertFrame(before, 0)
    }

    @Test fun portraitWatermarkAndSharedFiles() {
        seed(2)
        val before = runBlocking { data.documents.outputSnapshots(doc) }
        await("document-$doc")
        ui.onNodeWithTag("document-$doc").performSemanticsAction(SemanticsActions.OnLongClick)
        await("selection-all")
        val toggle = ui.onNodeWithTag("selection-all")
        val clear = app.getString(R.string.selection_clear_all)
        val select = app.getString(R.string.selection_select_all)
        if (ui.onAllNodes(hasTestTag("selection-all") and hasContentDescription(select))
                .fetchSemanticsNodes().isNotEmpty()) click("selection-all")
        toggle.assertContentDescriptionEquals(clear).assertIsDisplayed()
        shot("s38-home-selection")
        click("selection-all")
        toggle.assertContentDescriptionEquals(select)
        click("selection-close")
        click("document-$doc")
        await("page-" + ids[0])
        ui.onNodeWithTag("page-" + ids[0]).performSemanticsAction(SemanticsActions.OnLongClick)
        await("selection-all")
        toggle.assertContentDescriptionEquals(select)
        ui.onNodeWithTag("selection-more").assertIsDisplayed()
        shot("s38-detail-selection")
        click("selection-all")
        toggle.assertContentDescriptionEquals(clear)
        click("selection-close")
        click("document-more")
        click("card-layout-open")
        await("card-save")
        checkPage(Side.FRONT, 1)
        checkPage(Side.BACK, 2)
        if (capture) {
            val front = ui.onNodeWithTag("card-FRONT").fetchSemanticsNode().boundsInRoot
            val back = ui.onNodeWithTag("card-BACK").fetchSemanticsNode().boundsInRoot
            val save = ui.onNodeWithTag("card-save").fetchSemanticsNode().boundsInRoot
            val density = app.resources.displayMetrics.density
            assertTrue(front.height <= 180f * density + 1f)
            assertEquals(front.height * identityCard.aspect, front.width.toDouble(), 1.0)
            val screen = ui.onRoot().fetchSemanticsNode().boundsInRoot
            assertEquals(screen.center.x, front.center.x, 1f)
            assertEquals(front.center.x, back.center.x, 1f)
            assertEquals(front.height, back.height, 1f)
            assertTrue(front.bottom < back.top && back.bottom <= save.top)
        }
        shot("s38-off")
        if (capture) {
            click("card-FRONT-rotate")
            shot("s38-frame-rotated")
            click("card-FRONT-remove")
            shot("s38-frame-empty")
            click("card-FRONT")
            click("card-all-docs")
            await("card-doc-$doc")
            shot("s38-sources")
            click("card-doc-$doc")
            click("card-pick-" + ids[0])
            await("card-save")
            checkPage(Side.FRONT, 1)
        }
        ui.onNodeWithTag("card-mark").assertDoesNotExist()
        val date = ui.onNodeWithTag("card-date")
        val limit = ui.onNodeWithTag("card-limit")
        date.performScrollTo().assertIsOff()
        limit.assertIsOff()
        assertEquals(date.fetchSemanticsNode().boundsInRoot.center.y,
            limit.fetchSemanticsNode().boundsInRoot.center.y, 1f)
        shot("s38-off-options", "card-limit")
        click("card-date")
        date.assertIsOn()
        shot("s38-on", "card-limit")
        val resting = frame()
        assertFrame(resting, 0)
        click("card-limit")
        limit.assertIsOn()
        val field = ui.onNodeWithTag("card-purpose")
        ui.waitUntil(10_000) { ui.onAllNodes(hasTestTag("card-purpose") and isFocused())
            .fetchSemanticsNodes().isNotEmpty() }
        fun ime(visible: Boolean) {
            if (!capture) return // Screenshot job explicitly enables the software keyboard.
            val type = WindowInsets.Type.ime()
            ui.waitUntil(10_000) {
                ui.runOnUiThread {
                    val insets = ui.activity.window.decorView.rootWindowInsets
                    insets.isVisible(type) == visible &&
                        if (visible) insets.getInsets(type).bottom > resting.nav
                        else insets.getInsets(type).bottom == 0
                }
            }
            ui.awaitScreenshotFrames("s38-ime-$visible")
            val keyboard = ui.runOnIdle { ui.activity.window.decorView.rootWindowInsets.getInsets(type).bottom }
            assertFrame(resting, keyboard)
        }
        ime(true)
        field.assertIsFocused().assertIsDisplayed()
        if (capture) {
            val input = field.fetchSemanticsNode().boundsInRoot
            assertTrue("field under toolbar", input.bottom <= frame().barTop)
            assertTrue("field clipped", input.height >= 55 * app.resources.displayMetrics.density)
        }
        shot("s38-keyboard")
        field.performTextInput("测试")
        field.assertTextContains("测试")
        shot("s38-input")
        if (capture) {
            // Scroll away with the IME still up. Focus must not pull the form back into view.
            val scroll = ui.onNodeWithTag("card-scroll")
            fun position() = scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
            val initial = position()
            scroll.performTouchInput { swipeDown() }
            ui.waitForIdle()
            val moved = position()
            assertTrue("manual scroll: $initial -> $moved", moved < initial)
            ui.awaitScreenshotFrames("s38-manual-scroll")
            assertEquals(moved, position(), 1f)
            ime(true)
            shot("s38-manual")
            field.assertIsFocused().performScrollTo()
        }
        click("card-limit")
        field.assertDoesNotExist()
        ime(false)
        click("card-limit")
        ime(true)
        field.assertIsFocused().assertTextContains("测试")
        field.performTextReplacement("测".repeat(31))
        field.assertTextContains("测".repeat(30))
        field.performTextReplacement("测试")
        field.performImeAction()
        ime(false)
        ui.waitForIdle()
        field.assertIsNotFocused().assertTextContains("测试")
        shot("s38-closed")
        shot("s38-purpose", "card-purpose")
        shot("s38-marked", "card-FRONT-label")
        readSharedFiles(captureMenu = true) { format, uri ->
            artifacts.mkdirs()
            val file = File(artifacts, "s38-test." + format.lowercase())
            checkNotNull(app.contentResolver.openInputStream(uri)).use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            if (format == "PNG") verifyPng(file) else verifyPdf(file)
            if (!capture) file.delete()
        }
        click("card-save")
        await("card-save-PDF")
        ui.onNodeWithTag("card-save-PNG").assertTextEquals(app.getString(R.string.card_save_album))
        ui.onNodeWithTag("card-save-PDF").assertTextEquals(app.getString(R.string.card_save_pdf))
        shot("s38-save-menu")
        val cancelPicker = instrumentation.addMonitor(pdfFilter(),
            Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true)
        try {
            click("card-save-PDF")
            ui.waitUntil(30_000) { cancelPicker.hits == 1 }
            await("card-save")
        } finally { instrumentation.removeMonitor(cancelPicker) }
        click("card-back")
        await("document-more")
        assertEquals(before, runBlocking { data.documents.outputSnapshots(doc) })
    }

    private fun readSharedFiles(captureMenu: Boolean = false, verify: (String, Uri) -> Unit) {
        val captured = CopyOnWriteArrayList<Intent>()
        val callback = IntentCallback { if (it.action == Intent.ACTION_CHOOSER) captured += it }
        val monitor = instrumentation.addMonitor(IntentFilter(Intent.ACTION_CHOOSER),
            Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true)
        IntentMonitorRegistry.getInstance().addIntentCallback(callback)
        try {
            for ((index, format) in listOf("PNG", "PDF").withIndex()) {
                click("card-share")
                await("card-share-PDF")
                ui.onNodeWithTag("card-share-PNG").assertTextEquals(app.getString(R.string.card_share_image))
                ui.onNodeWithTag("card-share-PDF").assertTextEquals(app.getString(R.string.card_share_pdf))
                if (captureMenu && index == 0) shot("s38-share-menu")
                click("card-share-$format")
                ui.waitUntil(40_000) { captured.size > index }
                val send = checkNotNull(captured[index].getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
                assertEquals(if (index == 0) "image/png" else "application/pdf", send.type)
                assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                val uri = checkNotNull(send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
                verify(format, uri)
            }
        } finally {
            IntentMonitorRegistry.getInstance().removeIntentCallback(callback)
            instrumentation.removeMonitor(monitor)
        }
    }

    @Test fun neverRestoredPageUsesSavedL4PixelsInCardPreviewPngAndPdf() {
        seed(1)
        val pageId = ids.single()
        click("document-$doc")
        click("page-$pageId")
        await("editor-tab-0")
        ui.onNodeWithTag("editor-tab-4").assertIsNotEnabled()
        click("editor-tab-1")
        val slider = "adjust-slider-" + R.string.editor_brightness
        await(slider)
        ui.onNodeWithTag(slider).performSemanticsAction(SemanticsActions.SetProgress) { it(-20f) }
        await("adjust-reset")
        click("editor-back")
        click("editor-tab-2")
        click("filter-GRAYSCALE")
        ui.onNodeWithTag("filter-GRAYSCALE").assertIsSelected()
        click("editor-back")
        click("editor-done")
        await("page-$pageId")
        val saved = runBlocking { data.documents.renderSnapshot(pageId) }
        assertNull(saved.restoration)
        assertEquals(Adjustment(brightness = -20, filter = PageFilter.GRAYSCALE),
            Adjustment.parse(saved.adjustment?.parametersJson))
        click("document-more")
        click("card-layout-open")
        await("card-save")

        // Source chart centre is (199,222,245). Brightness -20 gives (148,171,194);
        // grayscale then gives 166. Source-only, either edit alone, or white cannot pass.
        fun assertTone(pixel: Int, origin: String) {
            for (v in listOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)))
                assertTrue("$origin: expected grey 166, got " + Integer.toHexString(pixel), v in 164..168)
        }
        val preview = ui.onNodeWithTag("card-FRONT").captureToImage().asAndroidBitmap()
        for (dx in -1..1) assertTone(preview.getPixel(preview.width / 2 + dx, preview.height / 2), "preview")
        shot("s38-no-ai-saved-l4")
        fun assertPaper(bmp: Bitmap, format: String) {
            // Inside the front slot on an A4 sheet; the absent rear must be white.
            for (xMm in listOf(100, 105, 110))
                assertTone(bmp.getPixel(bmp.width * xMm / 210, bmp.height * 106 / 297), format)
            assertEquals(Color.WHITE, bmp.getPixel(bmp.width / 2, bmp.height * 190 / 297))
        }
        readSharedFiles { format, uri ->
            if (format == "PNG") {
                val bitmap = app.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it) }!!
                try { assertPaper(bitmap, format) } finally { bitmap.recycle() }
            } else {
                PdfRenderer(checkNotNull(app.contentResolver.openFileDescriptor(uri, "r"))).use { pdf ->
                    pdf.openPage(0).use { page ->
                        val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                        try {
                            bitmap.eraseColor(Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                            assertPaper(bitmap, format)
                        } finally { bitmap.recycle() }
                    }
                }
            }
        }
    }

    private fun pdfFilter() = IntentFilter(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        addDataType("application/pdf")
    }

    @Test fun savePdfCancelThenRetryAcrossRecreationWritesOneDocument() {
        seed(2)
        val service = data
        val before = runBlocking { service.documents.outputSnapshots(doc) }
        click("document-$doc")
        await("page-" + ids[0])
        click("document-more")
        click("card-layout-open")
        await("card-save")
        val resolver = app.contentResolver
        val destination = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            android.content.ContentValues().apply {
                put(Media.DISPLAY_NAME, "s38-" + System.nanoTime() + ".pdf")
                put(Media.MIME_TYPE, "application/pdf")
                put(Media.IS_PENDING, 1)
            }))
        val captured = CopyOnWriteArrayList<Intent>()
        val callback = IntentCallback { if (it.action == Intent.ACTION_CREATE_DOCUMENT) captured += it }
        IntentMonitorRegistry.getInstance().addIntentCallback(callback)
        fun save(cancel: Boolean) {
            val response = if (cancel) Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
                else Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(destination))
            val monitor = instrumentation.addMonitor(pdfFilter(), response, true)
            val start = CountDownLatch(1)
            val gate = CountDownLatch(1)
            if (!cancel) service.renderer.onLayerRender = { spec ->
                if (spec.maxEdge == rasterPixels(identityCard.width)) {
                    start.countDown()
                    check(gate.await(25, TimeUnit.SECONDS))
                }
            }
            try {
                click("card-save")
                click("card-save-PDF")
                if (!cancel) {
                    assertTrue(start.await(15, TimeUnit.SECONDS))
                    ui.onNodeWithTag("card-save").assertIsNotEnabled()
                    ui.activityRule.scenario.recreate()
                    ui.waitUntil(10_000) { ui.onAllNodesWithTag("card-save").fetchSemanticsNodes().isNotEmpty() }
                    ui.onNodeWithTag("card-save").assertIsNotEnabled()
                    gate.countDown()
                }
                ui.waitUntil(30_000) { captured.size >= if (cancel) 1 else 2 }
                await("card-save")
                assertEquals(1, monitor.hits)
                assertEquals("application/pdf", captured.last().type)
                assertTrue(captured.last().getStringExtra(Intent.EXTRA_TITLE)?.endsWith(".pdf") == true)
                assertTrue(app.cacheDir.listFiles().orEmpty().none { it.name.startsWith("s38-save-") })
            } finally {
                gate.countDown()
                service.renderer.onLayerRender = null
                instrumentation.removeMonitor(monitor)
            }
        }
        try {
            // Inserting a pending MediaStore row alone does not create a backing file.
            checkNotNull(resolver.openOutputStream(destination)).close()
            save(true)
            assertEquals(-1, checkNotNull(resolver.openInputStream(destination)).use { it.read() })
            save(false)
            val copy = File.createTempFile("verify-card", ".pdf", app.cacheDir)
            try {
                checkNotNull(resolver.openInputStream(destination)).use { input ->
                    copy.outputStream().use { input.copyTo(it) }
                }
                verifyPdf(copy)
            } finally { copy.delete() }
            assertEquals(2, captured.size)
            assertEquals(before, runBlocking { service.documents.outputSnapshots(doc) })
        } finally {
            IntentMonitorRegistry.getInstance().removeIntentCallback(callback)
            resolver.delete(destination, null, null)
        }
    }

    @Test fun galleryPublicationAndCancellationOnlyCleanUpThePendingRow() {
        seed(2)
        click("document-$doc")
        await("page-" + ids[0])
        click("document-more")
        click("card-layout-open")
        await("card-save")
        val service = data
        val journal = app.getSharedPreferences("gallery_output", android.content.Context.MODE_PRIVATE)
        val resolver = app.contentResolver
        fun row(uri: Uri): Int? {
            val args = android.os.Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            return checkNotNull(resolver.query(uri, arrayOf(Media.IS_PENDING, Media.MIME_TYPE,
                Media.RELATIVE_PATH), args, null)).use { c ->
                if (!c.moveToFirst()) null else {
                    assertEquals("image/png", c.getString(1))
                    assertEquals("Pictures/KitsuneScan/", c.getString(2))
                    c.getInt(0)
                }
            }
        }
        fun save(cancel: Boolean): Uri {
            val gate = CountDownLatch(1)
            val captured = AtomicReference<Uri>()
            service.renderer.onLayerRender = { spec ->
                if (spec.maxEdge == rasterPixels(identityCard.width)) {
                    journal.getString("uri", null)?.let { captured.set(Uri.parse(it)) }
                    check(gate.await(20, TimeUnit.SECONDS))
                }
            }
            try {
                click("card-save")
                click("card-save-PNG")
                ui.waitUntil(15_000) { captured.get() != null }
                val uri = checkNotNull(captured.get())
                assertEquals(1, row(uri))
                if (cancel) click("card-back")
                gate.countDown()
                await("card-save")
                assertFalse(journal.contains("uri"))
                assertEquals(if (cancel) null else 0, row(uri))
                return uri
            } finally {
                gate.countDown()
                service.renderer.onLayerRender = null
            }
        }
        val published = save(false)
        try {
            val file = File.createTempFile("s38-gallery", ".png", app.cacheDir)
            try {
                checkNotNull(resolver.openInputStream(published)).use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
                verifyPng(file)
            } finally { file.delete() }
            save(true)
            assertEquals(0, row(published))
        } finally { resolver.delete(published, null, null) }
    }

    @Test fun printAdapterChecksEveryLayoutAndWritesRealOnePagePdf() {
        seed(2)
        val service = data
        val pages = runBlocking { service.documents.outputSnapshots(doc) }
        val plan = CardPlan(Faces(Face(ids[0], 856, 540), Face(ids[1], 540, 856)), Paper.A4.mm, emptyList())
        val adapter = CardPrintAdapter(app, "test-sheet",
            CardArtwork(service.renderer, plan, pages.associateBy { it.page.id }))
        val file = File.createTempFile("s38-print", ".pdf", app.cacheDir)
        fun layout(attrs: PrintAttributes, signal: CancellationSignal = CancellationSignal()): String {
            var result = ""
            ui.runOnUiThread {
                adapter.onLayout(null, attrs, signal,
                    { info, _ -> result = "pages=" + info.pageCount },
                    { result = "failed" }, { result = "cancelled" })
            }
            return result
        }
        fun write(signal: CancellationSignal = CancellationSignal(), range: PageRange = PageRange.ALL_PAGES): String {
            val done = CompletableDeferred<String>()
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY or
                ParcelFileDescriptor.MODE_TRUNCATE)
            ui.runOnUiThread {
                adapter.onWrite(arrayOf(range), fd, signal,
                    { ranges -> done.complete(if (ranges.singleOrNull() == PageRange(0, 0)) "written" else "wrong") },
                    { done.complete("failed") }, { done.complete("cancelled") })
            }
            return runBlocking { withTimeout(30_000) { done.await() } }
        }
        try {
            val valid = ScanPrintAdapter.attributes(Paper.A4.mm)
            assertEquals("cancelled", layout(valid, CancellationSignal().apply { cancel() }))
            assertEquals("failed", write())
            assertEquals("pages=1", layout(valid))
            assertEquals("cancelled", write(CancellationSignal().apply { cancel() }))
            assertEquals("failed", write(range = PageRange(1, 2)))
            assertEquals("written", write())
            verifyPdf(file)
            assertEquals("failed", layout(ScanPrintAdapter.attributes(Paper.A6.mm)))
            assertEquals("failed", write())
            assertEquals(0L, file.length())
            assertEquals("pages=1", layout(valid))
            val signal = CancellationSignal()
            service.renderer.onLayerRender = { spec ->
                if (spec.maxEdge == rasterPixels(identityCard.width)) signal.cancel()
            }
            assertEquals("cancelled", write(signal))
            assertEquals(0L, file.length())
        } finally {
            service.renderer.onLayerRender = null
            ui.runOnUiThread { adapter.onFinish() }
            file.delete()
        }
    }

    @Test fun previewFillsSlotAndMatchesOutputInBothOrientations() {
        seed(1)
        val page = runBlocking { data.documents.outputSnapshots(doc).first() }
        val src = Bitmap.createBitmap(180, 60, Bitmap.Config.ARGB_8888)
        val target = Bitmap.createBitmap(320, 200, Bitmap.Config.ARGB_8888)
        try {
            src.eraseColor(Color.BLUE)
            Canvas(src).drawRect(0f, 0f, 20f, 60f, Paint().apply { color = Color.RED })
            val face = Face("landscape", 180, 60)
            val box = RectF(0f, 0f, 320f, 200f)
            val preview = CardPreview(page, src)
            val output = Bitmap.createBitmap(320, 200, Bitmap.Config.ARGB_8888)
            try {
                for (f in listOf(face, face.rotate())) {
                    target.eraseColor(Color.WHITE)
                    preview.draw(Canvas(target), f, box, emptyList())
                    drawFace(Canvas(output), src, f, box, emptyList())
                    assertTrue(target.sameAs(output))
                    assertEquals(Color.RED, target.getPixel(0, 0))
                    assertEquals(Color.BLUE, target.getPixel(319, 199))
                    assertEquals(Color.RED, target.getPixel(5, 4))
                    assertEquals(Color.BLUE, target.getPixel(313, 195))
                    assertEquals(Color.BLUE, target.getPixel(160, 40))
                    assertEquals(Color.BLUE, target.getPixel(120, 100))
                }
            } finally {
                preview.release()
                output.recycle()
            }
        } finally {
            src.recycle()
            target.recycle()
        }
    }

    @Test fun stretchedSquareKeepsEdgesAndPurposeLengthDoesNotShrinkDate() {
        val source = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val sample = Bitmap.createBitmap(856, 540, Bitmap.Config.ARGB_8888)
        try {
            source.eraseColor(Color.BLUE)
            val paint = Paint().apply { color = Color.RED }
            Canvas(source).drawRect(0f, 0f, 5f, 100f, paint)
            val face = Face("square", 100, 100)
            val box = RectF(0f, 0f, 856f, 540f)
            val canvas = Canvas(sample)
            fun render(purpose: String): IntArray {
                sample.eraseColor(Color.WHITE)
                drawFace(canvas, source, face, box, listOf("2026-12-17", purpose))
                assertEquals(Color.RED, sample.getPixel(4, 500))
                assertEquals(Color.BLUE, sample.getPixel(849, 2))
                // Undo the watermark angle and compare the separate upper (date) line.
                val pixels = mutableListOf<Int>()
                for (x in -150..150) for (y in -65..-8) {
                    val px = (428 + .90631 * x + .42262 * y).toInt()
                    val py = (270 - .42262 * x + .90631 * y).toInt()
                    pixels.add(sample.getPixel(px, py))
                }
                return pixels.toIntArray()
            }
            val short = render("仅限测试使用")
            assertTrue(short.any { it != Color.BLUE })
            assertArrayEquals(short, render("仅限" + "测".repeat(30) + "使用"))
        } finally {
            source.recycle()
            sample.recycle()
        }
    }

    @Test fun discardedPreviewRecyclesOnlyUnsubmittedImages() {
        seed(2)
        val pages = runBlocking { data.documents.outputSnapshots(doc) }
        val session = CardSession(doc, ids)
        val raw = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val replacement = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val target = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try {
            val first = CardPreview(pages[0], raw)
            val second = CardPreview(pages[1], replacement)
            session.replace(Faces(first.face), listOf(first))
            session.replace(Faces(second.face), listOf(second))
            assertTrue(raw.isRecycled)
            second.draw(Canvas(target), second.face, RectF(0f, 0f, 16f, 16f), emptyList())
            session.replace(Faces())
            assertTrue(session.images.isEmpty())
            assertFalse(replacement.isRecycled)
            target.eraseColor(Color.GREEN)
            second.draw(Canvas(target), second.face, RectF(0f, 0f, 16f, 16f), emptyList())
            assertEquals(Color.GREEN, target.getPixel(8, 8))
        } finally {
            if (!raw.isRecycled) raw.recycle()
            replacement.recycle()
            target.recycle()
        }
    }

    @Test fun switchTemplatesDuringReplacementAndRestoreOrMoveHiddenFace() {
        seed(3)
        val service = data
        click("document-$doc")
        click("document-more")
        click("card-layout-open")
        await("card-save")
        fun tab(type: CardType) = click("card-type-" + type.name)
        click("card-BACK-rotate")
        click("card-date")
        click("card-paper")
        ui.onNodeWithText("A5").performClick()
        click("card-limit")
        val purpose = ui.onNodeWithTag("card-purpose")
        purpose.performTextInput("Sample")
        purpose.performImeAction()
        val starting = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            service.renderer.onLayerRender = { spec ->
                if (spec.maxEdge == 1024) { starting.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
            }
            click("card-FRONT")
            click("card-pick-" + ids[2])
            // The preview coroutine resumes on Compose's test dispatcher after its Room query.
            // Keep advancing frames while waiting for the real renderer to enter the gate.
            ui.waitUntil(15_000) { starting.count == 0L }
            tab(CardType.PASSPORT)
            tab(CardType.DRIVER)
            tab(CardType.PASSPORT)
            release.countDown()
            await("card-save")
            ui.onNodeWithTag("card-BACK").assertDoesNotExist()
            ui.onNodeWithTag("card-swap").assertDoesNotExist()
            ui.onNodeWithTag("card-FRONT-label").assertTextEquals(
                app.getString(R.string.card_page, app.getString(R.string.card_personal_page), 1))
            tab(CardType.ID)
            checkPage(Side.BACK, 2)
            ui.onNodeWithTag("card-BACK-hint").assertExists()
            ui.onNodeWithTag("card-date").assertIsOn()
            ui.onNodeWithTag("card-limit").assertIsOn()
            purpose.assertTextContains("Sample")
            ui.onNodeWithText("A5").assertExists()
            tab(CardType.PASSPORT)
            click("card-FRONT")
            click("card-pick-" + ids[1])
            tab(CardType.ID)
            checkPage(Side.FRONT, 2)
            ui.onNodeWithTag("card-FRONT-hint").assertExists()
            ui.onNodeWithTag("card-BACK-rotate").assertIsNotEnabled()
        } finally { release.countDown(); service.renderer.onLayerRender = null }
    }

    @Test fun hiddenStaleRevisionDoesNotBlockPassportButBlocksRestoredRearSlot() {
        seed(2)
        click("document-$doc")
        click("document-more")
        click("card-layout-open")
        await("card-save")
        // Change the committed rear revision without changing the front image.
        val service = data
        val snapshot = runBlocking { service.documents.renderSnapshot(ids[1]) }
        runBlocking {
            service.documents.setPhysicalSizes(doc, mapOf(ids[1] to snapshot.revision.id),
                MmSize(90.0, 60.0), false)
        }
        ui.waitUntil(10_000) { ui.onAllNodes(hasTestTag("card-warning") and
            hasText(app.getString(R.string.card_changed))).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("card-print").assertIsNotEnabled()
        click("card-type-PASSPORT")
        await("card-save")
        ui.onNodeWithTag("card-warning").assertDoesNotExist()
        ui.onNodeWithTag("card-BACK").assertDoesNotExist()
        click("card-type-ID")
        ui.waitUntil(10_000) { ui.onAllNodes(hasTestTag("card-warning") and
            hasText(app.getString(R.string.card_changed))).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("card-print").assertIsNotEnabled()
    }

    @Test fun extremeCustomSlotsRemainSelectableWithoutChangingPhysicalOutput() {
        seed(2)
        click("document-$doc")
        click("document-more")
        click("card-layout-open")
        await("card-save")
        click("card-type-CUSTOM")
        click("card-single")
        val width = ui.onNodeWithTag("card-width")
        val height = ui.onNodeWithTag("card-height")
        val swap = ui.onNodeWithTag("card-swap-size")
        width.performScrollTo().performClick().performTextReplacement("0.01")
        height.performScrollTo().performClick().performTextReplacement("120")
        height.performImeAction()
        click("card-date")
        val target = ui.onNodeWithTag("card-FRONT")
        val frame = ui.onNodeWithTag("card-FRONT-frame", useUnmergedTree = true)
        fun visual() = frame.fetchSemanticsNode().size
        fun openPicker(vertical: Boolean) {
            target.performScrollTo()
            val size = target.fetchSemanticsNode().size
            val minTarget = kotlin.math.round(48 * app.resources.displayMetrics.density).toInt()
            assertTrue("target " + size, minOf(size.width, size.height) >= minTarget)
            val drawn = visual()
            assertEquals(1, if (vertical) drawn.width else drawn.height)
            assertTrue((if (vertical) drawn.height else drawn.width) > minTarget)
            // Tap well outside the one-pixel stroke, not the semantics click action.
            target.performTouchInput {
                click(androidx.compose.ui.geometry.Offset(if (vertical) center.x / 2 else center.x,
                    if (vertical) center.y else center.y / 2))
            }
        }
        val readback = StringBuilder("width_mm,height_mm,ink_pixels_across_short_edge_at_center\n")
        for (vertical in listOf(true, false)) {
            if (!vertical) click("card-swap-size")
            val shortW = if (vertical) .01 else 120.0
            val shortH = if (vertical) 120.0 else .01
            val which = if (vertical) "portrait" else "landscape"
            ui.onNodeWithTag("card-subpixel-png").assertExists()
            click("card-FRONT-remove")
            openPicker(vertical)
            click("card-pick-" + ids[1])
            await("card-save")
            openPicker(vertical)
            click("card-pick-" + ids[0])
            await("card-save")
            shot("template-subpixel-" + which, "card-FRONT-label")
            readSharedFiles { format, uri ->
                if (format == "PNG") {
                    val bmp = checkNotNull(app.contentResolver.openInputStream(uri)).use { BitmapFactory.decodeStream(it) }
                    try {
                        assertEquals(2480, bmp.width)
                        assertEquals(3508, bmp.height)
                        val scale = 300.0 / 25.4
                        val middle = (if (vertical) 105.0 else 148.5) * scale
                        val cross = ((if (vertical) 148.5 else 105.0) * scale).toInt()
                        val limit = if (vertical) bmp.width else bmp.height
                        var ink = 0
                        for (i in 0 until limit) {
                            val pixel = if (vertical) bmp.getPixel(i, cross) else bmp.getPixel(cross, i)
                            if (pixel != Color.WHITE) {
                                // A subpixel may cover no sample or the adjoining pixel(s).
                                assertTrue(i + 1 >= middle - .005 * scale && i <= middle + .005 * scale)
                                ink++
                            }
                        }
                        readback.append("$shortW,$shortH,$ink\n")
                    } finally { bmp.recycle() }
                }
            }
        }
        // Physical and preview state survive each invalid field value, and recover immediately.
        val lastFrame = visual()
        for (raw in listOf("", ".", "0")) {
            height.performScrollTo().performClick().performTextReplacement(raw)
            swap.assertIsNotEnabled()
            swap.performTouchInput { click() }
            assertEquals(lastFrame, visual())
            width.assertTextContains("120")
            ui.onNodeWithTag("card-share").assertIsNotEnabled()
        }
        height.performTextReplacement("60")
        height.performImeAction()
        swap.assertIsEnabled()
        click("card-swap-size")
        width.assertTextContains("60")
        height.assertTextContains("120")
        ui.onNodeWithTag("card-subpixel-png").assertDoesNotExist()
        await("card-save")
        if (capture) File(artifacts, "subpixel-readback.csv").writeText(readback.toString())
    }

    @Test fun templateScreensAndActualPhysicalExports() {
        seed(2)
        val before = runBlocking { data.documents.outputSnapshots(doc) }
        click("document-$doc")
        click("document-more")
        click("card-layout-open")
        await("card-save")
        val resting = frame()
        val topTabs = ui.onNodeWithTag("card-tabs").fetchSemanticsNode().boundsInRoot
        val report = StringBuilder("template,format,slot,x_mm,y_mm,width_mm,height_mm\n")
        fun tab(type: CardType) {
            click("card-type-" + type.name)
            ui.onNodeWithTag("card-type-" + type.name).assertIsSelected()
        }
        fun exports(key: String, x: Double, w: Double, h: Double, vararg tops: Double) {
            readSharedFiles { format, uri ->
                artifacts.mkdirs()
                val file = File(artifacts, "sample-" + key + "." + format.lowercase())
                checkNotNull(app.contentResolver.openInputStream(uri)).use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
                try {
                    val bitmap = if (format == "PNG") BitmapFactory.decodeFile(file.path) else
                        PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
                            assertEquals(1, pdf.pageCount)
                            pdf.openPage(0).use { page ->
                                assertEquals(595, page.width)
                                assertEquals(842, page.height)
                                // Render actual PDF with a known 3 px/pt matrix, independently of model layout.
                                Bitmap.createBitmap(page.width * 3, page.height * 3, Bitmap.Config.ARGB_8888).also {
                                    it.eraseColor(Color.WHITE)
                                    page.render(it, null, Matrix().apply { setScale(3f, 3f) }, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                                }
                            }
                        }
                    try {
                        val pxPerMm = if (format == "PNG") 300.0 / 25.4 else 216.0 / 25.4
                        if (format == "PNG") { assertEquals(2480,bitmap.width); assertEquals(3508,bitmap.height) }
                        fun ink(px: Int, py: Int): Boolean {
                            val color = bitmap.getPixel(px, py)
                            return minOf(Color.red(color),Color.green(color),Color.blue(color)) < 243
                        }
                        val midX = (105 * pxPerMm).toInt()
                        val ranges = mutableListOf<IntRange>()
                        var start = -1
                        for (py in 0 until bitmap.height) {
                            if (ink(midX, py)) { if (start < 0) start = py }
                            else if (start >= 0) { ranges += start until py; start = -1 }
                        }
                        assertEquals(key + "/" + format + " occupied rows", tops.size, ranges.size)
                        for ((i, range) in ranges.withIndex()) {
                            val midY = (range.first + range.last) / 2
                            val left = (0 until bitmap.width).first { ink(it, midY) }
                            val right = (bitmap.width - 1 downTo 0).first { ink(it, midY) }
                            val measured = listOf(left / pxPerMm, range.first / pxPerMm,
                                (right - left + 1) / pxPerMm, (range.last - range.first + 1) / pxPerMm)
                            val expected = listOf(x,tops[i],w,h)
                            measured.zip(expected).forEach { (actual, want) -> assertEquals(key + "/" + format, want, actual, .30) }
                            val rounded = format == "PDF" && key in listOf("id", "driver")
                            for (cx in listOf(left + 2, right - 2)) {
                                for (cy in listOf(range.first + 2, range.last - 2)) {
                                    assertEquals("$key/$format corner ($cx,$cy)", !rounded, ink(cx, cy))
                                }
                            }
                            report.append(listOf(key, format, i + 1).joinToString(",") + "," +
                                measured.joinToString(",") { it.cardNumber() } + "\n")
                        }
                    } finally { bitmap.recycle() }
                } finally { if (!capture) file.delete() }
            }
        }
        // Real S04 entry and system-share results, not renderer-only synthetic mockups.
        for (type in CardType.entries) {
            tab(type)
            shot("template-" + type.name)
            when (type) {
                CardType.ID -> exports("id", 62.20, 85.60, 53.98, 79.52, 163.50)
                CardType.PASSPORT -> {
                    ui.onNodeWithTag("card-swap").assertDoesNotExist()
                    exports("passport", 42.50, 125.00, 88.00, 104.50)
                }
                CardType.DRIVER -> exports("driver", 61.00, 88.00, 60.00, 73.50, 163.50)
                CardType.HOUSEHOLD -> exports("household", 35.00, 140.00, 105.00, 28.50, 163.50)
                else -> Unit
            }
        }
        click("card-single")
        val width = ui.onNodeWithTag("card-width")
        val height = ui.onNodeWithTag("card-height")
        width.performScrollTo().performClick()
        width.performTextReplacement("")
        ui.onNodeWithTag("card-save").assertIsNotEnabled()
        width.performTextReplacement("60")
        height.performScrollTo().performClick()
        height.performTextReplacement("90")
        if (capture) {
            ui.waitUntil(10_000) { ui.runOnUiThread {
                ui.activity.window.decorView.rootWindowInsets.getInsets(WindowInsets.Type.ime()).bottom > resting.nav
            } }
            ui.awaitScreenshotFrames("custom-dimensions-ime")
            val ime = ui.runOnIdle { ui.activity.window.decorView.rootWindowInsets.getInsets(WindowInsets.Type.ime()).bottom }
            assertFrame(resting, ime)
            assertEquals(topTabs.top, ui.onNodeWithTag("card-tabs").fetchSemanticsNode().boundsInRoot.top, 1f)
            height.assertIsFocused().assertIsDisplayed()
        }
        shot("template-keyboard")
        height.performImeAction()
        click("card-swap-size")
        width.assertTextContains("90")
        click("card-swap-size")
        width.assertTextContains("60")
        shot("template-custom-portrait", "card-FRONT-label")
        exports("custom", 75.00, 60.00, 90.00, 103.50)
        width.performScrollTo().performClick().performTextReplacement("211")
        tab(CardType.BANK)
        tab(CardType.CUSTOM)
        ui.onNodeWithTag("card-warning").assertTextEquals(app.getString(R.string.card_paper_fit))
        ui.onNodeWithTag("card-print").assertIsNotEnabled()
        shot("template-no-space", "card-warning")
        if (capture) File(artifacts, "physical-readback.csv").writeText(report.toString())
        click("card-back")
        click("document-more")
        click("card-layout-open")
        await("card-save")
        ui.onNodeWithTag("card-type-ID").assertIsSelected()
        checkPage(Side.BACK,2)
        assertEquals(before, runBlocking { data.documents.outputSnapshots(doc) })
    }

    private fun verifyPng(file: File) {
        val bmp = BitmapFactory.decodeFile(file.path)
        try {
            assertEquals(2480, bmp.width)
            assertEquals(3508, bmp.height)
            checkPositions(bmp, rounded = false)
        } finally { bmp.recycle() }
        val header = file.inputStream().use { it.readNBytes(512) }
        val start = String(header, Charsets.ISO_8859_1).indexOf("pHYs")
        assertTrue(start > 0)
        val chunk = java.nio.ByteBuffer.wrap(header, start + 4, 9)
        assertEquals(11811, chunk.int)
        assertEquals(11811, chunk.int)
        assertEquals(1, chunk.get().toInt())
    }

    private fun verifyPdf(file: File) {
        PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
            assertEquals(1, pdf.pageCount)
            pdf.openPage(0).use { page ->
                assertEquals(595, page.width)
                assertEquals(842, page.height)
                val bmp = Bitmap.createBitmap(2480, 3508, Bitmap.Config.ARGB_8888)
                try {
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                    checkPositions(bmp, rounded = true)
                } finally { bmp.recycle() }
            }
        }
    }

    private fun checkPositions(bmp: Bitmap, rounded: Boolean) {
        fun marked(x: Double, y: Double) = bmp.getPixel(rasterPixels(x), rasterPixels(y)) != Color.WHITE
        for (top in listOf(79.52, 163.50)) {
            assertFalse(marked(61.7, top + 22))
            assertTrue(marked(62.7, top + 22))
            assertTrue(marked(147.3, top + 22))
            assertFalse(marked(148.3, top + 22))
            assertFalse(marked(105.0, top - .5))
            assertTrue(marked(105.0, top + .5))
            assertTrue(marked(105.0, top + 53.48))
            assertFalse(marked(105.0, top + 54.48))
            // PDF and print follow the ID preview. PNG keeps the complete rectangular image.
            for (x in listOf(62.7, 147.3)) for (y in listOf(top + .5, top + 53.48))
                assertEquals(!rounded, marked(x, y))
            // Both charts, including portrait input 2, have the fiducial at top left.
            assertTrue(Color.red(bmp.getPixel(rasterPixels(64.2), rasterPixels(top + 2))) < 80)
        }
    }

    @Test fun lightingControlsClampAndReset() {
        val defaults = LightingOptions()
        for (key in LightControl.entries) {
            assertEquals(key.range.first, defaults.change(key, -1)[key])
            val high = defaults.change(key, 500)
            assertEquals(key.range.last, high[key])
            assertEquals(defaults, high.change(key, key.initial))
        }
    }

    @Test fun lightingReducesGradientsAndShadowsWithoutChangingSource() = runBlocking {
        val source = Bitmap.createBitmap(360, 200, Bitmap.Config.ARGB_8888)
        try {
            source.eraseColor(Color.LTGRAY)
            assertNull(CardLighting.estimate(source))
            for (shadow in listOf(false, true)) {
                for (y in 0 until 200) for (x in 0 until 360) {
                    val v = if (!shadow) 140 + x / 4 else if (x in 100..230) 145 else 225
                    source.setPixel(x, y, Color.rgb(v, v, v))
                }
                source.setPixel(150, 90, Color.BLACK)
                assertNull(CardLighting.estimate(source, LightingOptions().change(LightControl.STRENGTH, 0)))
                val field = checkNotNull(CardLighting.estimate(source))
                val result = field.corrected(source)
                try {
                    val dark = if (shadow) 160 else 25
                    fun gap(b: Bitmap) = kotlin.math.abs(Color.red(b.getPixel(330, 100)) -
                        Color.red(b.getPixel(dark, 100)))
                    assertTrue(gap(result) < gap(source) / 2)
                    if (shadow) assertEquals(225, Color.red(result.getPixel(99, 100)))
                    assertEquals(Color.BLACK, result.getPixel(150, 90))
                    assertEquals(if (shadow) 145 else 146, Color.red(source.getPixel(dark, 100)))
                } finally { result.recycle() }
            }
        } finally { source.recycle() }
    }
}
