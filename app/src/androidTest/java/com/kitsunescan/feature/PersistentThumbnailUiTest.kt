package com.kitsunescan.feature

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.feature.documents.DetailGridTestHooks
import com.kitsunescan.feature.documents.ThumbnailLoadEvent
import com.kitsunescan.feature.documents.ThumbnailTestHooks
import com.kitsunescan.feature.editor.EditorViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class PersistentThumbnailUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val docs = mutableSetOf<String>()
    private val drawnRevisions = ConcurrentHashMap<String, String>()
    private val events = CopyOnWriteArrayList<Triple<String, String, ThumbnailLoadEvent>>()
    private val layerRenders = AtomicInteger(0)

    private fun data() = runBlocking { ScanData.get(InstrumentationRegistry.getInstrumentation().targetContext) }

    @Before fun setUp() {
        DetailGridTestHooks.onThumbnailDrawn = { id, revision -> drawnRevisions[id] = revision }
        ThumbnailTestHooks.onEvent = { pageId, revId, event -> events.add(Triple(pageId, revId, event)) }
        data().renderer.onLayerRender = { layerRenders.incrementAndGet() }
    }

    @After fun tearDown() {
        ThumbnailTestHooks.onEvent = null
        ThumbnailTestHooks.onLoad = null
        DetailGridTestHooks.onThumbnailDrawn = null
        data().renderer.onLayerRender = null
        drawnRevisions.clear()
        events.clear()
        if (docs.isNotEmpty()) runBlocking { data().documents.deleteDocuments(docs) }
    }

    private fun seed(count: Int): Pair<String, List<String>> = runBlocking {
        val d = data()
        val doc = d.documents.createDocument("00-PersistUI-" + UUID.randomUUID())
        docs.add(doc.id)
        val bitmap = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.LTGRAY)
        val bytes = ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            bitmap.recycle()
            it.toByteArray()
        }
        repeat(count) { d.importer.import(doc.id, "IMAGE") { ByteArrayInputStream(bytes) } }
        d.thumbnails.awaitIdle()
        doc.id to d.documents.observePages(doc.id).first().map { it.id }
    }

    private fun click(tag: String) {
        ui.waitUntil(30_000) { ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag(tag).performClick()
    }

    private fun editor() = ui.runOnIdle {
        ViewModelProvider(ui.activity)["page-editor", EditorViewModel::class.java]
    }

    @Test fun activityRecreateLoadsHomeAndDetailFromDiskWithZeroFormalRendersAndPreservesEditorHandoff() {
        val (doc, ids) = seed(24)
        val coverId = ids.first()

        // Ensure all 24 pages are persisted on disk before testing warm disk reload.
        runBlocking { data().thumbnails.awaitIdle() }

        // Recreate Activity -> clears ThumbnailCache in rememberDocumentPreviews.
        events.clear()
        drawnRevisions.clear()
        layerRenders.set(0)
        ui.activityRule.scenario.recreate()

        // Home cover must hit disk with 0 formal PageRenderer.render calls!
        ui.waitUntil(30_000) { ui.onAllNodesWithTag("document-$doc").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(30_000) { events.any { it.first == coverId && it.third == ThumbnailLoadEvent.DISK_HIT } }
        assertEquals("Home cover after recreate must not invoke PageRenderer.render", 0, layerRenders.get())

        // Enter Document Detail -> cover hits memory cache (shared with Home), other visible pages hit disk!
        click("document-$doc")
        ui.waitUntil(30_000) { ui.onAllNodesWithTag("pages-grid").fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
        ui.waitUntil(30_000) { drawnRevisions.containsKey(coverId) }
        assertTrue(events.any { it.first == coverId && it.third == ThumbnailLoadEvent.MEMORY_HIT })

        // Scroll across all 24 pages -> every page loads from disk or memory with 0 formal renders!
        val grid = ui.onNodeWithTag("pages-grid")
        grid.performScrollToIndex(12)
        ui.waitUntil(30_000) { drawnRevisions.containsKey(ids[12]) }
        grid.performScrollToIndex(23)
        ui.waitUntil(30_000) { drawnRevisions.containsKey(ids.last()) }
        assertEquals("Scrolling 24 persisted pages must invoke PageRenderer.render 0 times", 0, layerRenders.get())

        // Open last page in Editor from a disk-loaded thumbnail -> editor handoff works cleanly and returns.
        val target = ids.last()
        click("page-$target")
        val vm = editor()
        ui.waitUntil(30_000) {
            vm.state.value.snapshot?.page?.id == target &&
                ui.onAllNodes(hasTestTag("editor-done") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        // Cancel edit -> returns to detail without regenerating thumbnail.
        click("editor-back")
        ui.waitUntil(30_000) { ui.onAllNodesWithTag("pages-grid").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(drawnRevisions.containsKey(target))
    }
}
