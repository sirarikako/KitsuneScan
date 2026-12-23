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
    @Test fun confirmingSameDefaultPromotesTrustOnceAndPreservesAspect()=runBlocking{
        val size=MmSize(102.0,150.0)
        val documents=DocumentRepository(db){size}
        val doc=documents.createDocument("original")
        ImportCoordinator(db,store,documents).import(doc.id,"IMAGE"){ByteArrayInputStream(png())}
        val before=documents.outputSnapshots(doc.id).single()
        val rules=LayoutRules(paper=size,mode=PrintMode.ORIGINAL_SIZE)
        assertEquals("USER_DEFAULT",before.geometry.physicalSource)
        assertEquals(100.0,OutputPage(before,rules).placement().image.width,1e-8)
        documents.setPhysicalSizes(doc.id,mapOf(before.page.id to before.revision.id),size,false)
        val after=documents.outputSnapshots(doc.id).single()
        assertEquals("USER_CONFIRMED",after.geometry.physicalSource)
        documents.setPhysicalSizes(doc.id,mapOf(after.page.id to after.revision.id),size,false)
        assertEquals(after.revision.id,documents.outputSnapshots(doc.id).single().revision.id)
        val page=OutputPage(after,rules)
        val system=Margins(3.0,5.0,7.0,2.0)
        assertEquals(.02,page.placement(system).originalDeviation!!,1e-9)
        val file=File(root,"original.pdf")
        NativePdfExporter(renderer).write(listOf(page),file,system)
        assertPdfMediaBoxMm(file,size.width,size.height)
        PdfRenderer(ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
            pdf.openPage(0).use { sheet ->
                val bitmap=Bitmap.createBitmap(sheet.width,sheet.height,Bitmap.Config.ARGB_8888)
                try {
                    sheet.render(bitmap,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    assertEquals(Color.RED,bitmap.getPixel(bitmap.width/2,2))
                    assertEquals(Color.RED,bitmap.getPixel(bitmap.width/2,bitmap.height-3))
                }finally{bitmap.recycle()}
            }
        }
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
    @Test fun mixedAutoPagesAreUprightInFilesAndClockwiseOnFixedPaper()=runBlocking{
        val doc=repo.createDocument("mixed")
        val importer=ImportCoordinator(db,store,repo)
        importer.import(doc.id,"IMAGE"){ByteArrayInputStream(png())}
        val wide=Bitmap.createBitmap(300,200,Bitmap.Config.ARGB_8888)
        wide.eraseColor(Color.BLUE)
        android.graphics.Canvas(wide).drawRect(0f,0f,150f,200f,android.graphics.Paint().apply{color=Color.RED})
        val bytes=ByteArrayOutputStream().use{wide.compress(Bitmap.CompressFormat.PNG,100,it);it.toByteArray()}
        wide.recycle()
        importer.import(doc.id,"IMAGE"){ByteArrayInputStream(bytes)}
        val pages=repo.outputSnapshots(doc.id).map{OutputPage(it,LayoutRules(autoOrientation=true))}
        val exporter=NativePdfExporter(renderer)
        for(print in listOf(false,true)){
            val file=File(root,"mixed-$print.pdf")
            exporter.writeTracked(pages,file,forPrint=print)
            PdfRenderer(ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY)).use{pdf->
                assertEquals(2,pdf.pageCount)
                pdf.openPage(0).use{assertTrue(it.width<it.height)}
                pdf.openPage(1).use{sheet->
                    assertEquals(print,sheet.width<sheet.height)
                    val w=sheet.width
                    val h=sheet.height
                    val bmp=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
                    try{
                        sheet.render(bmp,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        assertEquals(Color.RED,bmp.getPixel(if(print)w/2 else w/4,if(print)h/4 else h/2))
                        assertEquals(Color.BLUE,bmp.getPixel(if(print)w/2 else 3*w/4,if(print)3*h/4 else h/2))
                    }finally{bmp.recycle()}
                }
            }
        }
    }

    @Test fun pdfPagesKeepPhysicalPlacementAndSelectedOrder()=runBlocking{
        val doc=doc();val snapshots=repo.outputSnapshots(doc.id)
        val selected=repo.outputSnapshots(doc.id,setOf(snapshots[1].page.id))
        assertEquals(snapshots[1].page.id,selected.single().page.id)
        val rules=LayoutRules(mode=PrintMode.ORIGINAL_SIZE)
        val file=File(root,"pages.pdf")
        NativePdfExporter(renderer).write(snapshots.map{OutputPage(it,rules)},file)
        assertPdfMediaBoxMm(file,210.0,297.0)
        val fd=ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY)
        PdfRenderer(fd).use{pdf->
            assertEquals(2,pdf.pageCount)
            pdf.openPage(0).use{page->
                assertTrue(kotlin.math.abs(page.width-PrintLayout.points(210.0))<=1.0)
                assertTrue(kotlin.math.abs(page.height-PrintLayout.points(297.0))<=1.0)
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
        val auto=rules.copy(autoOrientation=true)
        assertEquals(auto,OutputPreferences.decode(OutputPreferences.encode(auto)))
        assertEquals(rules,OutputPreferences.decode(OutputPreferences.encode(rules)))
        // Legacy preset JSON without basis/N-up keys must fall back to explicit BOTH and ONE.
        val legacy=org.json.JSONObject().put("w",210.0).put("h",297.0).put("mode","CUSTOM_SIZE")
            .put("cw",80.0).put("ch",120.0).put("l",5.0).put("t",5.0).put("r",5.0).put("b",5.0)
            .put("aspect",true).put("x",0.5).put("y",0.5).toString()
        val decoded=OutputPreferences.decode(legacy)
        assertFalse(decoded.autoOrientation)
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
    @Test fun oneUpPreservesAspectAcrossSizeSources()=runBlocking{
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
        assertEquals(100.0,placement.image.width,1e-6)
        assertEquals(150.0,placement.image.height,1e-6)
        assertEquals(0.02,checkNotNull(placement.originalDeviation),1e-6)
        // Inherited sizes use the same proportional placement.
        val drifted=inherited.copy(geometry=inherited.geometry.copy(physicalWidthMm=102.0,physicalHeightMm=150.0))
        assertEquals(placement,OutputPage(drifted,rules).placement())
    }

    private fun solidPng(w:Int,h:Int,color:Int,markerColor:Int=color):ByteArray{
        val bmp=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        if(markerColor!=color){
            val p=android.graphics.Paint().apply{this.color=markerColor}
            android.graphics.Canvas(bmp).drawRect(0f,0f,w.toFloat(),(h/8).coerceAtLeast(8).toFloat(),p)
        }
        return ByteArrayOutputStream().use{bmp.compress(Bitmap.CompressFormat.PNG,100,it);bmp.recycle();it.toByteArray()}
    }

    @Test fun streamingPdfExports27HighResPagesAcross1Up2UpAnd4UpAndLogsMetrics()=runBlocking{
        val doc=repo.createDocument("batch-27")
        val colors=(0 until 27).map{i->Color.rgb((i*37+30)%220,(i*71+50)%220,(i*113+70)%220)}
        colors.forEach{c->
            ImportCoordinator(db,store,repo).import(doc.id,"IMAGE"){ByteArrayInputStream(solidPng(3000,4000,c))}
        }
        val snapshots=repo.outputSnapshots(doc.id)
        assertEquals(27,snapshots.size)
        // 324 MP total exceeds the old 120 MP cap.
        assertEquals(324_000_000L,snapshots.sumOf{it.geometry.width.toLong()*it.geometry.height})

        val configs=listOf(
            Triple("1up",LayoutRules(paper=Paper.A4.mm,mode=PrintMode.FIT,perSheet=PagesPerSheet.ONE),27),
            Triple("2up",LayoutRules(paper=Paper.A4.mm.landscape(),mode=PrintMode.FIT,perSheet=PagesPerSheet.TWO,dividers=true),14),
            Triple("4up",LayoutRules(paper=Paper.A4.mm,mode=PrintMode.FIT,perSheet=PagesPerSheet.FOUR,order=SheetOrder.ROWS,dividers=true),7)
        )
        val exporter=NativePdfExporter(renderer)
        val runtime=Runtime.getRuntime()
        for((label,rules,expectedSheets) in configs){
            val file=File(root,"batch27-$label.pdf")
            var lastProgress=0
            val startNs=System.nanoTime()
            var peakHeap=0L
            var peakNative=0L
            exporter.write(snapshots.map{OutputPage(it,rules)},file){done,total->
                assertEquals(27,total)
                assertTrue(done>lastProgress)
                lastProgress=done
                peakHeap=maxOf(peakHeap,runtime.totalMemory()-runtime.freeMemory())
                peakNative=maxOf(peakNative,android.os.Debug.getNativeHeapAllocatedSize())
            }
            val elapsedMs=(System.nanoTime()-startNs)/1_000_000L
            assertEquals(27,lastProgress)
            assertFalse(root.listFiles().orEmpty().any{it.name.endsWith(".tmp")})
            assertPdfMediaBoxMm(file,rules.paper.width,rules.paper.height)
            android.util.Log.i("KitsunePdfBench","27x3000x4000 $label sheets=$expectedSheets sizeBytes=${file.length()} elapsedMs=$elapsedMs peakHeapMB=${peakHeap/(1024*1024)} peakNativeMB=${peakNative/(1024*1024)}")
            val grid=SheetLayout.grid(rules)
            val fd=ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY)
            PdfRenderer(fd).use{pdf->
                assertEquals(expectedSheets,pdf.pageCount)
                for(s in 0 until expectedSheets){
                    pdf.openPage(s).use{page->
                        assertTrue(kotlin.math.abs(page.width-PrintLayout.points(rules.paper.width))<=1.0)
                        assertTrue(kotlin.math.abs(page.height-PrintLayout.points(rules.paper.height))<=1.0)
                        val bmp=Bitmap.createBitmap(page.width,page.height,Bitmap.Config.ARGB_8888)
                        try{
                            bmp.eraseColor(Color.WHITE)
                            page.render(bmp,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val per=rules.perSheet.count
                            for(slot in 0 until per){
                                val cell=grid.cell(slot,rules.order)
                                val cx=PrintLayout.points((cell.left+cell.right)/2).roundToInt()
                                val cy=PrintLayout.points((cell.top+cell.bottom)/2).roundToInt()
                                val px=bmp.getPixel(cx,cy)
                                val pageIdx=s*per+slot
                                if(pageIdx<colors.size){
                                    val exp=colors[pageIdx]
                                    assertTrue("$label sheet $s slot $slot R mismatch: ${Color.red(px)} vs ${Color.red(exp)}",kotlin.math.abs(Color.red(px)-Color.red(exp))<=3)
                                    assertTrue("$label sheet $s slot $slot G mismatch: ${Color.green(px)} vs ${Color.green(exp)}",kotlin.math.abs(Color.green(px)-Color.green(exp))<=3)
                                    assertTrue("$label sheet $s slot $slot B mismatch: ${Color.blue(px)} vs ${Color.blue(exp)}",kotlin.math.abs(Color.blue(px)-Color.blue(exp))<=3)
                                }else{
                                    // Empty trailing cell stays white.
                                    assertTrue("$label empty slot not white",Color.red(px)>245&&Color.green(px)>245&&Color.blue(px)>245)
                                }
                            }
                        }finally{bmp.recycle()}
                    }
                }
            }
            file.delete()
        }
    }

    @Test fun streamingPdfHandlesMixedResolutionsFillClipCustomSizeCancelAndPreservesExistingTarget()=runBlocking{
        val doc=repo.createDocument("mixed-and-errors")
        val specs=listOf(
            Triple(1200,1800,Color.rgb(200,40,40)),
            Triple(1800,1200,Color.rgb(40,180,60)),
            Triple(800,1600,Color.rgb(40,80,220))
        )
        specs.forEach{(w,h,c)->
            ImportCoordinator(db,store,repo).import(doc.id,"IMAGE"){ByteArrayInputStream(solidPng(w,h,c))}
        }
        val snapshots=repo.outputSnapshots(doc.id)
        val exporter=NativePdfExporter(renderer)

        // Mixed orientations/aspect ratios with FILL clipping and custom derived size.
        val fillFile=File(root,"mixed-fill.pdf")
        exporter.write(snapshots.map{OutputPage(it,LayoutRules(mode=PrintMode.FILL))},fillFile)
        PdfRenderer(ParcelFileDescriptor.open(fillFile,ParcelFileDescriptor.MODE_READ_ONLY)).use{pdf->
            assertEquals(3,pdf.pageCount)
            pdf.openPage(0).use{p->
                val bmp=Bitmap.createBitmap(p.width,p.height,Bitmap.Config.ARGB_8888)
                try{
                    bmp.eraseColor(Color.WHITE);p.render(bmp,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    // Outside 5mm margin stays white even in FILL mode.
                    assertTrue(Color.red(bmp.getPixel(2,p.height/2))>245&&Color.green(bmp.getPixel(2,p.height/2))>245)
                    assertTrue(Color.red(bmp.getPixel(p.width/2,p.height/2))>180&&Color.green(bmp.getPixel(p.width/2,p.height/2))<60)
                }finally{bmp.recycle()}
            }
        }

        // Non-contiguous sheet range via selectedSheetPages (sheets 0 and 2 in 1-up).
        val subsetFile=File(root,"subset.pdf")
        val subsetPages=selectedSheetPages(
            snapshots.map{OutputPage(it,LayoutRules(mode=PrintMode.CUSTOM_SIZE,basis=CustomBasis.LONG_EDGE,length=120.0))},
            listOf(0,2)
        )
        exporter.write(subsetPages,subsetFile)
        PdfRenderer(ParcelFileDescriptor.open(subsetFile,ParcelFileDescriptor.MODE_READ_ONLY)).use{pdf->
            assertEquals(2,pdf.pageCount)
            pdf.openPage(1).use{p->
                val bmp=Bitmap.createBitmap(p.width,p.height,Bitmap.Config.ARGB_8888)
                try{
                    bmp.eraseColor(Color.WHITE);p.render(bmp,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val px=bmp.getPixel(p.width/2,p.height/2)
                    assertTrue(Color.blue(px)>200&&Color.red(px)<60)
                }finally{bmp.recycle()}
            }
        }

        // Existing valid target must stay intact on cancellation and corrupt page failure.
        val target=File(root,"keep.pdf")
        target.writeText("VALID-EXISTING")
        var cancelled=false
        try{
            exporter.write(snapshots.map{OutputPage(it,LayoutRules())},target){done,_->
                if(done==1)throw kotlinx.coroutines.CancellationException("stop")
            }
        }catch(_:kotlinx.coroutines.CancellationException){cancelled=true}
        assertTrue(cancelled)
        assertEquals("VALID-EXISTING",target.readText())
        assertFalse(root.listFiles().orEmpty().any{it.name.endsWith(".tmp")})

        // Corrupt asset on page 2 raises PdfExportException(PAGE_FAILED, pageNumber=2) and keeps existing file.
        val corruptAsset=store.ingest("IMAGE"){ByteArrayInputStream(byteArrayOf(1,2,3,4))}
        val badSnap=snapshots[1].copy(page=snapshots[1].page.copy(sourceAssetId=corruptAsset.id))
        try{
            exporter.write(listOf(snapshots[0],badSnap).map{OutputPage(it,LayoutRules())},target)
            fail("Expected PdfExportException")
        }catch(e:PdfExportException){
            assertEquals(PdfExportProblem.PAGE_FAILED,e.problem)
            assertEquals(2,e.pageNumber)
        }
        assertEquals("VALID-EXISTING",target.readText())
        assertFalse(root.listFiles().orEmpty().any{it.name.endsWith(".tmp")})

        // Both paths use the same capped geometry, while the source bytes stay intact.
        val hugeDoc = repo.createDocument("huge-page")
        val original = solidPng(4200, 4200, Color.rgb(50, 150, 200))
        ImportCoordinator(db, store, repo).import(hugeDoc.id, "IMAGE") { ByteArrayInputStream(original) }
        val hugeSnap = repo.outputSnapshots(hugeDoc.id).single()
        assertEquals(3464 to 3464, hugeSnap.geometry.width to hugeSnap.geometry.height)
        val oneUp = File(root, "huge-1up.pdf")
        exporter.write(listOf(OutputPage(hugeSnap, LayoutRules(mode = PrintMode.FIT, perSheet = PagesPerSheet.ONE))), oneUp)
        PdfRenderer(ParcelFileDescriptor.open(oneUp, ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
            assertEquals(1, pdf.pageCount)
        }
        assertArrayEquals(original, store.verifiedFile(hugeSnap.page.sourceAssetId).readBytes())
        val fourUpHuge=File(root,"huge-4up.pdf")
        exporter.write(listOf(OutputPage(hugeSnap,LayoutRules(mode=PrintMode.FIT,perSheet=PagesPerSheet.FOUR))),fourUpHuge)
        PdfRenderer(ParcelFileDescriptor.open(fourUpHuge,ParcelFileDescriptor.MODE_READ_ONLY)).use{pdf->
            assertEquals(1,pdf.pageCount)
        }
    }

    private fun assertPdfMediaBoxMm(file:File,expectedWidthMm:Double,expectedHeightMm:Double){
        val text=file.readBytes().toString(Charsets.ISO_8859_1)
        val matches=Regex("/MediaBox \\[0 0 ([0-9.]+) ([0-9.]+)\\]").findAll(text).toList()
        check(matches.isNotEmpty()){"MediaBox not found in ${file.name}"}
        matches.forEach{match->
            assertEquals(expectedWidthMm,PrintLayout.millimeters(match.groupValues[1].toDouble()),0.001)
            assertEquals(expectedHeightMm,PrintLayout.millimeters(match.groupValues[2].toDouble()),0.001)
        }
    }

    @Test fun fractionalPaperSizesOpenCleanlyInPdfRendererAndKeepSubThousandthMmMediaBox()=runBlocking{
        val doc=doc()
        val snap=repo.outputSnapshots(doc.id).first()
        val exporter=NativePdfExporter(renderer)
        for(paper in listOf(MmSize(85.6,53.98),MmSize(210.3,297.7),Paper.JIS_B5.mm)){
            val file=File(root,"paper-${paper.width}x${paper.height}.pdf")
            exporter.write(listOf(OutputPage(snap,LayoutRules(paper=paper,margins=Margins(1.0,2.0,3.0,4.0)))),file)
            assertPdfMediaBoxMm(file,paper.width,paper.height)
            PdfRenderer(ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY)).use{pdf->
                assertEquals(1,pdf.pageCount)
                pdf.openPage(0).use{page->
                    assertTrue(kotlin.math.abs(page.width-PrintLayout.points(paper.width))<=1.0)
                    assertTrue(kotlin.math.abs(page.height-PrintLayout.points(paper.height))<=1.0)
                }
            }
        }
    }

    @Test fun printWriteErrorMessagePreservesOriginalAndMergedPageNumbersAcrossFilteredRanges(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val zhConfig=android.content.res.Configuration(context.resources.configuration).apply{setLocale(java.util.Locale.SIMPLIFIED_CHINESE)}
        val enConfig=android.content.res.Configuration(context.resources.configuration).apply{setLocale(java.util.Locale.US)}
        val zhCtx=context.createConfigurationContext(zhConfig)
        val enCtx=context.createConfigurationContext(enConfig)

        fun page(docId:String,pos:Int,rules:LayoutRules):OutputPage{
            val p=PageRow("$docId-p$pos",docId,pos,"a-$docId-$pos")
            val r=EditRevisionRow("$docId-r$pos",p.id,"$docId-g$pos",null,null,null,0)
            val g=GeometryRow("$docId-g$pos",p.id,1000,1000,"{}",100.0,100.0,"USER_CONFIRMED")
            return OutputPage(RenderSnapshot(p,r,g,null,null,null),rules)
        }

        // Single doc non-contiguous selection: original pages 3 and 7 -> failing page 7 reports Page 7 (not 1 or 2).
        val oneUp=LayoutRules(perSheet=PagesPerSheet.ONE)
        val singleSubset=listOf(page("doc1",2,oneUp),page("doc1",6,oneUp))
        val singleSel=selectSheetPages(singleSubset,listOf(1))
        val singleErr=PdfExportException(PdfExportProblem.PAGE_FAILED,pageNumber=1)
        assertEquals(enCtx.getString(com.kitsunescan.R.string.output_pdf_page_failed,7),printWriteErrorMessage(enCtx,singleSubset,singleSel,singleErr))
        assertEquals(zhCtx.getString(com.kitsunescan.R.string.output_pdf_page_failed,7),printWriteErrorMessage(zhCtx,singleSubset,singleSel,singleErr))

        // Multi-doc 10-page job: selecting 5..8 in 1-up, merged page 6 fails (internal #2) -> reports Page 6 + merged note.
        val merged10=(0 until 10).map{i->page(if(i<5)"docA" else "docB",i%5,oneUp)}
        val sel5to8=selectSheetPages(merged10,listOf(4,5,6,7))
        val mergedErr=PdfExportException(PdfExportProblem.PAGE_FAILED,pageNumber=2)
        val expectedEn6="${enCtx.getString(com.kitsunescan.R.string.output_pdf_page_failed,6)} ${enCtx.getString(com.kitsunescan.R.string.output_merged_page_note)}"
        val expectedZh6="${zhCtx.getString(com.kitsunescan.R.string.output_pdf_page_failed,6)} ${zhCtx.getString(com.kitsunescan.R.string.output_merged_page_note)}"
        assertEquals(expectedEn6,printWriteErrorMessage(enCtx,merged10,sel5to8,mergedErr))
        assertEquals(expectedZh6,printWriteErrorMessage(zhCtx,merged10,sel5to8,mergedErr))

        // Range falling inside docA only (pages 3..4) still uses merged output numbering.
        val selDocAOnly=selectSheetPages(merged10,listOf(2,3))
        val expectedEn4="${enCtx.getString(com.kitsunescan.R.string.output_pdf_page_failed,4)} ${enCtx.getString(com.kitsunescan.R.string.output_merged_page_note)}"
        assertEquals(expectedEn4,printWriteErrorMessage(enCtx,merged10,selDocAOnly,PdfExportException(PdfExportProblem.PAGE_FAILED,pageNumber=2)))

        // 2-up non-contiguous & duplicate sheets [4, 1, 1] -> original indices [2, 3, 8, 9]; internal #3 fails -> Page 9.
        val twoUp=merged10.map{it.copy(rules=LayoutRules(paper=Paper.A4.mm.landscape(),perSheet=PagesPerSheet.TWO))}
        val sel2=selectSheetPages(twoUp,listOf(4,1,1))
        val expectedEn9="${enCtx.getString(com.kitsunescan.R.string.output_pdf_page_too_large,9)} ${enCtx.getString(com.kitsunescan.R.string.output_merged_page_note)}"
        assertEquals(expectedEn9,printWriteErrorMessage(enCtx,twoUp,sel2,PdfExportException(PdfExportProblem.PAGE_TOO_LARGE,pageNumber=3)))

        // 4-up partial last sheet (sheet 2 -> pages 9, 10); internal #2 fails -> Page 10.
        val fourUp=merged10.map{it.copy(rules=LayoutRules(paper=Paper.A4.mm,perSheet=PagesPerSheet.FOUR))}
        val sel4=selectSheetPages(fourUp,listOf(2))
        val expectedZh10="${zhCtx.getString(com.kitsunescan.R.string.output_pdf_page_failed,10)} ${zhCtx.getString(com.kitsunescan.R.string.output_merged_page_note)}"
        assertEquals(expectedZh10,printWriteErrorMessage(zhCtx,fourUp,sel4,PdfExportException(PdfExportProblem.PAGE_FAILED,pageNumber=2)))

        // Unmapped out-of-range subset pageNumber must not fall back to allPages indices.
        assertEquals(enCtx.getString(com.kitsunescan.R.string.output_failed),printWriteErrorMessage(enCtx,merged10,sel5to8,PdfExportException(PdfExportProblem.PAGE_FAILED,pageNumber=5)))
        assertEquals(zhCtx.getString(com.kitsunescan.R.string.output_failed),printWriteErrorMessage(zhCtx,merged10,sel5to8,PdfExportException(PdfExportProblem.PAGE_TOO_LARGE,pageNumber=0)))
        assertEquals(enCtx.getString(com.kitsunescan.R.string.output_failed),printWriteErrorMessage(enCtx,merged10,sel5to8,PdfExportException(PdfExportProblem.PAGE_FAILED,pageNumber=null)))
        assertEquals(enCtx.getString(com.kitsunescan.R.string.output_pdf_no_space),printWriteErrorMessage(enCtx,merged10,sel5to8,PdfExportException(PdfExportProblem.NO_SPACE)))
    }
}
