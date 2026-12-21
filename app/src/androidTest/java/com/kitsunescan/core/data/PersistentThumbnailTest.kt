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

        // 7. Restore historical revision (selectRevision) -> restores initialRev1 and prunes adjRev.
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

    @Test fun concurrencyDeduplicationAndStaleWriteProtection() = runBlocking {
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

        // 2. Scenario A: Stale revision A tries to persist AFTER revision B is committed -> aborted, B preserved.
        val staleBitmap = Bitmap.createBitmap(410, 512, Bitmap.Config.ARGB_8888)
        try {
            val draft = repo.beginDraft(page.id)
            val saved = repo.saveEditorChange(draft, null, AdjustmentRow(UUID.randomUUID().toString(), page.id, Adjustment(contrast = 20).json()))
            val revB = repo.commitDraft(page.id, saved.token, saved.generation)
            val headB = repo.head(page.id)
            coordinator.loadThumbnail(page, headB)
            coordinator.awaitIdle()
            assertTrue(thumbStore.exists(page.id, revB.id))

            // Now late stale revision A attempts to write:
            val publishedStale = coordinator.persistIfCurrentHead(page.id, headA.revisionId, staleBitmap)
            assertFalse("Stale revision A must not publish over revision B", publishedStale)
            assertFalse(thumbStore.exists(page.id, headA.revisionId))
            assertTrue(thumbStore.exists(page.id, revB.id))
        } finally {
            staleBitmap.recycle()
        }

        // 3. Scenario C: Rapid consecutive commits coalesce so only latest revision survives on disk.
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

        // 4. Scenario B: Page deleted while a write is about to publish -> aborted, no orphan directory.
        val pageDel = importPage(doc.id, width = 400, height = 500, style = 1)
        val revDel = repo.head(pageDel.id).revisionId
        coordinator.awaitIdle()
        val gate = CompletableDeferred<Unit>()
        val bmpDel = Bitmap.createBitmap(400, 500, Bitmap.Config.ARGB_8888)
        try {
            repo.deletePages(doc.id, setOf(pageDel.id))
            coordinator.awaitIdle()
            val wroteDeleted = coordinator.persistIfCurrentHead(pageDel.id, revDel, bmpDel)
            assertFalse("Deleted page must not publish thumbnail", wroteDeleted)
            assertFalse(thumbStore.pageDir(pageDel.id).exists())
        } finally {
            bmpDel.recycle()
            gate.complete(Unit)
        }
    }

    @Test fun benchmark24PageDocumentColdWarmMemoryAndSinglePageEdit(): Unit = runBlocking {
        // Turn off proactive generation during seeding so Scenario A measures true cold load (no disk, no memory).
        repo.thumbnailLifecycle = null
        val pageCount = 24
        val doc = repo.createDocument("Benchmark-24p")
        val pages = (0 until pageCount).map { idx ->
            val p = importPage(doc.id, width = 1000, height = 1400, style = idx % 4)
            if (idx % 3 == 0) {
                // Add filter/adjustment edits to simulate real edited documents.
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
        assertEquals("Only the 1 modified page should invoke PageRenderer.render", 1, renderCount.get())
        assertEquals(pageCount - 1, events.count { it.third == ThumbnailLoadEvent.DISK_HIT })

        val summary = "pages=$pageCount coldMs=$coldMs coldRenders=$coldRenders " +
            "warmDiskMs=$warmMs warmRenders=$warmRenders warmDiskHits=$warmDiskHits " +
            "memMs=$memMs memHits=$memHits singleEditMs=$singleEditMs " +
            "diskFiles=${usage.fileCount} diskTotalBytes=${usage.totalBytes} diskAvgBytes=${usage.averageBytes}"
        Log.i("PersistentThumbnailBench", summary)
        println("PersistentThumbnailBench: $summary")
        Unit
    }
}
