package com.kitsunescan.core.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.core.storage.ThumbnailStore
import com.kitsunescan.engine.renderer.Adjustment
import com.kitsunescan.engine.renderer.BrushPoint
import com.kitsunescan.engine.renderer.BrushStroke
import com.kitsunescan.engine.renderer.BrushStrokes
import com.kitsunescan.engine.renderer.BrushTool
import com.kitsunescan.engine.renderer.EraseFill
import com.kitsunescan.engine.renderer.MaskRect
import com.kitsunescan.engine.renderer.PageFilter
import com.kitsunescan.engine.renderer.PageRenderer
import com.kitsunescan.engine.renderer.Quad
import com.kitsunescan.feature.documents.ThumbnailCache
import com.kitsunescan.feature.documents.ThumbnailLoadEvent
import com.kitsunescan.feature.importing.ImportCoordinator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class PersistentThumbnailTest {
    private lateinit var root: File
    private lateinit var db: ScanDatabase
    private lateinit var assets: AssetStore
    private lateinit var repo: DocumentRepository
    private lateinit var importer: ImportCoordinator
    private lateinit var renderer: PageRenderer
    private lateinit var thumbStore: ThumbnailStore
    private lateinit var coordinator: ThumbnailCoordinator
    private lateinit var coordScope: CoroutineScope
    private val events = CopyOnWriteArrayList<Triple<String, String, ThumbnailLoadEvent>>()
    private val renderCount = AtomicInteger(0)

    @Before fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        root = File(context.cacheDir, "thumb-test-${UUID.randomUUID()}").apply { mkdirs() }
        db = Room.inMemoryDatabaseBuilder(context, ScanDatabase::class.java).build()
        assets = AssetStore(db, root)
        repo = DocumentRepository(db)
        importer = ImportCoordinator(db, assets, repo)
        renderer = PageRenderer(assets).apply {
            onLayerRender = { renderCount.incrementAndGet() }
        }
        thumbStore = ThumbnailStore(File(root, "thumbnails"))
        coordScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        coordinator = ThumbnailCoordinator(thumbStore, repo, renderer, coordScope) { pageId, revId, event ->
            events.add(Triple(pageId, revId, event))
        }
        repo.thumbnailLifecycle = coordinator
    }

    @After fun tearDown() {
        coordScope.cancel()
        db.close()
        root.deleteRecursively()
    }

    private fun pngBytes(width: Int, height: Int, style: Int = 0): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            when (style) {
                0 -> {
                    // Dense printed text-like lines on white page
                    canvas.drawColor(Color.WHITE)
                    paint.color = Color.BLACK
                    paint.textSize = (minOf(width, height) * 0.03f).coerceAtLeast(10f)
                    var y = paint.textSize * 2
                    var line = 1
                    while (y < height - paint.textSize) {
                        canvas.drawText("KitsuneScan dense text verification line $line — 0123456789", 24f, y, paint)
                        y += paint.textSize * 1.45f
                        line++
                    }
                }
                1 -> {
                    // High-contrast B&W worksheet grid
                    canvas.drawColor(Color.WHITE)
                    paint.color = Color.BLACK
                    paint.strokeWidth = 2f
                    for (x in 0 until width step 40) canvas.drawLine(x.toFloat(), 0f, x.toFloat(), height.toFloat(), paint)
                    for (y in 0 until height step 40) canvas.drawLine(0f, y.toFloat(), width.toFloat(), y.toFloat(), paint)
                }
                2 -> {
                    // Color scan with colored blocks and text
                    canvas.drawColor(Color.rgb(248, 246, 240))
                    paint.color = Color.rgb(30, 90, 180)
                    canvas.drawRect(30f, 30f, width * 0.6f, height * 0.25f, paint)
                    paint.color = Color.rgb(200, 60, 50)
                    canvas.drawCircle(width * 0.7f, height * 0.5f, minOf(width, height) * 0.18f, paint)
                    paint.color = Color.DKGRAY
                    paint.textSize = 24f
                    canvas.drawText("Color Scan Document", 36f, height * 0.8f, paint)
                }
                else -> {
                    // Photo-like smooth gradient bands
                    for (y in 0 until height) {
                        val t = y.toFloat() / height
                        paint.color = Color.rgb((40 + 180 * t).toInt(), (90 + 110 * (1 - t)).toInt(), (160 + 70 * t).toInt())
                        canvas.drawLine(0f, y.toFloat(), width.toFloat(), y.toFloat(), paint)
                    }
                }
            }
            return ByteArrayOutputStream().use { out ->
                check(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally {
            bmp.recycle()
        }
    }

    private suspend fun importPage(docId: String, width: Int = 800, height: Int = 1120, style: Int = 0): PageRow {
        val bytes = pngBytes(width, height, style)
        val pageId = importer.import(docId, "IMAGE") { ByteArrayInputStream(bytes) }.single()
        return repo.pages(docId).single { it.id == pageId }
    }

    @Test fun diskHitSkipsFormalRenderAndPreservesMetadataAndSmallImageSize() = runBlocking {
        // Disable proactive generation for first part so we test demand-load miss -> persist -> disk hit.
        repo.thumbnailLifecycle = null
        val doc = repo.createDocument("Spec-Check")
        val large = importPage(doc.id, width = 1000, height = 1400, style = 0)
        val small = importPage(doc.id, width = 200, height = 300, style = 2)
        val largeHead = repo.head(large.id)
        val smallHead = repo.head(small.id)

        // First load: RENDER_MISS -> async DISK_WRITE
        val firstLarge = coordinator.loadThumbnail(large, largeHead)
        val firstSmall = coordinator.loadThumbnail(small, smallHead)
        coordinator.awaitIdle()

        assertFalse(firstLarge.fromDisk)
        assertFalse(firstSmall.fromDisk)
        assertEquals(2, renderCount.get())
        // Long edge 512, aspect ratio preserved; small image NOT upscaled.
        assertEquals(366, firstLarge.raster.bitmap.width)
        assertEquals(512, firstLarge.raster.bitmap.height)
        assertEquals(200, firstSmall.raster.bitmap.width)
        assertEquals(300, firstSmall.raster.bitmap.height)
        assertTrue(thumbStore.exists(large.id, largeHead.revisionId))
        assertTrue(thumbStore.exists(small.id, smallHead.revisionId))

        // Simulate process restart: new ThumbnailCoordinator sharing only the same disk & DB.
        renderCount.set(0)
        events.clear()
        val restartedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val restarted = ThumbnailCoordinator(thumbStore, repo, renderer, restartedScope) { p, r, e ->
                events.add(Triple(p, r, e))
            }
            val diskLarge = restarted.loadThumbnail(large, largeHead)
            val diskSmall = restarted.loadThumbnail(small, smallHead)

            assertTrue(diskLarge.fromDisk)
            assertTrue(diskSmall.fromDisk)
            // Zero formal PageRenderer.render invocations!
            assertEquals(0, renderCount.get())
            assertEquals(firstLarge.raster.geometry, diskLarge.raster.geometry)
            assertEquals(firstLarge.raster.mock, diskLarge.raster.mock)
            assertEquals(firstLarge.raster.bitmap.width, diskLarge.raster.bitmap.width)
            assertEquals(firstLarge.raster.bitmap.height, diskLarge.raster.bitmap.height)
            assertEquals(firstSmall.raster.bitmap.width, diskSmall.raster.bitmap.width)
            assertEquals(firstSmall.raster.bitmap.height, diskSmall.raster.bitmap.height)
            assertTrue(events.any { it.first == large.id && it.third == ThumbnailLoadEvent.DISK_HIT })
            assertTrue(events.any { it.first == small.id && it.third == ThumbnailLoadEvent.DISK_HIT })
        } finally {
            restartedScope.cancel()
        }
    }

    @Test fun webpQuality85SizesStayCompactAcrossDocumentStyles() = runBlocking {
        val doc = repo.createDocument("Quality-Check")
        val pages = (0..3).map { style -> importPage(doc.id, width = 1200, height = 1600, style = style) }
        coordinator.awaitIdle()
        val usage = thumbStore.diskUsage()
        assertEquals(4, usage.fileCount)
        assertTrue("Expected non-empty WebP output", usage.totalBytes > 0L)
        assertTrue("Expected compact average WebP size (< 128 KiB), was ${usage.averageBytes}", usage.averageBytes < 128 * 1024)
        for (page in pages) {
            val head = repo.head(page.id)
            val loaded = coordinator.loadThumbnail(page, head)
            assertTrue(loaded.fromDisk)
            assertEquals(384, loaded.raster.bitmap.width)
            assertEquals(512, loaded.raster.bitmap.height)
        }
    }

    @Test fun editOperationsInvalidateAndPruneWhileMetadataOpsDoNotRegenerate() = runBlocking {
        val doc = repo.createDocument("Edit-Lifecycle")
        val page1 = importPage(doc.id, width = 600, height = 800, style = 0)
        val page2 = importPage(doc.id, width = 600, height = 800, style = 1)
        coordinator.awaitIdle()
        val initialRev1 = repo.head(page1.id).revisionId
        assertTrue(thumbStore.exists(page1.id, initialRev1))

        // 1. Document rename and page reorder MUST NOT trigger thumbnail regeneration.
        renderCount.set(0)
        repo.rename(doc.id, "Renamed-Lifecycle")
        repo.movePage(doc.id, page2.id, -1)
        repo.reorderPages(doc.id, page1.id, page2.id, listOf(page2.id, page1.id))
        coordinator.awaitIdle()
        assertEquals("Rename/reorder must not re-render thumbnails", 0, renderCount.get())

        // 2. Draft edit + cancel (discardDraft) MUST NOT write a thumbnail or change formal thumbnail.
        val cancelDraft = repo.beginDraft(page1.id)
        repo.saveEditorChange(cancelDraft, null, AdjustmentRow(UUID.randomUUID().toString(), page1.id, Adjustment(brightness = 25).json()))
        val afterDraft = db.documents().draft(page1.id)!!
        repo.discardDraft(page1.id, afterDraft.token, afterDraft.generation)
        coordinator.awaitIdle()
        assertEquals("Cancelled draft must not render thumbnail", 0, renderCount.get())
        assertTrue(thumbStore.exists(page1.id, initialRev1))

        // 3. Crop / geometry commit -> new thumbnail, old pruned.
        val cropDraft = repo.beginDraft(page1.id)
        val origGeo = repo.renderSnapshot(page1.id).geometry
        val croppedGeo = origGeo.copy(
            id = UUID.randomUUID().toString(),
            width = 480,
            height = 640,
            transformJson = Quad(listOf(0.1f, 0.1f, 0.9f, 0.1f, 0.9f, 0.9f, 0.1f, 0.9f)).json()
        )
        val cropSaved = repo.saveEditorChange(cropDraft, croppedGeo, null)
        val cropRev = repo.commitDraft(page1.id, cropSaved.token, cropSaved.generation)
        coordinator.awaitIdle()
        assertTrue(thumbStore.exists(page1.id, cropRev.id))
        assertFalse("Superseded revision thumbnail must be pruned", thumbStore.exists(page1.id, initialRev1))

        // 4. Restoration + Mask commit -> new thumbnail, old pruned.
        val restAsset = assets.ingest("RESTORATION") { ByteArrayInputStream(pngBytes(480, 640, 2)) }
        val restDraft = repo.beginDraft(page1.id)
        val restRow = RestorationRow(
            id = UUID.randomUUID().toString(),
            geometryId = croppedGeo.id,
            inputAssetId = page1.sourceAssetId,
            outputAssetId = restAsset.id,
            modelId = "m1", modelVersion = "1", modelSha256 = "0".repeat(64),
            configJson = "{}", actualBackend = "CPU",
            width = 480, height = 640, aligned = true
        )
        val maskRow = BrushStrokes.mask(
            croppedGeo.id,
            listOf(
                BrushStroke(
                    BrushTool.ERASE,
                    0.04f,
                    MaskRect(0.2f, 0.2f, 0.5f, 0.5f),
                    listOf(listOf(BrushPoint(0.25f, 0.25f), BrushPoint(0.45f, 0.45f))),
                    EraseFill.OPAQUE_WHITE
                )
            )
        )
        val restRev = repo.commitRestoration(restDraft, cropRev.id, restRow, maskRow)
        coordinator.awaitIdle()
        assertTrue(thumbStore.exists(page1.id, restRev.id))
        assertFalse(thumbStore.exists(page1.id, cropRev.id))

        // 5. Adjustment & filter commit -> new thumbnail, old pruned.
        val adjDraft = repo.beginDraft(page1.id)
        val adjSaved = repo.saveEditorChange(adjDraft, null, AdjustmentRow(UUID.randomUUID().toString(), page1.id, Adjustment(filter = PageFilter.BLACK_WHITE).json()))
        val adjRev = repo.commitDraft(page1.id, adjSaved.token, adjSaved.generation)
        coordinator.awaitIdle()
        assertTrue(thumbStore.exists(page1.id, adjRev.id))
        assertFalse(thumbStore.exists(page1.id, restRev.id))

        // 6. Batch restoration commit on page2 -> new thumbnail, old pruned.
        val page2InitialHead = repo.head(page2.id)
        val page2Geo = repo.renderSnapshot(page2.id).geometry
        val batchAsset = assets.ingest("RESTORATION") { ByteArrayInputStream(pngBytes(page2Geo.width, page2Geo.height, 3)) }
        val batchRow = RestorationRow(
            id = UUID.randomUUID().toString(),
            geometryId = page2Geo.id,
            inputAssetId = page2.sourceAssetId,
            outputAssetId = batchAsset.id,
            modelId = "m1", modelVersion = "1", modelSha256 = "0".repeat(64),
            configJson = "{}", actualBackend = "CPU",
            width = page2Geo.width, height = page2Geo.height, aligned = true
        )
        val batchRev = repo.commitBatchRestoration(page2.id, page2InitialHead.revisionId, page2InitialHead.generation, batchRow)
        coordinator.awaitIdle()
        assertTrue(thumbStore.exists(page2.id, batchRev.id))
        assertFalse(thumbStore.exists(page2.id, page2InitialHead.revisionId))

        // 7. Emulate an older install with a retained revision for the legacy switch path.
        val source = checkNotNull(repo.renderSnapshot(page1.id).sourceGeometry)
        db.documents().insertRevision(EditRevisionRow(initialRev1, page1.id, source.id, createdAt = 1))
        val currentHead = repo.head(page1.id)
        repo.selectRevision(page1.id, initialRev1, currentHead.generation)
        coordinator.awaitIdle()
        assertTrue(thumbStore.exists(page1.id, initialRev1))
        assertFalse(thumbStore.exists(page1.id, adjRev.id))

        // 8. Restore original via draft -> new revision generated, old pruned.
        val restoreOrigDraft = repo.beginDraft(page1.id)
        val sourceGeo = repo.renderSnapshot(page1.id).sourceGeometry!!
        val origSaved = repo.saveDraft(page1.id, restoreOrigDraft.token, restoreOrigDraft.generation, sourceGeo.id)
        val origRev = repo.commitDraft(page1.id, origSaved.token, origSaved.generation)
        coordinator.awaitIdle()
        assertTrue(thumbStore.exists(page1.id, origRev.id))
        assertFalse(thumbStore.exists(page1.id, initialRev1))
    }

    @Test fun errorRecoveryHandlesCorruptEmptyWrongSizeWriteFailureBrokenAssetAndDeletes() = runBlocking {
        val doc = repo.createDocument("Error-Recovery")
        val page = importPage(doc.id, width = 600, height = 900, style = 0)
        coordinator.awaitIdle()
        val head = repo.head(page.id)
        val thumbFile = thumbStore.fileFor(page.id, head.revisionId)
        assertTrue(thumbFile.isFile)

        // 1. Corrupt bytes -> DISK_FAILURE, fallback render, re-persist valid WebP.
        thumbFile.writeBytes(byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x00, 0x01, 0x02))
        events.clear()
        renderCount.set(0)
        val afterCorrupt = coordinator.loadThumbnail(page, head)
        coordinator.awaitIdle()
        assertFalse(afterCorrupt.fromDisk)
        assertEquals(1, renderCount.get())
        assertTrue(events.any { it.third == ThumbnailLoadEvent.DISK_FAILURE })
        assertTrue(events.any { it.third == ThumbnailLoadEvent.DISK_WRITE })
        assertTrue(coordinator.loadThumbnail(page, head).fromDisk)

        // 2. Empty 0-byte file -> DISK_FAILURE, fallback render, re-persist.
        thumbFile.writeBytes(ByteArray(0))
        events.clear()
        val afterEmpty = coordinator.loadThumbnail(page, head)
        coordinator.awaitIdle()
        assertFalse(afterEmpty.fromDisk)
        assertTrue(events.any { it.third == ThumbnailLoadEvent.DISK_FAILURE })
        assertTrue(coordinator.loadThumbnail(page, head).fromDisk)

        // 3. Wrong-dimension WebP -> DISK_FAILURE, fallback render, re-persist.
        val wrongBmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        try {
            FileOutputStream(thumbFile).use { wrongBmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 85, it) }
        } finally {
            wrongBmp.recycle()
        }
        events.clear()
        val afterWrongDim = coordinator.loadThumbnail(page, head)
        coordinator.awaitIdle()
        assertFalse(afterWrongDim.fromDisk)
        assertEquals(341, afterWrongDim.raster.bitmap.width)
        assertEquals(512, afterWrongDim.raster.bitmap.height)
        assertTrue(events.any { it.third == ThumbnailLoadEvent.DISK_FAILURE })

        // 4. Write failure (encoder returns false) does not crash loadThumbnail.
        val failingStore = ThumbnailStore(
            root = File(root, "thumbnails-fail"),
            encoder = object : ThumbnailStore.ThumbnailEncoder {
                override fun encode(bitmap: Bitmap, quality: Int, output: FileOutputStream) = false
            }
        )
        val failEvents = CopyOnWriteArrayList<ThumbnailLoadEvent>()
        val failScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val failCoord = ThumbnailCoordinator(failingStore, repo, renderer, failScope) { _, _, e -> failEvents.add(e) }
            val result = failCoord.loadThumbnail(page, head)
            failCoord.awaitIdle()
            assertNotNull(result.raster.bitmap)
            assertTrue(failEvents.contains(ThumbnailLoadEvent.DISK_FAILURE))
        } finally {
            failScope.cancel()
        }

        // 5. Leftover .tmp, old format version v0/, and orphaned page dir cleaned by maintenance.
        val oldFormatDir = File(root, "thumbnails/v0/orphan").apply { mkdirs() }
        File(oldFormatDir, "stale.webp").writeBytes(byteArrayOf(1, 2, 3))
        val orphanPageId = UUID.randomUUID().toString()
        val orphanDir = thumbStore.pageDir(orphanPageId).apply { mkdirs() }
        File(orphanDir, "${UUID.randomUUID()}.webp").writeBytes(byteArrayOf(4, 5, 6))
        val staleTemp = File(thumbStore.pageDir(page.id), ".${head.revisionId}.leftover.tmp").apply { writeBytes(byteArrayOf(7)) }

        coordinator.runMaintenanceNow()
        assertFalse(File(root, "thumbnails/v0").exists())
        assertFalse(orphanDir.exists())
        assertFalse(staleTemp.exists())
        assertTrue("Valid thumbnail must survive maintenance", thumbFile.exists())

        // 6. Broken formal asset in DB must NOT serve cached disk thumbnail.
        db.assets().broken(page.sourceAssetId, "Simulated corruption")
        var threwOnBroken = false
        try {
            coordinator.loadThumbnail(page, head)
        } catch (_: Exception) {
            threwOnBroken = true
        }
        assertTrue("Broken formal asset must not be masked by disk thumbnail", threwOnBroken)

        // 7. Permanent page & document deletion removes thumbnail directories.
        val doc2 = repo.createDocument("Delete-Check")
        val pA = importPage(doc2.id, 300, 400, 0)
        val pB = importPage(doc2.id, 300, 400, 1)
        coordinator.awaitIdle()
        assertTrue(thumbStore.pageDir(pA.id).isDirectory)
        assertTrue(thumbStore.pageDir(pB.id).isDirectory)

        repo.deletePages(doc2.id, setOf(pA.id))
        coordinator.awaitIdle()
        assertFalse("Deleted page thumbnail dir must be removed", thumbStore.pageDir(pA.id).exists())
        assertTrue(thumbStore.pageDir(pB.id).isDirectory)

        repo.deleteDocuments(setOf(doc2.id))
        coordinator.awaitIdle()
        assertFalse("Deleted document page thumbnail dir must be removed", thumbStore.pageDir(pB.id).exists())
    }

    @Test fun concurrencyDeduplicationAndRapidCommitCoalescing(): Unit = runBlocking {
        repo.thumbnailLifecycle = null
        val doc = repo.createDocument("Concurrency")
        val page = importPage(doc.id, width = 800, height = 1000, style = 2)
        val headA = repo.head(page.id)

        // 1. Multiple concurrent demand loads for the same (pageId, revisionId) render only ONCE.
        renderCount.set(0)
        val results = (1..6).map {
            async(Dispatchers.IO) { coordinator.loadThumbnail(page, headA) }
        }.awaitAll()
        coordinator.awaitIdle()
        assertEquals("Concurrent requests for same version must deduplicate to 1 render", 1, renderCount.get())
        assertEquals(6, results.size)

        // 2. Rapid consecutive commits coalesce so only latest revision survives on disk.
        repo.thumbnailLifecycle = coordinator
        var lastRevId = repo.head(page.id).revisionId
        for (i in 1..4) {
            val d = repo.beginDraft(page.id)
            val s = repo.saveEditorChange(d, null, AdjustmentRow(UUID.randomUUID().toString(), page.id, Adjustment(brightness = i * 5).json()))
            lastRevId = repo.commitDraft(page.id, s.token, s.generation).id
        }
        coordinator.awaitIdle()
        val filesAfterRapid = thumbStore.pageDir(page.id).listFiles()?.filter { it.name.endsWith(".webp") }.orEmpty()
        assertEquals(1, filesAfterRapid.size)
        assertEquals("$lastRevId.webp", filesAfterRapid.single().name)
    }

    @Test fun asyncWriteWindowReusesResultWithoutDuplicateRender(): Unit = runBlocking {
        repo.thumbnailLifecycle = null
        val encodeEntered = CompletableDeferred<Unit>()
        val releaseEncode = CompletableDeferred<Unit>()
        val gatedStore = ThumbnailStore(
            root = File(root, "thumbnails-async-window"),
            encoder = object : ThumbnailStore.ThumbnailEncoder {
                override fun encode(bitmap: Bitmap, quality: Int, output: FileOutputStream): Boolean {
                    encodeEntered.complete(Unit)
                    runBlocking { releaseEncode.await() }
                    return ThumbnailStore.AndroidWebpThumbnailEncoder.encode(bitmap, quality, output)
                }
            }
        )
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val coordA = ThumbnailCoordinator(gatedStore, repo, renderer, scopeA)
            val doc = repo.createDocument("Async-Window")
            val page = importPage(doc.id, width = 800, height = 1000, style = 0)
            val head = repo.head(page.id)

            renderCount.set(0)
            // First caller gets Bitmap immediately without waiting for WebP encode/publish.
            val first = coordA.loadThumbnail(page, head)
            encodeEntered.await()
            assertFalse(first.fromDisk)
            assertFalse(first.raster.bitmap.isRecycled)
            assertFalse("Disk file must not be published while encode is paused", gatedStore.exists(page.id, head.revisionId))
            assertEquals(1, renderCount.get())
            assertEquals(1, coordA.pendingWriteCountForTest())

            // Second foreground request during async write window reuses rendered Bitmap immediately.
            val second = coordA.loadThumbnail(page, head)
            assertFalse(second.raster.bitmap.isRecycled)
            assertEquals(first.raster.bitmap.width, second.raster.bitmap.width)
            assertEquals(first.raster.bitmap.height, second.raster.bitmap.height)
            assertEquals("Duplicate render must NOT occur during async write window", 1, renderCount.get())

            // Proactive commit notification for the same revision during async write must not re-render either.
            coordA.onPageCommitted(page.id, head.revisionId)
            assertEquals(1, renderCount.get())

            // Release write -> file publishes and temporary pendingWrites state is released.
            releaseEncode.complete(Unit)
            coordA.awaitIdle()
            assertTrue(gatedStore.exists(page.id, head.revisionId))
            assertEquals(0, coordA.pendingWriteCountForTest())
            assertEquals(1, renderCount.get())
        } finally {
            releaseEncode.complete(Unit)
            scopeA.cancel()
        }
    }

    @Test fun fastScrollCancelsUnstartedWaitingTasksWithoutBlockingVisiblePage(): Unit = runBlocking {
        repo.thumbnailLifecycle = null
        val doc = repo.createDocument("Fast-Scroll")
        val pages = (0 until 10).map { importPage(doc.id, width = 600, height = 800, style = it % 4) }
        val heads = pages.associate { it.id to repo.head(it.id) }

        val activeEntered = AtomicInteger(0)
        val bothPermitsHeld = CompletableDeferred<Unit>()
        val releasePermits = CompletableDeferred<Unit>()
        val renderedPageIds = CopyOnWriteArrayList<String>()

        coordinator.beforeFormalRender = { pageId, _ ->
            renderedPageIds.add(pageId)
            if (activeEntered.incrementAndGet() <= 2) {
                if (activeEntered.get() == 2) bothPermitsHeld.complete(Unit)
                releasePermits.await()
            }
        }
        try {
            // 1. Occupy both foreground render permits with pages 0 & 1.
            val active0 = async(Dispatchers.IO) { coordinator.loadThumbnail(pages[0], heads.getValue(pages[0].id)) }
            val active1 = async(Dispatchers.IO) { coordinator.loadThumbnail(pages[1], heads.getValue(pages[1].id)) }
            bothPermitsHeld.await()

            // 2. Enqueue 6 off-screen waiting requests (pages 2..7) and wait until all are registered in flight.
            val offscreenJobs = (2..7).map { idx ->
                async(Dispatchers.IO) { coordinator.loadThumbnail(pages[idx], heads.getValue(pages[idx].id)) }
            }
            while (coordinator.inFlightCountForTest() < 8) {
                kotlinx.coroutines.yield()
            }

            // 3. Simulate fast scrolling off screen: cancel pages 2..7 before they start rendering.
            offscreenJobs.forEach { it.cancel() }
            offscreenJobs.forEach { runCatching { it.join() } }
            assertEquals("Only the 2 active renders should remain in flight", 2, coordinator.inFlightCountForTest())

            // 4. Submit currently visible pages 8 & 9, then release permits.
            val visible8 = async(Dispatchers.IO) { coordinator.loadThumbnail(pages[8], heads.getValue(pages[8].id)) }
            val visible9 = async(Dispatchers.IO) { coordinator.loadThumbnail(pages[9], heads.getValue(pages[9].id)) }
            releasePermits.complete(Unit)

            assertNotNull(active0.await().raster.bitmap)
            assertNotNull(active1.await().raster.bitmap)
            assertNotNull(visible8.await().raster.bitmap)
            assertNotNull(visible9.await().raster.bitmap)
            coordinator.awaitIdle()

            // Off-screen cancelled pages 2..7 were skipped; only 0, 1, 8, 9 rendered.
            assertEquals(4, renderedPageIds.size)
            assertTrue(renderedPageIds.containsAll(listOf(pages[0].id, pages[1].id, pages[8].id, pages[9].id)))
            for (idx in 2..7) {
                assertFalse("Cancelled off-screen page $idx must not render", pages[idx].id in renderedPageIds)
            }
            assertEquals(0, coordinator.inFlightCountForTest())
            assertEquals(0, coordinator.activeForegroundCountForTest())
            assertEquals(0, coordinator.pendingWorkCountForTest())

            // 5. Proactive preservation: if page 2 had a queued proactive task, foreground joins & cancels
            // before render starts -> proactive task is re-enqueued and still persists to disk!
            val p2 = pages[2]
            val h2 = heads.getValue(p2.id)
            val holdProactive = CompletableDeferred<Unit>()
            val entered0 = CompletableDeferred<Unit>()
            val entered1 = CompletableDeferred<Unit>()
            val p3 = pages[3]
            val h3 = heads.getValue(p3.id)
            val p4 = pages[4]
            val h4 = heads.getValue(p4.id)
            coordinator.beforeFormalRender = { pid, _ ->
                if (pid == p3.id) { entered0.complete(Unit); holdProactive.await() }
                if (pid == p4.id) { entered1.complete(Unit); holdProactive.await() }
            }
            val hold3 = async(Dispatchers.IO) { coordinator.loadThumbnail(p3, h3) }
            val hold4 = async(Dispatchers.IO) { coordinator.loadThumbnail(p4, h4) }
            entered0.await(); entered1.await()
            coordinator.onPageCommitted(p2.id, h2.revisionId)
            val fg2 = async(Dispatchers.IO) { coordinator.loadThumbnail(p2, h2) }
            while (coordinator.inFlightCountForTest() < 3) {
                kotlinx.coroutines.yield()
            }
            fg2.cancel()
            runCatching { fg2.join() }
            holdProactive.complete(Unit)
            hold3.await(); hold4.await()
            coordinator.awaitIdle()
            assertTrue("Proactive task must survive cancelled foreground waiter and persist to disk", thumbStore.exists(p2.id, h2.revisionId))
        } finally {
            coordinator.beforeFormalRender = null
            releasePermits.complete(Unit)
        }
    }

    @Test fun multipleWaitersCancellingOneStillDeliversResultWithSingleRender(): Unit = runBlocking {
        repo.thumbnailLifecycle = null
        val doc = repo.createDocument("Multi-Waiter")
        val page = importPage(doc.id, width = 600, height = 800, style = 1)
        val head = repo.head(page.id)

        val renderEntered = CompletableDeferred<Unit>()
        val releaseRender = CompletableDeferred<Unit>()
        coordinator.beforeFormalRender = { _, _ ->
            renderEntered.complete(Unit)
            releaseRender.await()
        }
        try {
            renderCount.set(0)
            val caller1 = async(Dispatchers.IO) { coordinator.loadThumbnail(page, head) }
            val caller2 = async(Dispatchers.IO) { coordinator.loadThumbnail(page, head) }
            renderEntered.await()
            // Cancel one waiter while the other remains active.
            caller1.cancel()
            runCatching { caller1.join() }

            releaseRender.complete(Unit)
            val result2 = caller2.await()
            coordinator.awaitIdle()

            assertNotNull(result2.raster.bitmap)
            assertFalse(result2.raster.bitmap.isRecycled)
            assertEquals("Single shared render must serve remaining waiter", 1, renderCount.get())
            assertEquals(0, coordinator.inFlightCountForTest())
            assertEquals(0, coordinator.activeForegroundCountForTest())
        } finally {
            coordinator.beforeFormalRender = null
            releaseRender.complete(Unit)
        }
    }

    @Test fun realWriteRacesAbortStalePublishOnDeleteCommitAndHistoryRestore(): Unit = runBlocking {
        // Injectable encoder that pauses right after writing temp bytes, before beforePublish + atomic move.
        var pauseNext = false
        var tempWritten = CompletableDeferred<Unit>()
        var allowPublish = CompletableDeferred<Unit>()
        val raceStore = ThumbnailStore(
            root = File(root, "thumbnails-race"),
            encoder = object : ThumbnailStore.ThumbnailEncoder {
                override fun encode(bitmap: Bitmap, quality: Int, output: FileOutputStream): Boolean {
                    val ok = ThumbnailStore.AndroidWebpThumbnailEncoder.encode(bitmap, quality, output)
                    if (pauseNext) {
                        pauseNext = false
                        tempWritten.complete(Unit)
                        runBlocking { allowPublish.await() }
                    }
                    return ok
                }
            }
        )
        val raceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val raceCoord = ThumbnailCoordinator(raceStore, repo, renderer, raceScope)
            repo.thumbnailLifecycle = raceCoord

            // Case D1: Permanent page delete while temp file is written and awaiting atomic publish.
            val doc = repo.createDocument("Write-Races")
            repo.thumbnailLifecycle = null
            val pageDel = importPage(doc.id, width = 500, height = 700, style = 0)
            val headDel = repo.head(pageDel.id)
            repo.thumbnailLifecycle = raceCoord

            pauseNext = true
            tempWritten = CompletableDeferred()
            allowPublish = CompletableDeferred()
            raceCoord.loadThumbnail(pageDel, headDel)
            tempWritten.await()

            // Delete page while write is paused -> must not deadlock and must abort stale publish.
            repo.deletePages(doc.id, setOf(pageDel.id))
            allowPublish.complete(Unit)
            raceCoord.awaitIdle()
            assertFalse("Deleted page must not retain thumbnail directory", raceStore.pageDir(pageDel.id).exists())

            // Case D2: New version B committed while rev A temp file is paused before publish.
            repo.thumbnailLifecycle = null
            val pageEdit = importPage(doc.id, width = 500, height = 700, style = 1)
            val headA = repo.head(pageEdit.id)
            repo.thumbnailLifecycle = raceCoord

            pauseNext = true
            tempWritten = CompletableDeferred()
            allowPublish = CompletableDeferred()
            raceCoord.loadThumbnail(pageEdit, headA)
            tempWritten.await()

            val draftB = repo.beginDraft(pageEdit.id)
            val savedB = repo.saveEditorChange(draftB, null, AdjustmentRow(UUID.randomUUID().toString(), pageEdit.id, Adjustment(contrast = 25).json()))
            val revB = repo.commitDraft(pageEdit.id, savedB.token, savedB.generation)
            allowPublish.complete(Unit)
            raceCoord.awaitIdle()

            assertFalse("Stale rev A must not exist after rev B committed", raceStore.exists(pageEdit.id, headA.revisionId))
            assertTrue("Current rev B must exist on disk", raceStore.exists(pageEdit.id, revB.id))

            // Case D3: History restore back to rev A while rev C temp file is paused before publish.
            repo.thumbnailLifecycle = null
            val draftC = repo.beginDraft(pageEdit.id)
            val savedC = repo.saveEditorChange(draftC, null, AdjustmentRow(UUID.randomUUID().toString(), pageEdit.id, Adjustment(filter = PageFilter.GRAYSCALE).json()))
            val revC = repo.commitDraft(pageEdit.id, savedC.token, savedC.generation)
            val headC = repo.head(pageEdit.id)
            repo.thumbnailLifecycle = raceCoord

            pauseNext = true
            tempWritten = CompletableDeferred()
            allowPublish = CompletableDeferred()
            raceCoord.loadThumbnail(pageEdit, headC)
            tempWritten.await()

            val source = checkNotNull(repo.renderSnapshot(pageEdit.id).sourceGeometry)
            db.documents().insertRevision(EditRevisionRow(headA.revisionId, pageEdit.id, source.id, createdAt = 1))
            repo.selectRevision(pageEdit.id, headA.revisionId, headC.generation)
            allowPublish.complete(Unit)
            raceCoord.awaitIdle()

            assertFalse("Superseded rev C must not overwrite restored rev A", raceStore.exists(pageEdit.id, revC.id))
            assertTrue("Restored historical rev A must exist on disk", raceStore.exists(pageEdit.id, headA.revisionId))
        } finally {
            allowPublish.complete(Unit)
            raceScope.cancel()
        }
    }

    @Test fun maintenanceIntervalFormatUpgradeClockRollbackAndConcurrentSafety(): Unit = runBlocking {
        val state = InMemoryThumbnailMaintenanceState()
        var nowMs = 1_700_000_000_000L
        val maintScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val visited = CopyOnWriteArrayList<String>()
        try {
            val maintCoord = ThumbnailCoordinator(
                store = thumbStore,
                documents = repo,
                renderer = renderer,
                scope = maintScope,
                maintenanceState = state,
                maintenanceIntervalMs = ThumbnailCoordinator.DEFAULT_MAINTENANCE_INTERVAL_MS,
                clock = { nowMs }
            )
            maintCoord.onMaintenancePageVisit = { visited.add(it) }
            repo.thumbnailLifecycle = maintCoord

            val doc = repo.createDocument("Maint-Policy")
            val page = importPage(doc.id, width = 500, height = 700, style = 0)
            maintCoord.awaitIdle()
            val head = repo.head(page.id)

            // 1. First maintenance runs, cleans v0 & orphan, records success.
            val v0Dir = File(root, "thumbnails/v0/old").apply { mkdirs() }
            File(v0Dir, "a.webp").writeBytes(byteArrayOf(1, 2))
            val orphanId = UUID.randomUUID().toString()
            val orphanDir = thumbStore.pageDir(orphanId).apply { mkdirs() }
            File(orphanDir, "${UUID.randomUUID()}.webp").writeBytes(byteArrayOf(3, 4))

            assertTrue(maintCoord.runMaintenanceNow())
            assertFalse(File(root, "thumbnails/v0").exists())
            assertFalse(orphanDir.exists())
            assertEquals(nowMs, state.lastSuccessAtMs)
            assertEquals(ThumbnailStore.FORMAT_VERSION, state.lastFormatVersion)

            // 2. Within 7 days -> skipped with 0 page visits and 0 directory scans.
            visited.clear()
            nowMs += 3L * 24 * 60 * 60 * 1000
            assertFalse(maintCoord.shouldRunMaintenance())
            maintCoord.scheduleMaintenance()
            maintCoord.awaitIdle()
            assertFalse(maintCoord.runMaintenanceNow())
            assertEquals("Skipped maintenance must visit 0 directories", 0, visited.size)

            // 3. Past 7 days -> executes again.
            nowMs += 5L * 24 * 60 * 60 * 1000 // +8 days total
            assertTrue(maintCoord.shouldRunMaintenance())
            assertTrue(maintCoord.runMaintenanceNow())
            assertEquals(nowMs, state.lastSuccessAtMs)
            assertTrue(visited.contains(page.id))

            // 4. System clock rollback -> self-heals and runs.
            visited.clear()
            nowMs -= 2L * 24 * 60 * 60 * 1000
            assertTrue("Clock rollback must trigger maintenance self-heal", maintCoord.shouldRunMaintenance())
            assertTrue(maintCoord.runMaintenanceNow())
            assertEquals(nowMs, state.lastSuccessAtMs)

            // 5. Maintenance failure -> does NOT record success; next attempt retries.
            val beforeFailureTs = state.lastSuccessAtMs
            nowMs += 8L * 24 * 60 * 60 * 1000
            maintCoord.onMaintenancePageVisit = { throw IllegalStateException("Simulated IO failure") }
            var failed = false
            try {
                maintCoord.runMaintenanceNow()
            } catch (_: IllegalStateException) {
                failed = true
            }
            assertTrue(failed)
            assertEquals("Failed maintenance must not advance timestamp", beforeFailureTs, state.lastSuccessAtMs)
            maintCoord.onMaintenancePageVisit = { visited.add(it) }
            assertTrue("Retry after failure must succeed", maintCoord.runMaintenanceNow())
            assertEquals(nowMs, state.lastSuccessAtMs)

            // 6. Format version upgrade forces maintenance even within 7 days.
            val v2Store = ThumbnailStore(File(root, "thumbnails"), formatVersion = 2)
            val v2Coord = ThumbnailCoordinator(
                store = v2Store,
                documents = repo,
                renderer = renderer,
                scope = maintScope,
                maintenanceState = state,
                clock = { nowMs + 1_000L }
            )
            assertTrue("Format version upgrade must force maintenance", v2Coord.shouldRunMaintenance())
            assertTrue(v2Coord.runMaintenanceNow())
            assertEquals(2, state.lastFormatVersion)
            assertFalse("Old v1 directory must be removed after format upgrade", File(root, "thumbnails/v1").exists())

            // 7. Concurrent safety: edit existing page & add new page while maintenance is paused mid-pass.
            val safeState = InMemoryThumbnailMaintenanceState()
            val safeStore = ThumbnailStore(File(root, "thumbnails-safe"))
            val safeCoord = ThumbnailCoordinator(safeStore, repo, renderer, maintScope, maintenanceState = safeState, clock = { nowMs })
            repo.thumbnailLifecycle = safeCoord
            val existingPage = importPage(doc.id, width = 400, height = 500, style = 0)
            safeCoord.awaitIdle()
            val existingRev1 = repo.head(existingPage.id).revisionId
            // Plant a stale temp file so maintenance enters cleanup path for existingPage.
            File(safeStore.pageDir(existingPage.id), ".$existingRev1.stale.tmp").writeBytes(byteArrayOf(9))

            val visitEntered = CompletableDeferred<Unit>()
            val resumeVisit = CompletableDeferred<Unit>()
            safeCoord.onMaintenancePageVisit = { id ->
                if (id == existingPage.id) {
                    visitEntered.complete(Unit)
                    resumeVisit.await()
                }
            }
            val maintJob = async(Dispatchers.IO) { safeCoord.runMaintenanceNow() }
            visitEntered.await()

            // Edit existingPage and add a brand-new page while maintenance is mid-pass!
            val editDraft = repo.beginDraft(existingPage.id)
            val editSaved = repo.saveEditorChange(editDraft, null, AdjustmentRow(UUID.randomUUID().toString(), existingPage.id, Adjustment(brightness = 12).json()))
            val existingRev2 = repo.commitDraft(existingPage.id, editSaved.token, editSaved.generation)
            val addedPage = importPage(doc.id, width = 400, height = 500, style = 2)
            safeCoord.awaitIdle()
            val addedHead = repo.head(addedPage.id)

            resumeVisit.complete(Unit)
            assertTrue(maintJob.await())
            assertTrue("Newly committed rev2 must NOT be mis-deleted by maintenance", safeStore.exists(existingPage.id, existingRev2.id))
            assertTrue("Newly added page must NOT be mis-deleted by maintenance", safeStore.exists(addedPage.id, addedHead.revisionId))
            assertTrue(head.revisionId.isNotEmpty())

            // 8. SharedPrefsThumbnailMaintenanceState persists across instances.
            val ctx = InstrumentationRegistry.getInstrumentation().targetContext
            val prefs1 = SharedPrefsThumbnailMaintenanceState(ctx)
            prefs1.recordSuccess(nowMs, ThumbnailStore.FORMAT_VERSION)
            val prefs2 = SharedPrefsThumbnailMaintenanceState(ctx)
            assertEquals(nowMs, prefs2.lastSuccessAtMs)
            assertEquals(ThumbnailStore.FORMAT_VERSION, prefs2.lastFormatVersion)
        } finally {
            maintScope.cancel()
        }
    }

    @Test fun benchmark24PageDocumentColdWarmMemoryAndSinglePageEdit(): Unit = runBlocking {
        // Turn off proactive generation during seeding so Scenario A measures true cold load (no disk, no memory).
        repo.thumbnailLifecycle = null
        val pageCount = 24
        val doc = repo.createDocument("Benchmark-24p")
        val pages = (0 until pageCount).map { idx ->
            // Higher-resolution working images (1600x2200) with adjustments and AI restoration outputs.
            val p = importPage(doc.id, width = 1600, height = 2200, style = idx % 4)
            if (idx % 4 == 0) {
                val geo = repo.renderSnapshot(p.id).geometry
                val restAsset = assets.ingest("RESTORATION") { ByteArrayInputStream(pngBytes(geo.width, geo.height, 0)) }
                val draft = repo.beginDraft(p.id)
                val row = RestorationRow(
                    id = UUID.randomUUID().toString(),
                    geometryId = geo.id,
                    inputAssetId = p.sourceAssetId,
                    outputAssetId = restAsset.id,
                    modelId = "bench-model", modelVersion = "1", modelSha256 = "0".repeat(64),
                    configJson = "{}", actualBackend = "CPU",
                    width = geo.width, height = geo.height, aligned = true
                )
                repo.commitRestoration(draft, draft.baseRevisionId, row, null)
            } else if (idx % 3 == 0) {
                val d = repo.beginDraft(p.id)
                val s = repo.saveEditorChange(d, null, AdjustmentRow(UUID.randomUUID().toString(), p.id, Adjustment(contrast = 15, filter = PageFilter.ENHANCE).json()))
                repo.commitDraft(p.id, s.token, s.generation)
            }
            p
        }
        val heads = pages.associate { it.id to repo.head(it.id) }

        // Scenario A: Cold (empty memory cache, no persistent thumbnails)
        renderCount.set(0)
        events.clear()
        val memCache = ThumbnailCache()
        val coldStart = SystemClock.elapsedRealtime()
        for (page in pages) {
            val head = heads.getValue(page.id)
            val loaded = coordinator.loadThumbnail(page, head)
            memCache.put(loaded.raster, fromHome = false)
        }
        val coldMs = SystemClock.elapsedRealtime() - coldStart
        coordinator.awaitIdle()
        val coldRenders = renderCount.get()
        val coldWrites = events.count { it.third == ThumbnailLoadEvent.DISK_WRITE }
        val usage = thumbStore.diskUsage()
        assertEquals(pageCount, coldRenders)
        assertEquals(pageCount, coldWrites)
        assertEquals(pageCount, usage.fileCount)

        // Scenario B: Warm disk (cleared memory cache / simulated process restart)
        renderCount.set(0)
        events.clear()
        val warmMemCache = ThumbnailCache()
        val warmStart = SystemClock.elapsedRealtime()
        for (page in pages) {
            val head = heads.getValue(page.id)
            val loaded = coordinator.loadThumbnail(page, head)
            assertTrue("Expected disk hit for ${page.id}", loaded.fromDisk)
            warmMemCache.put(loaded.raster, fromHome = false)
        }
        val warmMs = SystemClock.elapsedRealtime() - warmStart
        val warmRenders = renderCount.get()
        val warmDiskHits = events.count { it.third == ThumbnailLoadEvent.DISK_HIT }
        assertEquals("Warm disk reload MUST invoke PageRenderer.render 0 times", 0, warmRenders)
        assertEquals(pageCount, warmDiskHits)

        // Scenario C: Memory cache hit
        renderCount.set(0)
        events.clear()
        val memStart = SystemClock.elapsedRealtime()
        var memHits = 0
        for (page in pages) {
            val head = heads.getValue(page.id)
            val hit = warmMemCache.get(page, head, fromHome = false)
            assertNotNull(hit)
            memHits++
        }
        val memMs = SystemClock.elapsedRealtime() - memStart
        assertEquals(pageCount, memHits)
        assertEquals(0, renderCount.get())
        assertEquals(0, events.count { it.third == ThumbnailLoadEvent.DISK_HIT })

        // Scenario D: Modify 1 page out of 24, clear memory cache, reload all 24
        val editedPage = pages[10]
        val editDraft = repo.beginDraft(editedPage.id)
        val editSaved = repo.saveEditorChange(editDraft, null, AdjustmentRow(UUID.randomUUID().toString(), editedPage.id, Adjustment(filter = PageFilter.GRAYSCALE).json()))
        val newRev = repo.commitDraft(editedPage.id, editSaved.token, editSaved.generation)
        assertNotEquals(heads.getValue(editedPage.id).revisionId, newRev.id)
        val updatedHeads = pages.associate { it.id to repo.head(it.id) }

        renderCount.set(0)
        events.clear()
        val singleEditStart = SystemClock.elapsedRealtime()
        for (page in pages) {
            val head = updatedHeads.getValue(page.id)
            val loaded = coordinator.loadThumbnail(page, head)
            if (page.id == editedPage.id) {
                assertFalse("Modified page must re-render", loaded.fromDisk)
            } else {
                assertTrue("Unmodified page ${page.id} must hit disk", loaded.fromDisk)
            }
        }
        val singleEditMs = SystemClock.elapsedRealtime() - singleEditStart
        coordinator.awaitIdle()
        val singleEditRenders = renderCount.get()
        val singleEditDiskHits = events.count { it.third == ThumbnailLoadEvent.DISK_HIT }
        assertEquals("Only the 1 modified page should invoke PageRenderer.render", 1, singleEditRenders)
        assertEquals(pageCount - 1, singleEditDiskHits)

        val summary = "pages=$pageCount sourceSize=1600x2200 restoredPages=6 " +
            "coldMs=$coldMs coldRenders=$coldRenders coldWrites=$coldWrites " +
            "warmDiskMs=$warmMs warmRenders=$warmRenders warmDiskHits=$warmDiskHits " +
            "memMs=$memMs memHits=$memHits " +
            "singleEditMs=$singleEditMs singleEditRenders=$singleEditRenders singleEditDiskHits=$singleEditDiskHits " +
            "diskFiles=${usage.fileCount} diskTotalBytes=${usage.totalBytes} diskAvgBytes=${usage.averageBytes}"
        Log.i("PersistentThumbnailBench", summary)
        if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") == "true") {
            val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "comparison-screenshots").apply { mkdirs() }
            File(dir, "persistent-thumbnail-benchmark.txt").writeText("$summary\n")
        }
    }
}
