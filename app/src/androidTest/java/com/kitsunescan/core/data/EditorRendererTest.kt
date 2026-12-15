package com.kitsunescan.core.data

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.engine.renderer.*
import com.kitsunescan.feature.importing.ImportCoordinator
import com.kitsunescan.feature.editor.CropRatio
import com.kitsunescan.feature.editor.GeometrySession
import com.kitsunescan.feature.editor.PreviewPixels
import com.kitsunescan.feature.editor.WorkspacePreviewCache
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class EditorRendererTest {
    private lateinit var db:ScanDatabase
    private lateinit var root:File
    private lateinit var store:AssetStore
    private lateinit var repo:DocumentRepository
    private lateinit var renderer:PageRenderer
    @Before fun setup() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        db=Room.inMemoryDatabaseBuilder(context,ScanDatabase::class.java).build()
        root=File(context.cacheDir,"renderer-"+UUID.randomUUID())
        store=AssetStore(db,root); repo=DocumentRepository(db); renderer=PageRenderer(store)
    }
    @After fun cleanup(){db.close();root.deleteRecursively()}

    @Test fun cacheEvictionPreservesBorrowedFramesAndDisposesOnlyUnpublishedWork() = runBlocking {
        val snapshot = repo.renderSnapshot(page().id)
        val cache = WorkspacePreviewCache(budget = 80L * 120 * 4)
        val key = PreviewPixels.of("first", snapshot, RenderSpec())
        suspend fun load(session: String) = cache.borrow(key.copy(session = session), { true }) {
            renderer.render(snapshot, RenderSpec())
        }
        val first = load("first")
        assertSame(first, load("first"))
        repeat(6) { load("visit-$it") }
        assertNotSame(first, load("first"))
        assertFalse(first.isRecycled)
        assertEquals(Color.RED, first.getPixel(10, 10))
        val borrowed = load("first")
        cache.onTrimMemory(80)
        assertNotSame(borrowed, load("first"))
        assertFalse(borrowed.isRecycled)
        cache.clear()
        var valid = true
        val unpublished = renderer.render(snapshot, RenderSpec())
        val failure = runCatching {
            cache.borrow(key, { valid }) {
                valid = false
                unpublished
            }
        }.exceptionOrNull()
        assertTrue(failure is kotlinx.coroutines.CancellationException)
        assertTrue(unpublished.isRecycled)
        assertNotSame(unpublished, load("first"))
    }

    private fun png(width:Int=80,height:Int=120,fill:Int?=null, format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG):ByteArray {
        val bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        for(y in 0 until height)for(x in 0 until width){
            bitmap.setPixel(x,y,fill?:if(x<width/2) {if(y<height/2)Color.RED else Color.BLUE}
                else {if(y<height/2)Color.GREEN else Color.YELLOW})
        }
        return ByteArrayOutputStream().use{bitmap.compress(format,100,it);bitmap.recycle();it.toByteArray()}
    }
    private suspend fun page():PageRow {
        val doc=repo.createDocument("editor")
        ImportCoordinator(db,store,repo).import(doc.id,"IMAGE"){ByteArrayInputStream(png())}
        return repo.observePages(doc.id).first().single()
    }
    @Test fun rotationAndCropKeepSourceAndUndo()=runBlocking {
        val page=page()
        val original=repo.renderSnapshot(page.id)
        val initial=repo.beginDraft(page.id)
        val rotated=repo.saveEditorChange(initial,GeometryEdits.rotateRight(original.geometry),null)
        val snap=repo.renderSnapshot(page.id,rotated.workingRevisionId)
        val image=renderer.render(snap,RenderSpec())
        assertEquals(120,image.width);assertEquals(80,image.height)
        assertEquals(Color.BLUE,image.getPixel(10,10))
        assertEquals(Color.RED,image.getPixel(110,10))
        image.recycle()
        val cropped=repo.saveEditorChange(rotated,GeometryEdits.crop(snap.geometry,0f,0f,.5f,1f),null)
        val crop=renderer.render(repo.renderSnapshot(page.id,cropped.workingRevisionId),RenderSpec())
        assertEquals(60,crop.width);assertEquals(Color.BLUE,crop.getPixel(10,10));crop.recycle()
        val undone=repo.selectDraftRevision(cropped,initial.baseRevisionId)
        assertEquals(original.revision.id,undone.workingRevisionId)
        assertEquals(original.revision,repo.current(page.id))
        assertArrayEquals(png(),store.openVerified(page.sourceAssetId).use{it.readBytes()})
    }

    @Test fun previewAndFullUseSameCoordinatesAndFilter()=runBlocking {
        val page=page()
        val draft=repo.beginDraft(page.id)
        val next=repo.saveEditorChange(draft,null,AdjustmentRow("gray",page.id,Adjustment(filter=PageFilter.GRAYSCALE).json()))
        val snap=repo.renderSnapshot(page.id,next.workingRevisionId)
        val full=renderer.render(snap,RenderSpec())
        val preview=renderer.render(snap,RenderSpec(maxEdge=60))
        assertEquals(40,preview.width);assertEquals(60,preview.height)
        assertEquals(full.getPixel(20,20),preview.getPixel(10,10))
        assertEquals(Color.red(full.getPixel(20,20)),Color.green(full.getPixel(20,20)))
        full.recycle();preview.recycle()
        repo.commitDraft(page.id,next.token,next.generation)
        assertEquals(next.workingRevisionId,repo.current(page.id).id)
    }

    @Test fun geometryCacheMatchesRenderedImageAndPdf() = runBlocking {
        val document = PdfDocument()
        val pdf = try {
            val sheet = document.startPage(PdfDocument.PageInfo.Builder(80, 120, 1).create())
            val paint = Paint()
            listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW).forEachIndexed { index, color ->
                paint.color = color
                val x = (index % 2) * 40f
                val y = (index / 2) * 60f
                sheet.canvas.drawRect(x, y, x + 40f, y + 60f, paint)
            }
            document.finishPage(sheet)
            ByteArrayOutputStream().use { document.writeTo(it); it.toByteArray() }
        } finally {
            document.close()
        }
        for ((type, bytes) in listOf("IMAGE" to png(), "IMAGE" to png(format = Bitmap.CompressFormat.JPEG), "PDF" to pdf)) {
            val doc = repo.createDocument("geometry-$type")
            ImportCoordinator(db, store, repo).import(doc.id, type, 300) { ByteArrayInputStream(bytes) }
            val source = repo.outputSnapshots(doc.id).single()
            val cache = renderer.renderSourcePreview(source, 2560)
            try {
                val session = GeometrySession(source.geometry, source.sourceWidth, source.sourceHeight, source.sourceGeometry)
                session.chooseRatio(CropRatio.FREE, session.preview().aspect)
                session.drag(0, .1f, .12f, session.preview().aspect)
                session.transform(GeometryEdits::rotateRight)
                session.transform { GeometryEdits.flip(it, true) }
                for (angle in listOf(-15f, -3.2f, 0f, 9.8f, 15f)) {
                    session.straighten(angle)
                    val viewport = session.preview()
                    val exact = renderer.render(source.copy(geometry = session.result()), RenderSpec())
                    val mapped = Bitmap.createBitmap(exact.width, exact.height, Bitmap.Config.ARGB_8888)
                    try {
                        val matrix = Matrix().apply {
                            setScale(1f / cache.width, 1f / cache.height)
                            postConcat(viewport.matrix)
                            postConcat(Quad(session.points).matrixTo(exact.width.toFloat(), exact.height.toFloat()))
                        }
                        Canvas(mapped).drawBitmap(cache, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
                        assertEquals(exact.width, mapped.width)
                        assertEquals(exact.height, mapped.height)
                        for (x in listOf(.15f, .85f)) for (y in listOf(.15f, .85f)) {
                            val col = (x * exact.width).toInt()
                            val row = (y * exact.height).toInt()
                            assertNotEquals(Color.WHITE, mapped.getPixel(col, row))
                            assertEquals("$type at $angle°", exact.getPixel(col, row), mapped.getPixel(col, row))
                        }
                    } finally {
                        exact.recycle()
                        mapped.recycle()
                    }
                }
                val draft = repo.beginDraft(source.page.id)
                val stored = repo.saveEditorChange(draft, session.result(), null)
                repo.commitDraft(source.page.id, stored.token, stored.generation)
                val reopenedRepository = DocumentRepository(db)
                val snapshot = reopenedRepository.renderSnapshot(source.page.id)
                val reopened = GeometrySession(snapshot.geometry, snapshot.sourceWidth, snapshot.sourceHeight, snapshot.sourceGeometry)
                assertEquals(snapshot.geometry, reopened.result())
                val originalCache = renderer.renderSourcePreview(snapshot, 2560)
                try {
                    assertEquals(cache.width, originalCache.width)
                    assertEquals(cache.height, originalCache.height)
                    assertTrue(cache.sameAs(originalCache))
                } finally { originalCache.recycle() }
                reopened.restoreOriginalRange(true)
                val full = reopened.result()
                assertEquals(source.sourceWidth.toLong() * source.sourceHeight, full.width.toLong() * full.height)
                if (type == "PDF") {
                    assertEquals(source.geometry.physicalHeightMm, full.physicalWidthMm)
                    assertEquals(source.geometry.physicalWidthMm, full.physicalHeightMm)
                }
                assertArrayEquals(bytes, store.openVerified(source.page.sourceAssetId).use { it.readBytes() })
            } finally {
                cache.recycle()
            }
        }
    }

    @Test fun repeatedPerspectivePreviewMappingMatchesEveryFormalPixel() = runBlocking {
        val doc = repo.createDocument("perspective-pixel-regression")
        ImportCoordinator(db, store, repo).import(doc.id, "IMAGE") { ByteArrayInputStream(png()) }
        val source = repo.outputSnapshots(doc.id).single()
        val cache = renderer.renderSourcePreview(source, 2560)
        try {
            var session = GeometrySession(source.geometry, source.sourceWidth, source.sourceHeight, source.sourceGeometry)
            session.togglePerspective()
            session.drag(0, .42f, .22f, session.preview().aspect)
            session.drag(1, .58f, .24f, session.preview().aspect)
            session.drag(2, .93f, .90f, session.preview().aspect)
            session.drag(3, .07f, .92f, session.preview().aspect)
            suspend fun compare() {
                val viewport = session.preview()
                assertTrue(session.perspective)
                val formal = session.result()
                val exact = renderer.render(source.copy(geometry = formal), RenderSpec())
                val mapped = Bitmap.createBitmap(exact.width, exact.height, Bitmap.Config.ARGB_8888)
                try {
                    val matrix = Matrix().apply {
                        setScale(1f / cache.width, 1f / cache.height)
                        postConcat(viewport.matrix)
                        postConcat(Quad(session.points).matrixTo(exact.width.toFloat(), exact.height.toFloat()))
                    }
                    Canvas(mapped).apply {
                        drawColor(Color.WHITE)
                        drawBitmap(cache, matrix, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
                    }
                    var roundingPixels = 0
                    for (y in 0 until exact.height) for (x in 0 until exact.width) {
                        val a = exact.getPixel(x, y); val b = mapped.getPixel(x, y)
                        // At a color boundary Skia can quantize the two equivalent float
                        // matrices to adjacent bilinear phases. All pixels are checked;
                        // allow only sparse, one-phase differences.
                        val difference = listOf(0, 8, 16, 24).maxOf { shift ->
                            kotlin.math.abs((a ushr shift and 255) - (b ushr shift and 255))
                        }
                        assertTrue("pixel ($x,$y), difference $difference", difference <= 16)
                        if (difference > 4) roundingPixels++
                    }
                    assertTrue("bilinear rounding pixels: $roundingPixels",
                        roundingPixels <= maxOf(2, exact.width * exact.height / 200))
                } finally { exact.recycle(); mapped.recycle() }
            }
            compare()
            session.transform(GeometryEdits::rotateRight)
            assertEquals(source.sourceHeight, session.preview().width)
            assertEquals(source.sourceWidth, session.preview().height)
            compare()
            session.transform { GeometryEdits.flip(it, true) }
            compare()
            session.undo()
            compare()
            session.redo()
            compare()
            val draft = repo.beginDraft(source.page.id)
            val stored = repo.saveEditorChange(draft, session.result(), null)
            repo.commitDraft(source.page.id, stored.token, stored.generation)
            val snapshot = DocumentRepository(db).renderSnapshot(source.page.id)
            session = GeometrySession(snapshot.geometry, snapshot.sourceWidth, snapshot.sourceHeight, snapshot.sourceGeometry)
            assertEquals(snapshot.geometry, session.result())
            compare()
            session.drag(0, .25f, .15f, session.preview().aspect)
            assertTrue(session.canApply)
            compare()
        } finally { cache.recycle() }
    }

    @Test fun maskRestoresBaselineBeforeAdjustment()=runBlocking {
        val page=page();val base=repo.renderSnapshot(page.id)
        val output=store.ingest("RESTORATION"){ByteArrayInputStream(png(fill=Color.WHITE))}
        repo.addRestoration(RestorationRow("restore",base.geometry.id,page.sourceAssetId,output.id,
            "mock","1","hash","{}","mock",80,120,true))
        repo.addMask(MaskRow("mask",base.geometry.id,"[[0,0,0.5,0.5]]"))
        repo.addAdjustment(AdjustmentRow("gray",page.id,Adjustment(filter=PageFilter.GRAYSCALE).json()))
        val draft=repo.beginDraft(page.id)
        val applied=repo.saveDraft(page.id,draft.token,draft.generation,base.geometry.id,"restore","mask","gray")
        val snap=repo.renderSnapshot(page.id,applied.workingRevisionId)
        val image=renderer.render(snap,RenderSpec())
        assertEquals(Color.rgb(76,76,76),image.getPixel(10,10))
        assertEquals(Color.WHITE,image.getPixel(70,10));image.recycle()
        val equivalent = GeometryEdits.rotateRight(GeometryEdits.rotateLeft(base.geometry))
        assertNotEquals(base.geometry.id, equivalent.id)
        val noisy = equivalent.copy(transformJson = Quad(listOf(0.0000001f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)).json())
        for (noOp in listOf(equivalent, noisy)) {
            assertEquals(applied, repo.saveEditorChange(applied, noOp, null))
            val preserved = repo.renderSnapshot(page.id, applied.workingRevisionId)
            assertEquals("restore", preserved.restoration?.id)
            assertEquals("mask", preserved.mask?.id)
            assertEquals("gray", preserved.adjustment?.id)
        }
        val changed=repo.saveEditorChange(applied,GeometryEdits.flip(base.geometry,true),null)
        val current=repo.renderSnapshot(page.id,changed.workingRevisionId)
        assertNull(current.restoration);assertNull(current.mask);assertNull(current.adjustment)
        val restored=repo.selectDraftRevision(changed,applied.workingRevisionId)
        val historical = repo.renderSnapshot(page.id,restored.workingRevisionId)
        assertEquals("restore", historical.restoration?.id)
        assertEquals("mask", historical.mask?.id)
        assertEquals("gray", historical.adjustment?.id)
        assertEquals(base.geometry.id, historical.geometry.id)
        val resized = repo.savePhysicalSize(restored, com.kitsunescan.engine.output.MmSize(100.0, 150.0))
        val sized = repo.renderSnapshot(page.id, resized.workingRevisionId)
        assertEquals(historical.restoration?.outputAssetId, sized.restoration?.outputAssetId)
        assertEquals(historical.mask?.regionsJson, sized.mask?.regionsJson)
        assertEquals(historical.adjustment, sized.adjustment)
    }

    @Test fun rgbBrushPreviewMatchesOutputAndMissingAssetsCannotFallBack() = runBlocking {
        val page = page()
        val snapshot = repo.renderSnapshot(page.id)
        val output = store.ingest("RESTORATION") { ByteArrayInputStream(png(fill = Color.GREEN)) }
        val rgb = store.ingest("RGB_REFERENCE") { ByteArrayInputStream(png(fill = Color.CYAN)) }
        val result = RestorationRow("rgb", snapshot.geometry.id, page.sourceAssetId, output.id,
            "model", "1", "hash", "{}", "CPU", 80, 120, true, rgbReferenceAssetId = rgb.id)
        val clip = MaskRect(0f, 0f, 1f, 1f)
        val strokes = listOf(
            BrushStroke(BrushTool.RESTORE, .15f, clip, listOf(listOf(BrushPoint(.25f, .25f)))),
            BrushStroke(BrushTool.ERASE, .1f, clip, listOf(listOf(BrushPoint(.6f, .25f))), EraseFill.OPAQUE_WHITE))
        val regions = "[[0.00000000001,0,0.5,0.5]]"
        val legacy = MaskRow("old", result.geometryId, regions)
        val mask = checkNotNull(BrushStrokes.mask(result.geometryId, strokes, regions))
        assertEquals(strokes, BrushStrokes.parse(mask.strokesJson))
        for (id in listOf(rgb.id, null)) {
            val input = snapshot.copy(restoration = result.copy(rgbReferenceAssetId = id), mask = legacy)
            assertTrue(renderer.hasReadableBrushReference(input))
            val preview = renderer.prepareBrushPreview(input, null)
            assertTrue(preview.canRestore && preview.canErase)
            val patch = renderer.brushPreviewPatch(preview, strokes, android.graphics.Rect(0, 0, 80, 120))
            val rendered = kotlinx.coroutines.withTimeout(10_000) { renderer.render(input.copy(mask = mask), RenderSpec()) }
            try {
                assertTrue(patch.sameAs(rendered))
                assertEquals(if (id == null) Color.RED else Color.CYAN, rendered.getPixel(20, 30))
                assertEquals(Color.RED, rendered.getPixel(8, 10))
                assertEquals(Color.WHITE, rendered.getPixel(48, 30))
                assertEquals(Color.GREEN, rendered.getPixel(71, 90))
            } finally { rendered.recycle(); patch.recycle(); preview.base.recycle() }
        }
        val draft = repo.beginDraft(page.id)
        val applied = repo.applyRestorationCandidate(draft, draft.workingRevisionId, result)
        val edited = repo.saveMaskChange(applied, mask, expectedRestorationId = result.id)
        val saved = repo.renderSnapshot(page.id, edited.workingRevisionId)
        store.discardBrushReference(rgb.id)
        assertTrue(renderer.hasReadableBrushReference(saved))
        store.verifiedFile(rgb.id).writeBytes(byteArrayOf(1, 2))
        assertFalse(renderer.hasReadableBrushReference(saved))
        assertTrue(runCatching { renderer.render(saved, RenderSpec()).recycle() }.isFailure)
    }

    @Test fun brushLayersUseBinaryAndRecordedWhiteAndSurvivePhysicalResize() = runBlocking {
        val page = page()
        val original = repo.renderSnapshot(page.id)
        val geometry = original.geometry
        val output = store.ingest("RESTORATION") { ByteArrayInputStream(png(fill = Color.GREEN)) }
        val area = geometry.width * geometry.height
        val packed = java.nio.ByteBuffer.allocate(12 + (area + 7) / 8)
            .putInt(0x4b425231).putInt(geometry.width).putInt(geometry.height)
        // The earliest columns of each row are black, the rest white.
        val pixels = ByteArray((area + 7) / 8)
        for (y in 0 until geometry.height) for (x in 0 until 40) {
            val index = y * geometry.width + x
            pixels[index / 8] = (pixels[index / 8].toInt() or (1 shl (index % 8))).toByte()
        }
        val reference = store.ingest("BINARY_REFERENCE") { ByteArrayInputStream(packed.put(pixels).array()) }
        val result = RestorationRow("brush-ai", geometry.id, page.sourceAssetId, output.id,
            "model", "1", "hash", "{}", "CPU", geometry.width, geometry.height, true, reference.id, 241)
        val draft = repo.beginDraft(page.id)
        val base = repo.applyRestorationCandidate(draft, draft.workingRevisionId, result)
        val rect = MaskRect(0f, 0f, .5f, .5f)
        val pageClip = MaskRect(0f, 0f, 1f, 1f)
        val restore = BrushStroke(BrushTool.RESTORE, .15f, pageClip,
            listOf(listOf(BrushPoint(.2f, .25f), BrushPoint(.8f, .25f))))
        val erase = BrushStroke(BrushTool.ERASE, .06f, pageClip, listOf(listOf(BrushPoint(.2f, .25f))))
        val strokes = listOf(restore, erase)
        val legacy = MaskRow("legacy", geometry.id, MaskRegions.toJson(listOf(rect)))
        val masked = repo.saveMaskChange(base, legacy, expectedRestorationId = result.id)
        val legacySnapshot = repo.renderSnapshot(page.id, masked.workingRevisionId)
        val preview = renderer.prepareBrushPreview(legacySnapshot, maxEdge = null)
        val patch = try {
            assertEquals(Color.RED, preview.base.getPixel(16, 30))
            assertEquals(Color.GREEN, preview.base.getPixel(51, 30))
            renderer.brushPreviewPatch(preview, strokes, android.graphics.Rect(0, 0, 80, 120))
        } finally { preview.base.recycle() }
        val mask = BrushStrokes.mask(geometry.id, strokes, legacy.regionsJson)
        val edited = repo.saveMaskChange(masked, mask, expectedRestorationId = result.id)
        val resized = repo.savePhysicalSize(edited, com.kitsunescan.engine.output.MmSize(100.0, 150.0))
        val snapshot = repo.renderSnapshot(page.id, resized.workingRevisionId)
        assertEquals(snapshot.geometry.id, snapshot.restoration?.geometryId)
        assertEquals(reference.id, snapshot.restoration?.binaryReferenceAssetId)
        assertEquals(241, snapshot.restoration?.whiteBackground)
        assertEquals(legacy.regionsJson, snapshot.mask?.regionsJson)
        assertEquals(strokes, BrushStrokes.parse(snapshot.mask?.strokesJson))
        val bitmap = renderer.render(snapshot, RenderSpec())
        try {
            assertTrue(patch.sameAs(bitmap))
            assertEquals(Color.rgb(241, 241, 241), bitmap.getPixel(16, 30))
            assertEquals(Color.BLACK, bitmap.getPixel(25, 30))
            assertEquals(Color.WHITE, bitmap.getPixel(51, 30))
            assertEquals(Color.RED, bitmap.getPixel(10, 10))
            assertEquals(Color.GREEN, bitmap.getPixel(60, 80))
            val png = File(root, "legacy-with-strokes.png")
            com.kitsunescan.engine.output.ImageExporter(renderer).write(listOf(snapshot), png)
            val exported = checkNotNull(android.graphics.BitmapFactory.decodeFile(png.path))
            try { assertTrue(exported.sameAs(bitmap)) } finally { exported.recycle() }
        } finally {
            patch.recycle()
            bitmap.recycle()
        }
        val restored = repo.selectDraftRevision(resized, masked.workingRevisionId)
        val historical = repo.renderSnapshot(page.id, restored.workingRevisionId)
        assertEquals(legacy, historical.mask)
        val thumbnail = renderer.render(historical, RenderSpec(maxEdge = 60))
        try {
            assertEquals(Color.RED, thumbnail.getPixel(8, 15))
            assertEquals(Color.GREEN, thumbnail.getPixel(30, 40))
        } finally { thumbnail.recycle() }
        store.discardBrushReference(reference.id)
        assertEquals(reference.id, db.assets().get(reference.id)?.id)
        val orphan = store.ingest("BINARY_REFERENCE") { ByteArrayInputStream(packed.array()) }
        store.recover()
        assertNull(db.assets().get(orphan.id))
        assertEquals(reference.id, db.assets().get(reference.id)?.id)
    }

    @Test fun perspectiveRejectsCrossedCornersAndFullSizeDoesNotSilentlyDownscale() {
        try { Quad(listOf(0f,0f,1f,1f,1f,0f,0f,1f));fail("invalid quad") } catch(_:IllegalArgumentException){}
        try { RenderSpec(maxPixels=100).size(100,100);fail("budget exceeded") } catch(_:IllegalArgumentException){}
        assertEquals(50 to 100,RenderSpec(maxEdge=100).size(100,200))
    }

    @Test fun savedDraftRecoveredAndDiscardDoesNotModifyHead()=runBlocking {
        val page=page();val initial=repo.current(page.id)
        val draft=repo.beginDraft(page.id)
        val changed=repo.saveEditorChange(draft,null,AdjustmentRow("bright",page.id,Adjustment(brightness=20).json()))
        val reopened=DocumentRepository(db)
        assertEquals(changed,reopened.beginDraft(page.id))
        reopened.discardDraft(page.id,changed.token,changed.generation)
        assertEquals(initial,reopened.current(page.id))
    }

    @Test fun cropRatioRemainsLockedWhenDraggingEveryCorner() {
        val imageAspect=.75f
        for(ratio in listOf(1f,3f/4,4f/3,9f/16,16f/9,1f/kotlin.math.sqrt(2f))) {
            val original=CropFrame.centered(imageAspect,ratio)
            for(corner in 0..3) {
                val result=original.drag(corner,.33f,.66f,imageAspect,ratio)
                assertEquals(ratio,(result.right-result.left)*imageAspect/(result.bottom-result.top),.0001f)
                assertTrue(result.points().all{it>=-.00001f && it<=1.00001f})
            }
        }
    }

    @Test fun noOpGeometryKeepsRevisionIdentity() {
        val row=GeometryRow("g","p",200,400,"{\"type\":\"identity\"}")
        assertEquals(row,GeometryEdits.crop(row,0f,0f,1f,1f))
        assertEquals(row,GeometryEdits.perspective(row,Quad.IDENTITY.points))
        assertEquals(row,GeometryEdits.straighten(row,0f))
    }

    @Test fun physicalSizeFollowsRotationAndCropButPerspectiveInvalidates() {
        val row=GeometryRow("g","p",200,400,"{\"type\":\"identity\"}",100.0,200.0,"PDF")
        val rotated=GeometryEdits.rotateRight(row)
        assertEquals(200.0,rotated.physicalWidthMm!!,0.01)
        val cropped=GeometryEdits.crop(rotated,0f,0f,.5f,1f)
        assertEquals(100.0,cropped.physicalWidthMm!!,0.01)
        val perspective=GeometryEdits.perspective(row,listOf(.1f,.1f,.9f,0f,1f,1f,0f,.9f))
        assertNull(perspective.physicalWidthMm)
    }
}
