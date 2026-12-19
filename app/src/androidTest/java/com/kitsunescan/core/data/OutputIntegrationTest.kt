package com.kitsunescan.core.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.engine.output.*
import com.kitsunescan.engine.renderer.*
import com.kitsunescan.feature.importing.ImportCoordinator
import com.kitsunescan.feature.editor.CropRatio
import com.kitsunescan.feature.editor.GeometrySession
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.*
import java.util.UUID
import java.util.zip.ZipFile
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class OutputIntegrationTest {
    private lateinit var db:ScanDatabase
    private lateinit var root:File
    private lateinit var store:AssetStore
    private lateinit var repo:DocumentRepository
    private lateinit var renderer:PageRenderer
    private fun png(color:Int=Color.RED):ByteArray{
        val bmp=Bitmap.createBitmap(200,300,Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        return ByteArrayOutputStream().use{bmp.compress(Bitmap.CompressFormat.PNG,100,it);bmp.recycle();it.toByteArray()}
    }
    @Before fun setup(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        db=Room.inMemoryDatabaseBuilder(context,ScanDatabase::class.java).build()
        root=File(context.cacheDir,"output-"+UUID.randomUUID()).apply{mkdirs()}
        store=AssetStore(db,root);repo=DocumentRepository(db){MmSize(100.0,150.0)};renderer=PageRenderer(store)
    }
    @After fun cleanup(){db.close();root.deleteRecursively()}
    private suspend fun doc():DocumentRow{
        val doc=repo.createDocument("print")
        repeat(2){ImportCoordinator(db,store,repo).import(doc.id,"IMAGE"){ByteArrayInputStream(png())}}
        return doc
    }
    @Test fun physicalMetadataPreservesRestorationAndMaskAndIsUndoable()=runBlocking{
        val doc=doc();val page=repo.observePages(doc.id).first().first()
        val initial=repo.renderSnapshot(page.id)
        assertEquals("USER_DEFAULT",initial.geometry.physicalSource)
        val out=store.ingest("RESTORATION"){ByteArrayInputStream(png(Color.WHITE))}
        repo.addRestoration(RestorationRow("restoration",initial.geometry.id,page.sourceAssetId,out.id,"test","1","hash","{}","CPU",200,300,true))
        repo.addMask(MaskRow("mask",initial.geometry.id,"[[0,0,0.5,0.5]]"))
        val draft=repo.beginDraft(page.id)
        val edited=repo.saveDraft(page.id,draft.token,draft.generation,initial.geometry.id,"restoration","mask")
        val next=repo.savePhysicalSize(edited,MmSize(200.0,300.0))
        val snap=repo.renderSnapshot(page.id,next.workingRevisionId)
        assertEquals(200.0,snap.geometry.physicalWidthMm!!,.0001)
        assertEquals(out.id,snap.restoration?.outputAssetId)
        assertEquals(initial.geometry.transformJson,snap.geometry.transformJson)
        assertEquals(snap.geometry.id,snap.mask?.geometryId)
        assertEquals(100.0,repo.renderSnapshot(page.id).geometry.physicalWidthMm!!,.0001)
        val undo=repo.selectDraftRevision(next,edited.workingRevisionId)
        assertEquals(100.0,repo.renderSnapshot(page.id,undo.workingRevisionId).geometry.physicalWidthMm!!,.0001)
    }
    @Test fun batchSizeRejectsActiveDraftAndDoesNotPartiallyCommit()=runBlocking{
        val doc=doc();val snaps=repo.outputSnapshots(doc.id)
        val expected=snaps.associate{it.page.id to it.revision.id}
        val draft=repo.beginDraft(snaps[1].page.id)
        try{repo.setPhysicalSizes(doc.id,expected,MmSize(200.0,300.0),false);fail("Expected conflict")}
        catch(_:EditConflictException){}
        assertEquals(100.0,repo.outputSnapshots(doc.id).first().geometry.physicalWidthMm!!,.001)
        repo.discardDraft(draft.pageId,draft.token,draft.generation)
        repo.setPhysicalSizes(doc.id,expected,MmSize(200.0,300.0),false)
        assertTrue(repo.outputSnapshots(doc.id).all{it.geometry.physicalWidthMm==200.0})
    }
    @Test fun pdfImportDpiRemainsSourceResolutionAfterCrop()=runBlocking{
        val pdf=android.graphics.pdf.PdfDocument()
        val bytes=try{
            val page=pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(72,144,1).create())
            page.canvas.drawColor(Color.RED);pdf.finishPage(page)
            ByteArrayOutputStream().use{pdf.writeTo(it);it.toByteArray()}
        }finally{pdf.close()}
        val doc=repo.createDocument("pdf")
        ImportCoordinator(db,store,repo).import(doc.id,"PDF",300){ByteArrayInputStream(bytes)}
        val snap=repo.outputSnapshots(doc.id).single()
        val draft=repo.beginDraft(snap.page.id)
        val changed=repo.saveEditorChange(draft,GeometryEdits.crop(snap.geometry,0f,0f,.5f,1f),null)
        val cropped=repo.renderSnapshot(snap.page.id,changed.workingRevisionId)
        assertEquals(300,cropped.sourceWidth);assertEquals(600,cropped.sourceHeight)
        val bmp=renderer.render(cropped,RenderSpec())
        try{assertEquals(150,bmp.width);assertEquals(600,bmp.height);assertTrue(Color.green(bmp.getPixel(50,50))<50)}
        finally{bmp.recycle()}
    }
    @Test fun reopenedCropExpansionKeepsOriginalSizePlacementAndExportPixels() = runBlocking {
        val doc = doc()
        val initial = repo.outputSnapshots(doc.id).first()
        val session = GeometrySession(initial.geometry, initial.sourceWidth, initial.sourceHeight, initial.sourceGeometry)
        session.chooseRatio(CropRatio.FREE, session.preview().aspect)
        session.drag(0, .25f, .2f, session.preview().aspect)
        val draft = repo.beginDraft(initial.page.id)
        val first = repo.saveEditorChange(draft, session.result(), null)
        repo.commitDraft(initial.page.id, first.token, first.generation)
        val saved = repo.renderSnapshot(initial.page.id)
        val reopened = GeometrySession(saved.geometry, saved.sourceWidth, saved.sourceHeight, saved.sourceGeometry)
        reopened.chooseRatio(CropRatio.FREE, reopened.preview().aspect)
        reopened.drag(0, .1f, .1f, reopened.preview().aspect)
        val second = repo.saveEditorChange(repo.beginDraft(initial.page.id), reopened.result(), null)
        repo.commitDraft(initial.page.id, second.token, second.generation)
        val expanded = repo.renderSnapshot(initial.page.id)
        assertEquals(180, expanded.geometry.width)
        assertEquals(270, expanded.geometry.height)
        assertEquals(90.0, expanded.geometry.physicalWidthMm!!, .0001)
        assertEquals(135.0, expanded.geometry.physicalHeightMm!!, .0001)
        val rules = LayoutRules(mode = PrintMode.ORIGINAL_SIZE)
        val placement = OutputPage(expanded, rules).placement()
        assertEquals(90.0, placement.image.right - placement.image.left, .0001)
        assertEquals(135.0, placement.image.bottom - placement.image.top, .0001)
        // The existing export contract is PNG for one page and ZIP for multiple pages.
        val pngFile = File(root, "expanded.png")
        ImageExporter(renderer).write(listOf(expanded), pngFile)
        val bitmap = checkNotNull(BitmapFactory.decodeFile(pngFile.absolutePath))
        try {
            assertEquals(180, bitmap.width)
            assertEquals(270, bitmap.height)
            assertEquals(Color.RED, bitmap.getPixel(20, 20))
        } finally { bitmap.recycle() }
        val restored = GeometrySession(expanded.geometry, expanded.sourceWidth, expanded.sourceHeight, expanded.sourceGeometry)
        restored.restoreOriginalRange()
        assertEquals(200, restored.result().width)
        assertEquals(300, restored.result().height)
        assertEquals(100.0, restored.result().physicalWidthMm!!, .0001)
        assertEquals(150.0, restored.result().physicalHeightMm!!, .0001)
    }
    @Test fun pdfPagesKeepPhysicalPlacementAndSelectedOrder()=runBlocking{
        val doc=doc();val snapshots=repo.outputSnapshots(doc.id)
        val selected=repo.outputSnapshots(doc.id,setOf(snapshots[1].page.id))
        assertEquals(snapshots[1].page.id,selected.single().page.id)
        val rules=LayoutRules(mode=PrintMode.ORIGINAL_SIZE)
        val file=File(root,"pages.pdf")
        NativePdfExporter(renderer).write(snapshots.map{OutputPage(it,rules)},file)
        val fd=ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY)
        PdfRenderer(fd).use{pdf->
            assertEquals(2,pdf.pageCount)
            pdf.openPage(0).use{page->
                assertEquals(PrintLayout.points(210.0).roundToInt(),page.width)
                assertEquals(PrintLayout.points(297.0).roundToInt(),page.height)
                val bmp=Bitmap.createBitmap(page.width,page.height,Bitmap.Config.ARGB_8888)
                try{
                    bmp.eraseColor(Color.WHITE);page.render(bmp,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    assertTrue(Color.red(bmp.getPixel(page.width/2,page.height/2))>200)
                    assertTrue(Color.green(bmp.getPixel(page.width/2,page.height/2))<50)
                    assertTrue(Color.green(bmp.getPixel(10,10))>240)
                    val p=OutputPage(snapshots[0],rules).placement()
                    val start=PrintLayout.points(p.image.left).roundToInt()
                    val end=PrintLayout.points(p.image.right).roundToInt()
                    assertTrue(Color.green(bmp.getPixel(start+2,page.height/2))<50)
                    assertTrue(Color.green(bmp.getPixel(end+2,page.height/2))>240)
                }finally{bmp.recycle()}
            }
        }
    }
    @Test fun pngZipPreservesOriginalOutputPixels()=runBlocking{
        val doc=doc();val snaps=repo.outputSnapshots(doc.id)
        val file=File(root,"pages.zip")
        ImageExporter(renderer).write(snaps,file)
        ZipFile(file).use{zip->
            assertEquals(2,zip.size())
            val bmp=zip.getInputStream(zip.getEntry("page-0001.png")).use{BitmapFactory.decodeStream(it)}
            try{assertEquals(200,bmp.width);assertEquals(300,bmp.height);assertEquals(Color.RED,bmp.getPixel(50,50))}
            finally{bmp.recycle()}
        }
    }
    @Test fun calibrationPdfHasSelectedPaperAndOnePage()=runBlocking{
        val file=File(root,"calibration.pdf")
        NativePdfExporter(renderer).calibration(LayoutRules(paper=Paper.A4.mm.landscape()),file)
        PdfRenderer(ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY)).use{pdf->
            assertEquals(1,pdf.pageCount)
            pdf.openPage(0).use{page->assertEquals(PrintLayout.points(297.0).roundToInt(),page.width)}
        }
    }
    @Test fun calibrationPdfUsesRecoveredMarginsAndHonorsPrinterLimits() = runBlocking {
        val exporter = NativePdfExporter(renderer)
        val preset = LayoutRules(margins = Margins(50.0, 50.0, 50.0, 50.0))
        val mm = checkNotNull(CalibrationLayout(preset).recoveryMarginMm)
        val recovered = preset.copy(margins = CalibrationLayout.uniform(mm))
        val file = File(root, "recovered.pdf")
        suspend fun expectBlocked(rules: LayoutRules, system: Margins = Margins()) {
            try {
                exporter.calibration(rules, file, system)
                fail("Calibration should not fit")
            } catch (_: IllegalArgumentException) {
                assertFalse(file.exists())
            }
        }
        expectBlocked(preset)
        expectBlocked(recovered.copy(paper = Paper.A6.mm))
        expectBlocked(recovered, Margins(left = 90.01))
        exporter.calibration(recovered, file, Margins(left = 90.0))
        PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
            assertEquals(1, pdf.pageCount)
            pdf.openPage(0).use { page ->
                assertEquals(PrintLayout.points(210.0).roundToInt(), page.width)
                assertEquals(PrintLayout.points(297.0).roundToInt(), page.height)
            }
        }
    }

    @Test fun calibrationOptionalMarginsAndRelativeError(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val prefs=OutputPreferences(context)
        val time=System.currentTimeMillis()
        val record=CalibrationRecord("ci-"+UUID.randomUUID(),Paper.A4.mm,PrintMode.ORIGINAL_SIZE,98.5,101.0,time,
            left=null,right=0.0,top=4.5,bottom=null)
        try{
            prefs.saveCalibration(record)
            assertEquals(record,OutputPreferences(context).calibrations().single{it.recordedAt==time})
            assertEquals(-1.5,relativeCalibrationError(record.horizontal100),.00001)
            assertEquals(1.0,relativeCalibrationError(record.vertical100),.00001)
            for(invalid in listOf(0.0,-1.0,Double.NaN,Double.POSITIVE_INFINITY)){
                try{prefs.saveCalibration(record.copy(horizontal100=invalid));fail("Invalid measurement accepted")}
                catch(_:IllegalArgumentException){}
            }
            try{prefs.saveCalibration(record.copy(left=-1.0));fail("Negative margin accepted")}
            catch(_:IllegalArgumentException){}
        }finally{
            context.getSharedPreferences("output_settings_v1",android.content.Context.MODE_PRIVATE)
                .edit().remove("calibration:"+time).commit()
        }
    }
    @Test fun presetsRoundTripAndCalibrationStoredLocally(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val prefs=OutputPreferences(context);val key="ci-"+UUID.randomUUID()
        val rules=LayoutRules(paper=Paper.JIS_B5.mm,mode=PrintMode.CUSTOM_SIZE,custom=MmSize(50.0,75.0),
            margins=Margins(3.0,4.0,5.0,6.0),basis=CustomBasis.LONG_EDGE,length=140.0,
            perSheet=PagesPerSheet.FOUR,order=SheetOrder.COLUMNS,gutter=8.0,dividers=true)
        assertEquals(rules,OutputPreferences.decode(OutputPreferences.encode(rules)))
        // Legacy preset JSON without basis/N-up keys must fall back to explicit BOTH and ONE.
        val legacy=org.json.JSONObject().put("w",210.0).put("h",297.0).put("mode","CUSTOM_SIZE")
            .put("cw",80.0).put("ch",120.0).put("l",5.0).put("t",5.0).put("r",5.0).put("b",5.0)
            .put("aspect",true).put("x",0.5).put("y",0.5).toString()
        val decoded=OutputPreferences.decode(legacy)
        assertEquals(CustomBasis.BOTH,decoded.basis)
        assertEquals(PagesPerSheet.ONE,decoded.perSheet)
        assertEquals(MmSize(80.0,120.0),decoded.custom)
        val prior=prefs.defaultPreset()
        try{
            prefs.savePreset(key,rules);prefs.setDefaultPreset(key)
            assertEquals(rules,prefs.presets().first{it.name==key}.rules)
            assertEquals(key,prefs.defaultPreset())
            prefs.deletePreset(key);assertNull(prefs.defaultPreset())
        }finally{prefs.deletePreset(key);prefs.setDefaultPreset(prior)}
    }
    @Test fun nUpPdfPacksSheetsRespectsOrderAndDividers()=runBlocking{
        val doc=repo.createDocument("nup")
        val colors=listOf(Color.RED,Color.GREEN,Color.BLUE,Color.YELLOW,Color.CYAN)
        colors.forEach{c->ImportCoordinator(db,store,repo).import(doc.id,"IMAGE"){ByteArrayInputStream(png(c))}}
        val snapshots=repo.outputSnapshots(doc.id)
        val rules=LayoutRules(paper=Paper.A4.mm,perSheet=PagesPerSheet.FOUR,order=SheetOrder.COLUMNS,gutter=10.0,dividers=true)
        val pages=snapshots.map{OutputPage(it,rules)}
        val file=File(root,"nup4.pdf")
        NativePdfExporter(renderer).write(pages,file)
        val grid=SheetLayout.grid(rules)
        PdfRenderer(ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY)).use{pdf->
            assertEquals(2,pdf.pageCount)
            pdf.openPage(0).use{page->
                val bmp=Bitmap.createBitmap(page.width,page.height,Bitmap.Config.ARGB_8888)
                try{
                    bmp.eraseColor(Color.WHITE);page.render(bmp,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    // COLUMNS order: page 0 top-left (RED), page 1 bottom-left (GREEN), page 2 top-right (BLUE), page 3 bottom-right (YELLOW).
                    fun sample(slot:Int):Int{
                        val c=grid.cell(slot,SheetOrder.COLUMNS)
                        return bmp.getPixel(PrintLayout.points((c.left+c.right)/2).roundToInt(),
                            PrintLayout.points((c.top+c.bottom)/2).roundToInt())
                    }
                    assertTrue(Color.red(sample(0))>200&&Color.green(sample(0))<50)
                    assertTrue(Color.green(sample(1))>200&&Color.red(sample(1))<50)
                    assertTrue(Color.blue(sample(2))>200&&Color.red(sample(2))<50)
                    assertTrue(Color.red(sample(3))>200&&Color.green(sample(3))>200&&Color.blue(sample(3))<50)
                    // Cut line in the middle of the vertical gutter should not be pure white.
                    val v=grid.dividers.first{it.left==it.right}
                    val linePx=bmp.getPixel(PrintLayout.points(v.left).roundToInt(),page.height/2)
                    assertTrue(Color.red(linePx)<240)
                }finally{bmp.recycle()}
            }
            pdf.openPage(1).use{page->
                val bmp=Bitmap.createBitmap(page.width,page.height,Bitmap.Config.ARGB_8888)
                try{
                    bmp.eraseColor(Color.WHITE);page.render(bmp,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val first=grid.cell(0,SheetOrder.COLUMNS);val empty=grid.cell(1,SheetOrder.COLUMNS)
                    val px0=bmp.getPixel(PrintLayout.points((first.left+first.right)/2).roundToInt(),PrintLayout.points((first.top+first.bottom)/2).roundToInt())
                    val px1=bmp.getPixel(PrintLayout.points((empty.left+empty.right)/2).roundToInt(),PrintLayout.points((empty.top+empty.bottom)/2).roundToInt())
                    assertTrue(Color.green(px0)>200&&Color.blue(px0)>200&&Color.red(px0)<50)
                    assertTrue(Color.red(px1)>245&&Color.green(px1)>245&&Color.blue(px1)>245)
                }finally{bmp.recycle()}
            }
        }
    }
    @Test fun trustedOriginalSizeCorrectsSmallRatioDriftInPdf()=runBlocking{
        val doc=doc();val page=repo.observePages(doc.id).first().first()
        val inherited=repo.renderSnapshot(page.id)
        val rules=LayoutRules(paper=Paper.A4.mm,mode=PrintMode.ORIGINAL_SIZE)
        // Confirm 102×150 mm for a 200×300 px page (+2.0% ratio drift).
        val draft=repo.beginDraft(page.id)
        val next=repo.savePhysicalSize(draft,MmSize(102.0,150.0))
        repo.commitDraft(page.id,next.token,next.generation)
        val confirmed=repo.renderSnapshot(page.id)
        assertEquals("USER_CONFIRMED",confirmed.geometry.physicalSource)
        val placement=OutputPage(confirmed,rules).placement()
        assertEquals(102.0,placement.image.width,1e-6)
        assertEquals(150.0,placement.image.height,1e-6)
        assertEquals(0.02,checkNotNull(placement.correction),1e-6)
        // An unconfirmed USER_DEFAULT with the same drift must still be rejected.
        val drifted=inherited.copy(geometry=inherited.geometry.copy(physicalWidthMm=102.0,physicalHeightMm=150.0))
        try{OutputPage(drifted,rules).placement();fail("Expected ASPECT_MISMATCH")}
        catch(e:LayoutException){assertEquals(LayoutProblem.ASPECT_MISMATCH,e.problem)}
    }
}
