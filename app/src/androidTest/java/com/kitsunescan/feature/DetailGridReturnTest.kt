package com.kitsunescan.feature

import android.content.ComponentCallbacks2
import android.content.pm.ActivityInfo
import androidx.lifecycle.Lifecycle
import androidx.activity.BackEventCompat
import com.kitsunescan.feature.editor.MotionImageBounds
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.compose.foundation.lazy.grid.LazyGridState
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
import com.kitsunescan.R
import com.kitsunescan.engine.output.MmSize
import com.kitsunescan.feature.documents.DetailGridTestHooks
import com.kitsunescan.feature.documents.ThumbnailTestHooks
import com.kitsunescan.feature.documents.ThumbnailCache
import com.kitsunescan.feature.editor.PageThumbnailRaster
import com.kitsunescan.core.data.PageHeadRow
import com.kitsunescan.feature.editor.EditorPreviewStage
import com.kitsunescan.feature.editor.EditorViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class DetailGridReturnTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val docs = mutableSetOf<String>()
    private var gridRef: WeakReference<LazyGridState>? = null
    private var returningIds: List<String>? = null
    private val layouts = CopyOnWriteArrayList<Observation>()
    private val drawnRevisions = ConcurrentHashMap<String, String>()

    @Before fun observeGrid() {
        DetailGridTestHooks.onThumbnailDrawn = { id, revision -> drawnRevisions[id] = revision }
        DetailGridTestHooks.onLayout = { _, state, phase ->
            gridRef = WeakReference(state)
            returningIds?.let { ids ->
                snapshot(state, ids)?.let { layouts.add(Observation(phase, it)) }
            }
        }
    }
    private fun data() = runBlocking { ScanData.get(InstrumentationRegistry.getInstrumentation().targetContext) }
    private fun seed(count: Int): Pair<String, List<String>> = runBlocking {
        val d = data()
        val doc = d.documents.createDocument("Viewport-" + UUID.randomUUID())
        docs.add(doc.id)
        appendPages(doc.id, count)
        doc.id to d.documents.observePages(doc.id).first().map { it.id }
    }

    private suspend fun appendPages(documentId: String, count: Int) {
        val d = data()
        val bitmap = Bitmap.createBitmap(80, 120, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.LTGRAY)
        val bytes = ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            bitmap.recycle()
            it.toByteArray()
        }
        repeat(count) { d.importer.import(documentId, "IMAGE") { ByteArrayInputStream(bytes) } }
    }

    @After fun clean() {
        ThumbnailTestHooks.onLoad = null
        DetailGridTestHooks.onLayout = null
        DetailGridTestHooks.pageFlow = null
        DetailGridTestHooks.onThumbnailDrawn = null
        drawnRevisions.clear()
        returningIds = null
        gridRef = null
        layouts.clear()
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

    private data class CardLayout(val id: String, val index: Int, val row: Int, val column: Int, val bounds: Rect)
    private data class Viewport(
        val firstId: String, val index: Int, val offset: Int, val columns: Int, val spacing: Int,
        val grid: Rect, val raw: List<CardLayout>, val bounds: Map<String, Rect>
    ) {
        fun full(id: String): Boolean = bounds[id]?.let {
            it.height > 0f && it.top >= grid.top - 1 && it.bottom <= grid.bottom + 1
        } == true
    }
    private data class Observation(val phase: String, val viewport: Viewport)

    // One layoutInfo read on the UI thread. All bounds are grid-local pixels.
    private fun snapshot(state: LazyGridState, ids: List<String>): Viewport? {
        val info = state.layoutInfo
        if (info.totalItemsCount == 0) return null
        val index = state.firstVisibleItemIndex
        val grid = Rect(0f, info.viewportStartOffset.toFloat(),
            info.viewportSize.width.toFloat(), info.viewportEndOffset.toFloat())
        val raw = info.visibleItemsInfo.map { item ->
            CardLayout(item.key as String, item.index, item.row, item.column,
                Rect(item.offset.x.toFloat(), item.offset.y.toFloat(),
                    (item.offset.x + item.size.width).toFloat(),
                    (item.offset.y + item.size.height).toFloat()))
        }
        val measured = raw.filter { it.row >= 0 && it.column >= 0 }
        measured.forEach { assertEquals("Measured page identity", ids.getOrNull(it.index), it.id) }
        val visible = measured.filter {
            it.bounds.bottom > grid.top && it.bounds.top < grid.bottom &&
                it.bounds.right > grid.left && it.bounds.left < grid.right
        }
        return Viewport(ids[index], index, state.firstVisibleItemScrollOffset, info.maxSpan,
            info.mainAxisItemSpacing, grid, raw, visible.associate { it.id to it.bounds })
    }

    private fun sample(ids: List<String>): Viewport? = ui.runOnIdle {
        gridRef?.get()?.let { snapshot(it, ids) }
    }

    private fun evidenceDir(): File? =
        if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") == "true")
            File(ui.activity.cacheDir, "comparison-screenshots").apply { mkdirs() }
        else null

    private fun firstReturningLayout(ids: List<String>, label: String, action: () -> Unit): List<Viewport> {
        ui.runOnIdle {
            layouts.clear()
            returningIds = ids
        }
        try {
            action()
            ui.waitUntil(30_000) { layouts.isNotEmpty() }
            ui.waitForIdle()
            val observed = ui.runOnIdle { layouts.toList() }
            evidenceDir()?.let { File(it, "p1c2-first-$label.txt").writeText(observed.joinToString("\n")) }
            return observed.map { it.viewport }
        } finally {
            ui.runOnIdle { returningIds = null }
        }
    }

    private fun assertSamePosition(before: Viewport, after: Viewport) {
        assertEquals("Scroll anchor ID", before.firstId, after.firstId)
        assertEquals("Scroll anchor index", before.index, after.index)
        assertEquals("Grid columns", before.columns, after.columns)
        assertTrue("Pixel offset ${before.offset} -> ${after.offset}",
            kotlin.math.abs(before.offset - after.offset) <= 2)
        assertEquals("Actually intersecting cards", before.bounds.keys, after.bounds.keys)
        before.bounds.forEach { (id, expected) ->
            val actual = checkNotNull(after.bounds[id])
            assertTrue("Card $id: $expected -> $actual",
                listOf(expected.left - actual.left, expected.top - actual.top,
                    expected.right - actual.right, expected.bottom - actual.bottom)
                    .all { kotlin.math.abs(it) <= 2f })
        }
    }

    private fun assertSamePosition(before: Viewport, after: List<Viewport>) {
        assertTrue(after.isNotEmpty())
        after.forEach { assertSamePosition(before, it) }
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

    private fun evidence(name: String, ids: List<String>, expected: Viewport) {
        val dir = evidenceDir() ?: return
        val viewport = checkNotNull(sample(ids))
        assertSamePosition(expected, viewport)
        val gridNode = ui.onNodeWithTag("pages-grid").fetchSemanticsNode()
        val clip = gridNode.boundsInRoot
        val origin = gridNode.positionInRoot
        val nodes = ui.onAllNodes(SemanticsMatcher("document page cards") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("page-") == true
        }).fetchSemanticsNodes()
        val semantics = nodes.mapNotNull { node ->
            val id = node.config.getOrNull(SemanticsProperties.TestTag)?.removePrefix("page-")
                ?: return@mapNotNull null
            if (id !in ids) return@mapNotNull null
            val b = node.boundsInRoot
            val visible = b.height > 0f && b.width > 0f && b.bottom > clip.top &&
                b.top < clip.bottom && b.right > clip.left && b.left < clip.right
            Triple(id, visible, "id=$id position=${node.positionInRoot} size=${node.size} clipped=$b intersects=$visible")
        }
        val semanticIds = semantics.filter { it.second }.map { it.first }.toSet()
        val image = ui.onRoot().captureToImage().asAndroidBitmap()
        try {
            File(dir, "$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            image.recycle()
        }
        assertSamePosition(viewport, checkNotNull(sample(ids)))
        File(dir, "$name.txt").writeText(buildString {
            appendLine("grid-local layout=$viewport")
            appendLine("root origin=$origin clip=$clip")
            appendLine("layoutVisible=${viewport.bounds.keys}")
            appendLine("semanticsVisible=$semanticIds")
            appendLine("layoutOnly=${viewport.bounds.keys - semanticIds}")
            appendLine("semanticsOnly=${semanticIds - viewport.bounds.keys}")
            semantics.forEach { appendLine(it.third) }
        })
    }

    @Test fun imageTracksBothEdgesAndCancellationKeepsDraft() {
        val (doc, ids) = seed(8)
        click("document-$doc")
        clickReadyGrid()
        val id = ids.first()
        ui.waitUntil(30_000) { drawnRevisions.containsKey(id) }
        openPage(id)
        val vm = editor()
        // Back gestures require the editor bitmap and a completed entry transition.
        ui.waitUntil(30_000) {
            vm.state.value.bitmap != null &&
                ui.onAllNodesWithTag("editor-image-motion").fetchSemanticsNodes().isEmpty()
        }
        val draft = checkNotNull(vm.state.value.draft)
        val dispatcher = ui.activity.onBackPressedDispatcher
        fun progress(edge: Int, value: Float) {
            ui.runOnIdle { dispatcher.dispatchOnBackProgressed(BackEventCompat(100f, 120f, value, edge)) }
        }
        fun bounds() = ui.onAllNodesWithTag("editor-image-motion").fetchSemanticsNodes()
            .singleOrNull()?.config?.getOrNull(MotionImageBounds)?.invoke()
        fun capture(name: String) {
            val dir = evidenceDir() ?: return
            val image = ui.onRoot().captureToImage().asAndroidBitmap()
            try {
                File(dir, "$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                image.recycle()
            }
        }
        ui.runOnIdle { dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_NONE)) }
        progress(BackEventCompat.EDGE_NONE, .5f)
        ui.onNodeWithTag("editor-image-motion").assertDoesNotExist()
        ui.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        for (edge in listOf(BackEventCompat.EDGE_LEFT, BackEventCompat.EDGE_RIGHT)) {
            ui.runOnIdle { dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 120f, 0f, edge)) }
            progress(edge, .2f)
            ui.waitUntil(10_000) { bounds() != null }
            val large = checkNotNull(bounds())
            if (edge == BackEventCompat.EDGE_LEFT) capture("editor-back-20")
            progress(edge, .75f)
            ui.waitUntil(10_000) { bounds()?.let { it.width < large.width && it.height < large.height } == true }
            if (edge == BackEventCompat.EDGE_LEFT) capture("editor-back-75")
            ui.runOnIdle { dispatcher.dispatchOnBackCancelled() }
            ui.waitUntil(10_000) { ui.onAllNodesWithTag("editor-image-motion").fetchSemanticsNodes().isEmpty() }
            assertEquals(draft, vm.state.value.draft)
            ui.onNodeWithTag("editor-done").assertIsEnabled()
        }
        ui.runOnIdle { dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 120f, 0f, BackEventCompat.EDGE_LEFT)) }
        progress(BackEventCompat.EDGE_LEFT, .5f)
        ui.waitUntil(10_000) { bounds() != null }
        systemBack()
        ui.waitUntil(30_000) { ui.onAllNodesWithTag("page-$id").fetchSemanticsNodes().isNotEmpty() }
        assertFalse(runBlocking { data().documents.hasActiveDraft(id) })
    }

    @Test fun homeScrollReusesCoverAndReorderSelectsNewFirstPage() {
        val repo = data().documents
        val loads = CopyOnWriteArrayList<Pair<String, Boolean>>()
        ThumbnailTestHooks.onLoad = { id, hit -> loads.add(id to hit) }
        runBlocking {
            repeat(32) { docs.add(repo.createDocument("ZZ-scroll-$it").id) }
        }
        val (doc, ids) = seed(2)
        val first = ids.first()
        ui.waitUntil(30_000) { loads.any { it.first == first } }
        val home = ui.onNode(hasTestTag("documents-grid") or hasTestTag("documents-list"))
        home.performScrollToIndex(32)
        ui.waitForIdle()
        ui.onNodeWithTag("document-$doc").assertDoesNotExist()
        loads.clear()
        home.performScrollToIndex(0)
        ui.waitUntil(30_000) { loads.any { it.first == first } }
        assertTrue(loads.contains(first to true))
        runBlocking { repo.movePage(doc, ids.last(), -1) }
        ui.waitUntil(30_000) { loads.any { it.first == ids.last() } }
        val cover = runBlocking { repo.observeCovers().first().single { it.page.documentId == doc } }
        assertEquals(ids.last(), cover.head.pageId)
        assertEquals(2, cover.pageCount)
    }

    @Test fun scrollBackReusesPixelsAndRefreshesOffscreenEdit() {
        val (doc, ids) = seed(40)
        val first = ids.first()
        val loads = CopyOnWriteArrayList<Boolean>()
        ThumbnailTestHooks.onLoad = { id, hit -> if (id == first) loads.add(hit) }
        click("document-$doc")
        clickReadyGrid()
        ui.waitUntil(30_000) { drawnRevisions.containsKey(first) }
        val grid = ui.onNodeWithTag("pages-grid")
        grid.performScrollToIndex(39)
        ui.waitUntil(30_000) { drawnRevisions.containsKey(ids.last()) }
        ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.waitForIdle()
        loads.clear()
        grid.performScrollToIndex(0)
        ui.waitUntil(30_000) { loads.isNotEmpty() }
        assertTrue(loads.all { it })
        grid.performScrollToIndex(39)
        ui.waitForIdle()
        val repo = data().documents
        val updated = runBlocking {
            repo.setPhysicalSizes(doc, mapOf(first to drawnRevisions.getValue(first)), MmSize(83.0, 121.0), false)
            repo.renderSnapshot(first).revision.id
        }
        grid.performScrollToIndex(0)
        ui.waitUntil(30_000) { drawnRevisions[first] == updated }
        assertTrue(loads.contains(false))
    }

    @Test fun boundedCacheChecksRevisionAndNeverRecyclesBorrowedImages() {
        val (_, ids) = seed(2)
        val repo = data().documents
        fun raster(id: String): PageThumbnailRaster {
            val snapshot = runBlocking { repo.renderSnapshot(id) }
            return PageThumbnailRaster(snapshot.page, PageHeadRow(id, snapshot.revision.id),
                snapshot.geometry, false, Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))
        }
        val a = raster(ids.first())
        val b = raster(ids.last())
        val cache = ThumbnailCache(a.bitmap.allocationByteCount)
        a.drawn = true
        cache.put(a)
        val hit = checkNotNull(cache.get(a.page, a.head))
        assertSame(a.bitmap, hit.bitmap)
        assertFalse(hit.drawn)
        assertNull(cache.get(a.page, a.head.copy(generation = 1)))
        assertNull(cache.get(a.page, a.head.copy(revisionId = "another")))
        cache.put(b)
        assertNull(cache.get(a.page, a.head))
        assertFalse(hit.bitmap.isRecycled)
        assertNotNull(cache.get(b.page, b.head))
        cache.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertNotNull(cache.get(b.page, b.head))
        cache.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertNull(cache.get(b.page, b.head))
    }

    @Test fun recentHomeCoversSharePixelsAndOnlyReserveTheirActualBytes() {
        val (_, ids) = seed(1)
        val snapshot = runBlocking { data().documents.renderSnapshot(ids.first()) }
        fun raster(id: String) = PageThumbnailRaster(
            snapshot.page.copy(id = id, documentId = "doc-$id"), PageHeadRow(id, snapshot.revision.id),
            snapshot.geometry, false, Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        )
        val (a, b, c, d, e) = listOf("a", "b", "c", "d", "e").map { raster(it) }
        val size = a.bitmap.allocationByteCount
        val cache = ThumbnailCache(3 * size, homeBytes = 2 * size)
        fun hit(item: PageThumbnailRaster, home: Boolean = false) = cache.get(item.page, item.head, home)

        cache.put(a)
        assertSame(a.bitmap, hit(a, home = true)?.bitmap)
        cache.put(b)
        cache.put(c)
        // No fixed partition: both detail entries fit while just one cover is protected.
        assertNotNull(hit(b))
        assertNotNull(hit(c))
        cache.put(d)
        assertNull(hit(b))
        assertSame(a.bitmap, hit(a)?.bitmap)
        cache.put(b, fromHome = true)
        assertNotNull(hit(a, home = true))
        assertNotNull(hit(b))
        cache.put(e, fromHome = true)
        cache.put(d)
        // Only a and e are protected. A detail read cannot renew b's home reservation.
        assertNull(hit(b))
        assertNotNull(hit(a))
        assertNotNull(hit(e))
        cache.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertNotNull(hit(a))
        assertNotNull(hit(e))
        assertNotNull(hit(d))
        cache.updateCovers(emptyMap())
        cache.put(c)
        assertNull(hit(a))
        cache.onLowMemory()
        assertNull(hit(e))
        assertNull(hit(d))
        assertNull(hit(c))
        cache.put(a, fromHome = true)
        cache.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertNull(hit(a))
    }

    @Test fun sameAndFarPageReturnFromFirstLayout() {
        val (doc, ids) = seed(40)
        click("document-$doc")
        clickReadyGrid()
        val before = middle(ids)
        val target = ids.first { before.full(it) }
        evidence("p1c2-before", ids, before)

        openPage(target)
        val returned = firstReturningLayout(ids, "same", ::systemBack)
        assertSamePosition(before, returned)
        evidence("p1c2-same", ids, before)

        val nearby = ids[ids.indexOf(target) + 1]
        assertTrue(before.full(nearby))
        openPage(target)
        click("editor-next")
        awaitPage(nearby)
        assertSamePosition(before, firstReturningLayout(ids, "nearby") { click("editor-back") })

        openPage(target)
        val far = ids[32]
        for (i in ids.indexOf(target) + 1..32) {
            click("editor-next")
            awaitPage(ids[i])
        }
        assertFalse(before.bounds.containsKey(far))
        val distant = firstReturningLayout(ids, "far") { click("editor-back") }
        assertTrue("Final page not visible in every layout: $distant", distant.all { it.full(far) })
        evidence("p1c2-far", ids, distant.first())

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
            assertSamePosition(before, firstReturningLayout(ids, action) { click(action) })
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
            assertSamePosition(before, firstReturningLayout(ids, "loading", ::systemBack))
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
        assertSamePosition(before, firstReturningLayout(pagesA, "recreate") { click("editor-back") })
        click("document-back")
        click("document-$b")
        clickReadyGrid()
        assertEquals(pagesB.first(), checkNotNull(sample(pagesB)).firstId)
        openPage(pagesB.last())
        assertEquals(pagesB.first(), firstReturningLayout(pagesB, "short") { click("editor-back") }.first().firstId)
    }

    @Test fun gapBoundaryReturnPreservesExactViewport() {
        val (doc, ids) = seed(40)
        click("document-$doc")
        clickReadyGrid()
        ui.onNodeWithTag("pages-grid").performScrollToIndex(16)
        val row = checkNotNull(sample(ids))
        val height = row.raw.first { it.index == row.index }.bounds.height.roundToInt()
        assertTrue(row.spacing > 1)
        for ((case, offset) in listOf(height - 1, height + row.spacing / 2, height + row.spacing).withIndex()) {
            ui.runOnIdle { checkNotNull(gridRef?.get()).requestScrollToItem(row.index, offset) }
            ui.waitForIdle()
            val before = checkNotNull(sample(ids))
            when (case) {
                0 -> { assertEquals(row.index, before.index); assertTrue(before.bounds.containsKey(row.firstId)) }
                1 -> {
                    assertEquals(row.index, before.index)
                    assertEquals(offset, before.offset)
                    assertFalse(before.bounds.containsKey(row.firstId))
                }
                2 -> { assertEquals(row.index + row.columns, before.index); assertEquals(0, before.offset) }
            }
            val pair = ids.zipWithNext().first { before.full(it.first) && before.full(it.second) }
            evidence("p1c2-gap-$case-before", ids, before)
            openPage(pair.first)
            assertSamePosition(before, firstReturningLayout(ids, "gap-$case-same", ::systemBack))
            evidence("p1c2-gap-$case-same", ids, before)
            openPage(pair.first)
            click("editor-next")
            awaitPage(pair.second)
            assertSamePosition(before, firstReturningLayout(ids, "gap-$case-nearby") { click("editor-back") })
            evidence("p1c2-gap-$case-nearby", ids, before)
        }
    }

    @Test fun delayedRoomAndRepeatedPublicationCannotReplayConsumedPosition() {
        val (doc, ids) = seed(36)
        val blockNext = AtomicBoolean(false)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val repeats = MutableStateFlow(0)
        val deliveries = AtomicInteger()
        DetailGridTestHooks.pageFlow = { id, room ->
            if (id != doc) room else flow {
                if (blockNext.compareAndSet(true, false)) {
                    entered.complete(Unit)
                    release.await()
                }
                emitAll(combine(room, repeats) { pages, _ -> pages }.onEach { deliveries.incrementAndGet() })
            }
        }
        try {
            click("document-$doc")
            clickReadyGrid()
            val before = middle(ids)
            openPage(ids.first { before.full(it) })
            blockNext.set(true)
            val returned = firstReturningLayout(ids, "delayed") {
                systemBack()
                ui.waitUntil(30_000) { entered.isCompleted }
                ui.onNodeWithTag("pages-grid").assertDoesNotExist()
                assertTrue(layouts.isEmpty())
                release.complete(Unit)
            }
            assertSamePosition(before, returned)
            ui.onNodeWithTag("pages-grid").performTouchInput {
                swipe(center, center - Offset(0f, 180f), durationMillis = 600)
            }
            ui.waitForIdle()
            val scrolled = checkNotNull(sample(ids))
            assertTrue(scrolled.index != before.index || scrolled.offset != before.offset)
            val previous = deliveries.get()
            repeats.value += 1
            ui.waitUntil(30_000) { deliveries.get() > previous }
            ui.waitForIdle()
            assertSamePosition(scrolled, checkNotNull(sample(ids)))
            val repeated = checkNotNull(sample(ids))
            val changed = ids.first { scrolled.full(it) }
            val repo = data().documents
            val old = runBlocking { repo.renderSnapshot(changed) }
            ui.waitUntil(30_000) { drawnRevisions[changed] == old.revision.id }
            val mixed = ui.activity.getString(R.string.mixed_sizes)
            assertFalse(summaryText().contains(mixed))
            val newSize = if (old.geometry.physicalWidthMm == 80.0 && old.geometry.physicalHeightMm == 120.0)
                MmSize(81.0, 121.0) else MmSize(80.0, 120.0)
            val updated = runBlocking {
                repo.setPhysicalSizes(doc, mapOf(changed to old.revision.id), newSize, false)
                repo.renderSnapshot(changed)
            }
            assertNotEquals(old.revision.id, updated.revision.id)
            ui.waitUntil(30_000) {
                drawnRevisions[changed] == updated.revision.id && summaryText().contains(mixed)
            }
            ui.waitForIdle()
            val refreshed = checkNotNull(sample(ids))
            assertSamePosition(scrolled, refreshed)
            evidenceDir()?.let {
                File(it, "p1c2-active-scroll.txt").writeText(
                    "restored=$before\nuserScroll=$scrolled\nafterRepeat=$repeated\nafterRefresh=$refreshed" +
                        "\ndeliveries=${deliveries.get()}\npage=$changed\noldRevision=${old.revision.id}" +
                        "\nnewDrawnRevision=${drawnRevisions[changed]}\nsummary=${summaryText()}")
            }
        } finally {
            release.complete(Unit)
        }
    }

    private fun summaryText(): String = ui.onNodeWithTag("detail-summary").fetchSemanticsNode()
        .config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }

    @Test fun authoritativeEmptyRoomClearsRestoreBeforeNewPagesArrive() {
        val (doc, ids) = seed(32)
        val blockNext = AtomicBoolean(false)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        DetailGridTestHooks.pageFlow = { id, room ->
            if (id != doc) room else flow {
                if (blockNext.compareAndSet(true, false)) {
                    entered.complete(Unit)
                    release.await()
                }
                emitAll(room)
            }
        }
        try {
            click("document-$doc")
            clickReadyGrid()
            val before = middle(ids)
            openPage(ids.first { before.full(it) })
            blockNext.set(true)
            systemBack()
            ui.waitUntil(30_000) { entered.isCompleted }
            ui.onNodeWithTag("pages-grid").assertDoesNotExist()
            runBlocking { data().documents.deletePages(doc, ids.toSet()) }
            release.complete(Unit)
            clickReadyGrid()
            ui.waitUntil(30_000) {
                ui.runOnIdle { gridRef?.get()?.layoutInfo?.totalItemsCount == 0 }
            }
            assertTrue(runBlocking { data().documents.pages(doc).isEmpty() })
            val fresh = runBlocking {
                appendPages(doc, 20)
                data().documents.pages(doc).map { it.id }
            }
            ui.waitUntil(30_000) {
                ui.runOnIdle { gridRef?.get()?.layoutInfo?.totalItemsCount == fresh.size }
            }
            val after = checkNotNull(sample(fresh))
            assertEquals(fresh.first(), after.firstId)
            assertEquals(0, after.offset)
            evidenceDir()?.let {
                File(it, "p1c2-empty-room.txt").writeText(
                    "entry=$before\nauthoritativeEmpty=true\nafterAppend=$after")
            }
        } finally {
            release.complete(Unit)
        }
    }

    @Test fun actualColumnChangeWhileEditingLocatesFinalPage() {
        val (doc, ids) = seed(40)
        click("document-$doc")
        clickReadyGrid()
        val before = middle(ids)
        val target = ids.first { before.full(it) }
        val orientation = ui.runOnIdle { ui.activity.resources.configuration.orientation }
        val original = ui.runOnIdle { ui.activity.requestedOrientation }
        openPage(target)
        try {
            ui.activityRule.scenario.onActivity {
                it.requestedOrientation = if (orientation == Configuration.ORIENTATION_LANDSCAPE)
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            ui.waitUntil(30_000) { ui.runOnIdle { ui.activity.resources.configuration.orientation != orientation } }
            awaitPage(target)
            firstReturningLayout(ids, "columns") { click("editor-back") }.forEach {
                assertNotEquals(before.columns, it.columns)
                assertTrue(it.bounds.containsKey(target))
                assertEquals(0, it.offset)
            }
        } finally {
            ui.activityRule.scenario.onActivity { it.requestedOrientation = original }
        }
    }

    private fun clickReadyGrid() {
        ui.waitUntil(30_000) { ui.onAllNodesWithTag("pages-grid").fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
    }
}
