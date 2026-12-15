package com.kitsunescan.feature

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.feature.editor.EditorPreviewStage
import com.kitsunescan.feature.editor.EditorViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class DetailGridReturnTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val docs = mutableSetOf<String>()
    private fun data() = runBlocking { ScanData.get(InstrumentationRegistry.getInstrumentation().targetContext) }
    private fun seed(count: Int): Pair<String, List<String>> = runBlocking {
        val d = data()
        val doc = d.documents.createDocument("Viewport-" + UUID.randomUUID())
        docs.add(doc.id)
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

    @After fun clean() {
        if (docs.isNotEmpty()) runBlocking { data().documents.deleteDocuments(docs) }
    }

    private fun click(tag: String) {
        ui.waitUntil(30_000) { ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag(tag).performClick()
    }

    private fun editor() = ui.runOnIdle {
        ViewModelProvider(ui.activity)["page-editor", EditorViewModel::class.java]
    }

    private fun systemBack() {
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
    }

    private data class Viewport(
        val firstId: String, val index: Int, val offset: Int,
        val grid: Rect, val bounds: Map<String, Rect>
    ) {
        fun full(id: String): Boolean = bounds[id]?.let {
            it.height > 0f && it.top >= grid.top - 1 && it.bottom <= grid.bottom + 1
        } == true
    }

    private fun sample(ids: List<String>): Viewport? {
        val grid = ui.onAllNodesWithTag("pages-grid").fetchSemanticsNodes().singleOrNull()?.boundsInRoot
            ?: return null
        val nodes = ui.onAllNodes(SemanticsMatcher("document page cards") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("page-") == true
        }).fetchSemanticsNodes()
        // Position and measured size are unclipped; the clipped bounds select actually visible cards.
        val visible = nodes.mapNotNull { node ->
            val id = node.config.getOrNull(SemanticsProperties.TestTag)?.removePrefix("page-")
                ?: return@mapNotNull null
            val index = ids.indexOf(id)
            val b = node.boundsInRoot
            if (index < 0 || b.height <= 0f || b.bottom <= grid.top || b.top >= grid.bottom)
                return@mapNotNull null
            val p = node.positionInRoot
            Triple(index, id, Rect(p.x, p.y, p.x + node.size.width, p.y + node.size.height))
        }.sortedBy { it.first }
        val first = visible.firstOrNull() ?: return null
        return Viewport(first.second, first.first, (grid.top - first.third.top).roundToInt(),
            grid, visible.associate { it.second to it.third })
    }

    private fun firstReturningLayout(ids: List<String>): Viewport {
        val clock = ui.mainClock
        clock.autoAdvance = false
        try {
            var first: Viewport? = null
            ui.waitUntil(30_000) {
                clock.advanceTimeByFrame()
                first = sample(ids)
                first != null
            }
            return checkNotNull(first)
        } finally {
            clock.autoAdvance = true
        }
    }

    private fun assertSamePosition(before: Viewport, after: Viewport) {
        assertEquals("First visible page ID", before.firstId, after.firstId)
        assertEquals("First visible index", before.index, after.index)
        assertTrue("Pixel offset ${before.offset} -> ${after.offset}",
            kotlin.math.abs(before.offset - after.offset) <= 2)
    }

    private fun middle(ids: List<String>): Viewport {
        ui.onNodeWithTag("pages-grid").performScrollToIndex(16)
        ui.onNodeWithTag("pages-grid").performTouchInput {
            swipe(center, center - Offset(0f, 42f), durationMillis = 600)
        }
        ui.waitForIdle()
        return checkNotNull(sample(ids)).also {
            assertTrue("Expected nonzero offset: $it", it.index > 0 && it.offset > 0)
        }
    }

    private fun openPage(id: String) {
        click("page-$id")
        awaitPage(id)
    }

    private fun awaitPage(id: String) {
        val vm = editor()
        ui.waitUntil(30_000) {
            vm.state.value.snapshot?.page?.id == id &&
                ui.onAllNodes(hasTestTag("editor-done") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun evidence(name: String, viewport: Viewport) {
        if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") != "true") return
        val dir = File(ui.activity.cacheDir, "comparison-screenshots").apply { mkdirs() }
        val image = ui.onRoot().captureToImage().asAndroidBitmap()
        try {
            File(dir, "$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            image.recycle()
        }
        File(dir, "$name.txt").writeText(viewport.toString())
    }

    @Test fun sameAndFarPageReturnFromFirstLayout() {
        val (doc, ids) = seed(40)
        click("document-$doc")
        clickReadyGrid()
        val before = middle(ids)
        val target = ids.first { before.full(it) }
        evidence("p1c2-before", before)

        openPage(target)
        systemBack()
        val returned = firstReturningLayout(ids)
        assertSamePosition(before, returned)
        evidence("p1c2-same", returned)

        val nearby = ids.getOrNull(ids.indexOf(target) + 1)?.takeIf { before.full(it) }
        if (nearby != null) {
            openPage(target)
            click("editor-next")
            awaitPage(nearby)
            click("editor-back")
            assertSamePosition(before, firstReturningLayout(ids))
        }

        openPage(target)
        val far = ids[32]
        for (i in ids.indexOf(target) + 1..32) {
            click("editor-next")
            awaitPage(ids[i])
        }
        assertFalse(before.bounds.containsKey(far))
        click("editor-back")
        val distant = firstReturningLayout(ids)
        assertTrue("Final page not fully visible: $distant", distant.full(far))
        evidence("p1c2-far", distant)

        // An explicit user scroll after return must not be overridden by old state.
        ui.onNodeWithTag("pages-grid").performScrollToIndex(0)
        ui.waitForIdle()
        assertEquals(ids.first(), checkNotNull(sample(ids)).firstId)
        click("document-back")
        click("document-$doc")
        clickReadyGrid()
        assertEquals(ids.first(), checkNotNull(sample(ids)).firstId)
    }

    @Test fun saveDiscardAndLoadingReturnPreserveMiddleViewport() {
        val (doc, ids) = seed(36)
        click("document-$doc")
        clickReadyGrid()
        val before = middle(ids)
        val target = ids.first { before.full(it) }
        for (action in listOf("editor-done", "editor-save", "editor-discard")) {
            openPage(target)
            click("editor-tab-0")
            click("geometry-rotate")
            click("editor-rotate")
            click("geometry-back")
            if (action != "editor-done") click("editor-back")
            click(action)
            assertSamePosition(before, firstReturningLayout(ids))
        }

        val vm = editor()
        val entered = CompletableDeferred<Unit>()
        vm.beforePreview = { stage ->
            if (stage == EditorPreviewStage.SNAPSHOT) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        try {
            click("page-$target")
            ui.waitUntil(30_000) { entered.isCompleted }
            systemBack()
            assertSamePosition(before, firstReturningLayout(ids))
        } finally {
            vm.beforePreview = {}
        }
    }

    @Test fun recreatedEditorRetainsViewportAndOtherDocumentStartsAtTop() {
        val (a, pagesA) = seed(36)
        val (b, pagesB) = seed(2)
        click("document-$a")
        clickReadyGrid()
        val before = middle(pagesA)
        val target = pagesA.first { before.full(it) }
        openPage(target)
        ui.activityRule.scenario.recreate()
        awaitPage(target)
        click("editor-back")
        assertSamePosition(before, firstReturningLayout(pagesA))
        click("document-back")
        click("document-$b")
        clickReadyGrid()
        assertEquals(pagesB.first(), checkNotNull(sample(pagesB)).firstId)
        openPage(pagesB.last())
        click("editor-back")
        assertEquals(pagesB.first(), firstReturningLayout(pagesB).firstId)
    }

    private fun clickReadyGrid() {
        ui.waitUntil(30_000) { ui.onAllNodesWithTag("pages-grid").fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
    }
}
