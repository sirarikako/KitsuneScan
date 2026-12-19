package com.kitsunescan.feature.output

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.print.PrintManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.core.content.FileProvider
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.core.data.*
import com.kitsunescan.engine.output.*
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.*
import java.io.File
import kotlin.math.roundToInt

private fun format(mm:Double)=java.lang.String.format(java.util.Locale.ROOT,"%.2f",mm)
internal fun modeLabel(mode:PrintMode)=when(mode){
    PrintMode.ORIGINAL_SIZE->R.string.output_mode_original
    PrintMode.CUSTOM_SIZE->R.string.output_mode_custom
    PrintMode.FIT->R.string.output_mode_fit
    PrintMode.FILL->R.string.output_mode_fill
}
internal fun problemLabel(problem:LayoutProblem)=when(problem){
    LayoutProblem.MARGINS->R.string.output_bad_margins
    LayoutProblem.UNKNOWN_SIZE->R.string.output_unknown_error
    LayoutProblem.ASPECT_MISMATCH->R.string.output_aspect_warning
    LayoutProblem.TOO_LARGE->R.string.output_too_large
    LayoutProblem.PAPER_CHANGED->R.string.output_paper_changed
}
private enum class ExportType(val mime:String,val extension:String){
    PDF("application/pdf","pdf"), PNG("image/png","png"), ZIP("application/zip","zip")
}

// The keyboard overlaps the bottom bar. Reserve only the portion above Scaffold's padding.
internal fun Modifier.outputInsets(bars: PaddingValues, keyboard: WindowInsets): Modifier =
    padding(bars).consumeWindowInsets(bars).windowInsetsPadding(keyboard)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OutputScreen(activity:Activity,data:ScanData,document:DocumentRow,selected:Set<String>?,
    printFirst:Boolean,documentIds:List<String>?=null,close:()->Unit){
    val prefs=data.outputPreferences
    val scope=rememberCoroutineScope()
    val exporter=remember(data){NativePdfExporter(data.renderer)}
    var snapshots by remember{mutableStateOf<List<RenderSnapshot>>(emptyList())}
    var loading by remember{mutableStateOf(true)}
    var working by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf<String?>(null)}
    var status by remember{mutableStateOf<String?>(null)}
    var progress by remember{mutableFloatStateOf(0f)}
    var exportJob by remember{mutableStateOf<Job?>(null)}
    var rulesJson by rememberSaveable{mutableStateOf(OutputPreferences.encode(
        prefs.presets().firstOrNull{it.name==prefs.defaultPreset()}?.rules?:LayoutRules(basis=CustomBasis.LONG_EDGE)))}
    val rules=remember(rulesJson){OutputPreferences.decode(rulesJson)}
    fun update(value:LayoutRules){rulesJson=OutputPreferences.encode(value)}
    var paperW by rememberSaveable{mutableStateOf(rules.paper.width.toString())}
    var paperH by rememberSaveable{mutableStateOf(rules.paper.height.toString())}
    var suggestSize by rememberSaveable{mutableStateOf(prefs.defaultPreset()==null)}
    var customW by rememberSaveable{mutableStateOf(rules.custom.width.toString())}
    var customH by rememberSaveable{mutableStateOf(rules.custom.height.toString())}
    var customLen by rememberSaveable{mutableStateOf(rules.length.toString())}
    var gutter by rememberSaveable{mutableStateOf(rules.gutter.toString())}
    var left by rememberSaveable{mutableStateOf(rules.margins.left.toString())}
    var top by rememberSaveable{mutableStateOf(rules.margins.top.toString())}
    var right by rememberSaveable{mutableStateOf(rules.margins.right.toString())}
    var bottom by rememberSaveable{mutableStateOf(rules.margins.bottom.toString())}
    var customPaper by rememberSaveable{mutableStateOf(matchingPaper(paperW,paperH)==null)}
    val exportScroll=rememberScrollState()
    val printScroll=rememberScrollState()
    var tab by rememberSaveable{mutableIntStateOf(if(printFirst)1 else 0)}
    var exportType by rememberSaveable{mutableStateOf(ExportType.PDF.name)}
    var filename by rememberSaveable{mutableStateOf(if(documentIds!=null && documentIds.size>1) "KitsuneScan" else document.name)}
    var showSize by rememberSaveable{mutableStateOf(false)}
    val type=ExportType.valueOf(exportType)
    val imageType=if(snapshots.size==1)ExportType.PNG else ExportType.ZIP
    var index by rememberSaveable{mutableIntStateOf(0)}
    var guide by rememberSaveable{mutableStateOf(true)}
    var showDefault by rememberSaveable{mutableStateOf(false)}
    var showBatchSize by rememberSaveable{mutableStateOf(false)}
    var batchUnknownOnly by rememberSaveable{mutableStateOf(true)}
    var showPresets by rememberSaveable{mutableStateOf(false)}
    var more by rememberSaveable{mutableStateOf(false)}
    var manageSizes by rememberSaveable{mutableStateOf(false)}
    var manual by rememberSaveable{mutableStateOf(rules.horizontal!=.5 || rules.vertical!=.5)}
    var separate by rememberSaveable{mutableStateOf(!rules.margins.uniform())}
    var prefsVersion by remember{mutableIntStateOf(0)}
    var stagedPath by rememberSaveable{mutableStateOf<String?>(null)}
    val failed=stringResource(R.string.output_failed)
    val saved=stringResource(R.string.output_saved)
    val cancelled=stringResource(R.string.output_cancelled)
    val mockError=stringResource(R.string.output_mock_error)
    val invalidFields=stringResource(R.string.output_invalid_fields)
    fun loadRules(value:LayoutRules){
        update(value);paperW=value.paper.width.toString();paperH=value.paper.height.toString()
        manual=value.horizontal!=.5 || value.vertical!=.5
        separate=!value.margins.uniform()
        customPaper=matchingPaper(paperW,paperH)==null
        suggestSize=false
        customW=value.custom.width.toString();customH=value.custom.height.toString();customLen=value.length.toString();gutter=value.gutter.toString()
        left=value.margins.left.toString();top=value.margins.top.toString();right=value.margins.right.toString();bottom=value.margins.bottom.toString()
    }
    val validRules=runCatching{
        rules.copy(paper=MmSize(paperW.toDouble(),paperH.toDouble()),
            custom=if(rules.mode==PrintMode.CUSTOM_SIZE&&rules.basis==CustomBasis.BOTH)MmSize(customW.toDouble(),customH.toDouble())else rules.custom,
            length=if(rules.mode==PrintMode.CUSTOM_SIZE&&rules.basis!=CustomBasis.BOTH)customLen.toDouble()else rules.length,
            gutter=if(rules.perSheet!=PagesPerSheet.ONE)gutter.toDouble()else rules.gutter,
            margins=Margins(left.toDouble(),top.toDouble(),right.toDouble(),bottom.toDouble()))
    }.getOrNull()

    val multiple = documentIds != null && documentIds.size > 1
    LaunchedEffect(document.id,selected,documentIds){
        try{snapshots=if(documentIds==null)data.documents.outputSnapshots(document.id,selected) else data.documents.outputDocumentSnapshots(documentIds);index=index.coerceIn(0,snapshots.lastIndex.coerceAtLeast(0))}
        catch(e:CancellationException){throw e}catch(e:Exception){error=e.message?:failed}
        finally{loading=false}
    }
    val page=snapshots.getOrNull(index)
    val mock=snapshots.any{it.restoration?.actualBackend=="MOCK"}
    val pages=validRules?.let{r->snapshots.map{OutputPage(it,r)}}.orEmpty()
    val failure=pages.withIndex().firstNotNullOfOrNull{(i,p)->
        try{SheetLayout.placement(pages,i);null}catch(e:LayoutException){i to e}catch(_:IllegalArgumentException){i to LayoutException(LayoutProblem.UNKNOWN_SIZE)}
    }
    val layoutFailure=failure?.second?.problem
    val canLayout=!loading&&!working&&pages.isNotEmpty()&&layoutFailure==null&&!mock&&validRules!=null
    val nup=validRules?.perSheet?.count?:1
    var preview by remember{mutableStateOf<Bitmap?>(null)}
    LaunchedEffect(page?.revision?.id,nup,tab){
        preview=null
        if(page!=null&&(nup==1||tab==0))try{preview=data.renderer.render(page,RenderSpec(maxEdge=960))}
        catch(e:CancellationException){throw e}catch(_:Exception){error=failed}
    }
    val sheetStart=(index/nup)*nup
    var sheetBitmaps by remember{mutableStateOf<List<Bitmap?>>(emptyList())}
    val sheetKey=snapshots.drop(sheetStart).take(nup).map{it.revision.id}
    LaunchedEffect(sheetKey,nup,tab){
        sheetBitmaps=emptyList()
        if(nup>1&&tab==1)try{sheetBitmaps=snapshots.drop(sheetStart).take(nup).map{data.renderer.render(it,RenderSpec(maxEdge=640))}}
        catch(e:CancellationException){throw e}catch(_:Exception){error=failed}
    }
    val createPdf=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")){uri->
        // handled by shared copy function via a launch below
        val path=stagedPath
        stagedPath=null
        if(uri!=null&&path!=null){
            working=true
            exportJob=scope.launch{
                try{copyToUri(activity,File(path),uri);status=saved}
                catch(e:CancellationException){throw e}catch(e:Exception){error=if(isNoSpaceError(e))activity.getString(R.string.output_no_space) else e.message?:failed}
                finally{File(path).delete();working=false}
            }
        }else path?.let{File(it).delete()}
    }
    val createPng=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")){uri->
        val path=stagedPath;stagedPath=null
        if(uri!=null&&path!=null){
            working=true;exportJob=scope.launch{
                try{copyToUri(activity,File(path),uri);status=saved}
                catch(e:CancellationException){throw e}catch(e:Exception){error=if(isNoSpaceError(e))activity.getString(R.string.output_no_space) else e.message?:failed}
                finally{File(path).delete();working=false}
            }
        }else path?.let{File(it).delete()}
    }
    val createZip=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")){uri->
        val path=stagedPath;stagedPath=null
        if(uri!=null&&path!=null){
            working=true;exportJob=scope.launch{
                try{copyToUri(activity,File(path),uri);status=saved}
                catch(e:CancellationException){throw e}catch(e:Exception){error=if(isNoSpaceError(e))activity.getString(R.string.output_no_space) else e.message?:failed}
                finally{File(path).delete();working=false}
            }
        }else path?.let{File(it).delete()}
    }
    fun prepare(type:ExportType,share:Boolean=false){
        if(working||stagedPath!=null||mock||snapshots.isEmpty()||(type==ExportType.PDF&&!canLayout))return
        working=true;error=null;status=null;progress=0f
        exportJob=scope.launch{
            var file:File?=null
            var handedOff=false
            try{
                val safeName=safeOutputName(filename)
                file=withContext(Dispatchers.IO){
                    File(createExportFolder(activity.cacheDir),safeName+"."+type.extension)
                }
                val target=checkNotNull(file)
                val updateProgress:(Int,Int)->Unit={a,b->scope.launch{progress=a.toFloat()/b}}
                if(type==ExportType.PDF)exporter.write(pages,target,progress=updateProgress)
                else ImageExporter(data.renderer).write(snapshots,target,updateProgress)
                ensureActive()
                if(share){
                    val uri=FileProvider.getUriForFile(activity,activity.packageName+".camera",target)
                    val intent=Intent(Intent.ACTION_SEND).apply{
                        setType(type.mime);putExtra(Intent.EXTRA_STREAM,uri)
                        clipData=android.content.ClipData.newRawUri(target.name,uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    activity.startShareChooser(intent)
                    handedOff=true
                }else{
                    stagedPath=target.absolutePath
                    when(type){
                        ExportType.PDF->createPdf.launch(target.name)
                        ExportType.PNG->createPng.launch(target.name)
                        ExportType.ZIP->createZip.launch(target.name)
                    }
                    handedOff=true
                }
            }catch(e:CancellationException){status=cancelled;throw e}
            catch(e:PdfExportException){error=pdfExportMessage(activity,e,pages,multiple);stagedPath=null}
            catch(e:Exception){error=if(isNoSpaceError(e))activity.getString(R.string.output_no_space) else e.message?:failed;stagedPath=null}
            finally{if(!handedOff)file?.delete();working=false}
        }
    }
    fun print(){
        if(!canLayout||stagedPath!=null)return
        val actual=validRules?:return
        try{
            startPrint(activity,if(multiple)"KitsuneScan" else document.name,exporter,actual,pages)
        }catch(e:Exception){error=e.message?:failed}
    }
    fun back(){if(!working&&stagedPath==null){if(tab==1&&!printFirst)tab=0 else close()}}
    BackHandler{back()}
    if(showSize && page!=null) PhysicalSizeDialog(
        page.geometry.physicalWidthMm?.let{MmSize(it,checkNotNull(page.geometry.physicalHeightMm))},
        page.geometry.width.toDouble()/page.geometry.height,stringResource(R.string.output_original_size),{showSize=false}){size->
        showSize=false;working=true;error=null
        exportJob=scope.launch{
            try{
                data.documents.setPhysicalSizes(page.page.documentId,mapOf(page.page.id to page.revision.id),size,false)
                snapshots=if(documentIds==null)data.documents.outputSnapshots(document.id,selected) else data.documents.outputDocumentSnapshots(documentIds)
            }catch(e:CancellationException){throw e}catch(e:Exception){error=e.message?:failed}
            finally{working=false}
        }
    }
    if(showBatchSize)PhysicalSizeDialog(null,null,stringResource(R.string.output_batch_size),{showBatchSize=false},
        snapshots.filter{!batchUnknownOnly||it.geometry.physicalWidthMm==null}.map{it.geometry.width.toDouble()/it.geometry.height}){size->
        showBatchSize=false
        working=true;error=null
        val expected=snapshots.associate{it.page.id to it.revision.id}
        exportJob=scope.launch{
            try{
                data.documents.setPhysicalSizes(document.id,expected,size,batchUnknownOnly)
                snapshots=data.documents.outputSnapshots(document.id,selected)
            }catch(e:CancellationException){throw e}catch(e:Exception){error=e.message?:failed}
            finally{working=false}
        }
    }
    if(showDefault)PhysicalSizeDialog(prefs.documentDefault(document.id),null,
        stringResource(R.string.output_default_size),{showDefault=false}){size->
        showDefault=false;scope.launch{
            try{withContext(Dispatchers.IO){prefs.setDocumentDefault(document.id,size)};prefsVersion++}
            catch(e:Exception){error=e.message?:failed}
        }
    }
    if(showPresets)PresetDialog(prefs,validRules,close={showPresets=false},load={loadRules(it);showPresets=false})
    val available=!loading&&!working&&stagedPath==null
    val canExport=available&&!mock&&snapshots.isNotEmpty()&&filename.isNotBlank()&&
        (type!=ExportType.PDF||canLayout)
    val currentType=if(type==ExportType.PDF)type else imageType
    Scaffold(topBar={ScanTopBar(
        title={Text(stringResource(if(tab==0)R.string.output_export else R.string.output_print_layout))},
        navigationIcon={ScanIconButton(ScanIcon.BACK,stringResource(R.string.back),{back()},modifier=Modifier.testTag("output-back"),enabled=available||(!working&&stagedPath==null))},
        actions={if(tab==1)ScanIconButton(ScanIcon.BOOKMARK,stringResource(R.string.output_presets),{showPresets=true},enabled=available)}
    )},bottomBar={
        Surface(tonalElevation=3.dp){
            Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp),horizontalArrangement=Arrangement.spacedBy(12.dp)){
                if(tab==0){
                    OutlinedButton(onClick={prepare(currentType,true)},enabled=canExport,modifier=Modifier.weight(1f).testTag("output-share")){Text(stringResource(R.string.output_share))}
                    Button(onClick={prepare(currentType)},enabled=canExport,modifier=Modifier.weight(1f).testTag("output-save")){Text(stringResource(R.string.save))}
                }else{
                    OutlinedButton(onClick={prepare(ExportType.PDF)},enabled=canLayout&&stagedPath==null,modifier=Modifier.weight(1f).testTag("output-save-pdf")){Text(stringResource(R.string.output_pdf))}
                    Button(onClick={print()},enabled=canLayout&&stagedPath==null,modifier=Modifier.weight(1f).testTag("output-print")){ScanGlyph(ScanIcon.PRINT);Spacer(Modifier.width(8.dp));Text(stringResource(R.string.output_print))}
                }
            }
        }
    }){padding->
        BoxWithConstraints(Modifier.fillMaxSize().outputInsets(padding, WindowInsets.ime).padding(horizontal=16.dp)){
            val printing=tab==1
            val pinPreview=printing && maxHeight>=384.dp
            val previewHeight=(maxHeight*.40f).coerceIn(144.dp,280.dp)
            val pagePlacement=runCatching{if(index in pages.indices)SheetLayout.placement(pages,index) else null}.getOrNull()
            val previewPanel: @Composable () -> Unit = {
                if(page!=null && printing){
                    val g=page.geometry
                    val placement=pagePlacement
                    if(validRules!=null){
                        if(nup>1)SheetPreview(validRules.paper,
                            (sheetStart until minOf(pages.size,sheetStart+nup)).map{i->PreviewItem(sheetBitmaps.getOrNull(i-sheetStart),runCatching{SheetLayout.placement(pages,i)}.getOrNull())},
                            runCatching{SheetLayout.grid(validRules)}.getOrNull(),validRules.dividers,guide,previewHeight)
                        else if(placement!=null)LayoutPreview(preview,validRules.paper,placement,guide,previewHeight)
                        else {
                            val r=validRules
                            val safe=MmRect(r.margins.left,r.margins.top,r.paper.width-r.margins.right,r.paper.height-r.margins.bottom)
                            val target=when(r.mode){PrintMode.CUSTOM_SIZE->PrintLayout.customTarget(r,g.width,g.height);PrintMode.ORIGINAL_SIZE->g.physicalWidthMm?.let{MmSize(it,checkNotNull(g.physicalHeightMm))};else->null}
                            val shown=if(target!=null&&safe.width>0&&safe.height>0){
                                val x=safe.left+(safe.width-target.width)*r.horizontal
                                val y=safe.top+(safe.height-target.height)*r.vertical
                                Placement(safe,MmRect(x,y,x+target.width,y+target.height),false)
                            }else null
                            LayoutPreview(if(shown!=null)preview else null,r.paper,shown,guide,previewHeight)
                        }
                    }else Box(Modifier.fillMaxWidth().height(previewHeight).background(Color(0xFF383838)))
                }
            }
            Column(Modifier.fillMaxSize()){
                if(pinPreview)previewPanel()
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(if(printing)printScroll else exportScroll)
                    .testTag(if(printing)"print-content" else "export-content"),
                    verticalArrangement=Arrangement.spacedBy(if(printing)8.dp else 12.dp)) content@{
                    if(loading){LinearProgressIndicator(Modifier.fillMaxWidth());return@content}
                    if(printing&&!pinPreview)previewPanel()
                    error?.let{Text(it,color=MaterialTheme.colorScheme.error)}
                    status?.let{Text(it)}
                    if(working){
                        LinearProgressIndicator(progress={progress},modifier=Modifier.fillMaxWidth())
                        TextButton(onClick={exportJob?.cancel()}){Text(stringResource(R.string.cancel))}
                    }
                    if(!printing) Text(if(multiple) "KitsuneScan" else document.name,style=MaterialTheme.typography.titleLarge)
                    if(!printing || page==null)Text(stringResource(R.string.output_scope,snapshots.size),style=MaterialTheme.typography.titleMedium)
                    if(mock)Text(mockError,color=MaterialTheme.colorScheme.error)
                    if(page!=null){
                        val g=page.geometry
                        if(!printing) Box(Modifier.fillMaxWidth().height(260.dp).background(Color(0xFF383838)),contentAlignment=Alignment.Center){
                            preview?.let{Image(it.asImageBitmap(),null,Modifier.fillMaxSize().padding(8.dp),contentScale=ContentScale.Fit)}
                        }
                        if(printing) Row(Modifier.fillMaxWidth().padding(top=4.dp),verticalAlignment=Alignment.CenterVertically,
                            horizontalArrangement=Arrangement.spacedBy(8.dp)){
                            Text(if(nup>1)stringResource(R.string.output_sheet_summary,snapshots.size,(snapshots.size+nup-1)/nup) else stringResource(R.string.output_scope,snapshots.size),Modifier.weight(1f),style=MaterialTheme.typography.bodySmall)
                            pagePlacement?.let{
                                Text("${format(it.image.width)} × ${format(it.image.height)} mm",Modifier.weight(1f),
                                    style=MaterialTheme.typography.bodySmall,textAlign=androidx.compose.ui.text.style.TextAlign.End)
                            }
                        }
                        val sheetNav=printing&&nup>1
                        if(sheetNav){
                            val corrections=sheetCorrections(pages,index,multiple)
                            if(corrections.isNotEmpty())SheetCorrectionNotice(corrections,multiple)
                        }else{
                            pagePlacement?.correction?.let{Text(stringResource(R.string.output_corrected_ratio,it*100),style=MaterialTheme.typography.bodySmall,modifier=Modifier.testTag("output-corrected"))}
                        }
                        val sheetTotal=(snapshots.size+nup-1)/nup
                        if(!printing||snapshots.size>1)Row(Modifier.fillMaxWidth().testTag("output-pages"),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center){
                            ScanIconButton(ScanIcon.PREVIOUS,stringResource(R.string.action_previous),{index=if(sheetNav)(index/nup-1)*nup else index-1},enabled=available&&index>=(if(sheetNav)nup else 1))
                            Text(if(sheetNav)"${index/nup+1} / $sheetTotal" else "${index+1} / ${snapshots.size}",Modifier.padding(horizontal=16.dp))
                            ScanIconButton(ScanIcon.NEXT,stringResource(R.string.action_next),{index=if(sheetNav)(index/nup+1)*nup else index+1},enabled=available&&(if(sheetNav)index/nup<sheetTotal-1 else index<snapshots.lastIndex))
                        }
                        if(tab==0){
                            Text("${g.width} × ${g.height} px",style=MaterialTheme.typography.bodySmall)
                            Text(stringResource(R.string.output_format),style=MaterialTheme.typography.titleMedium)
                            OutputRadio("PDF",type==ExportType.PDF,available){exportType=ExportType.PDF.name}
                            OutputRadio(imageType.name,type!=ExportType.PDF,available){exportType=imageType.name}
                            Text(stringResource(R.string.output_quality),style=MaterialTheme.typography.titleMedium)
                            Text(stringResource(R.string.output_raster_notice),style=MaterialTheme.typography.bodyMedium)
                            OutlinedTextField(filename,{filename=it},enabled=available,label={Text(stringResource(R.string.output_filename))},
                                suffix={Text("."+currentType.extension)},singleLine=true,isError=filename.isBlank(),modifier=Modifier.fillMaxWidth().testTag("output-filename"))
                            if(type==ExportType.PDF){
                                SettingsEntry(ScanIcon.PRINT,stringResource(R.string.output_print_layout),{if(available)tab=1},
                                    modifier=Modifier.testTag("output-paper-layout"),summary="${paperW} × ${paperH} mm"+
                                        (if(rules.perSheet!=PagesPerSheet.ONE)" · "+stringResource(R.string.output_per_sheet_summary,rules.perSheet.count) else ""))
                                failure?.let{LayoutFailureNotice(it.first,it.second,displayPageNumber(pages,it.first,multiple),multiple,index,available,{i->index=i},null,null)}
                                if(validRules==null)Text(invalidFields,color=MaterialTheme.colorScheme.error)
                            }
                        }else{
                            PaperFields(paperW,paperH,{w,h->paperW=w;paperH=h},available,customPaper,{customPaper=it},compact=true)
                            PagesPerSheetSelector(rules.perSheet,available){sel->
                                // Two-up works on the long side: switch portrait paper to landscape once; the user may switch back.
                                val pw=paperW.toDoubleOrNull();val ph=paperH.toDoubleOrNull()
                                if(sel==PagesPerSheet.TWO&&pw!=null&&ph!=null&&pw<ph){val t=paperW;paperW=paperH;paperH=t;customPaper=matchingPaper(paperW,paperH)==null}
                                update(rules.copy(perSheet=sel));index=(index/sel.count)*sel.count
                            }
                            if(rules.perSheet!=PagesPerSheet.ONE){
                                if(rules.perSheet==PagesPerSheet.FOUR)SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()){
                                    SegmentedButton(selected=rules.order==SheetOrder.ROWS,onClick={update(rules.copy(order=SheetOrder.ROWS))},shape=SegmentedButtonDefaults.itemShape(0,2),enabled=available,modifier=Modifier.testTag("output-order-ROWS")){Text(stringResource(R.string.output_order_rows))}
                                    SegmentedButton(selected=rules.order==SheetOrder.COLUMNS,onClick={update(rules.copy(order=SheetOrder.COLUMNS))},shape=SegmentedButtonDefaults.itemShape(1,2),enabled=available,modifier=Modifier.testTag("output-order-COLUMNS")){Text(stringResource(R.string.output_order_columns))}
                                }
                                NumberField(gutter,{gutter=it},stringResource(R.string.output_gutter),Modifier.fillMaxWidth().testTag("output-gutter"),min=0.0,max=30.0,enabled=available)
                                PrintSwitch(stringResource(R.string.output_dividers),rules.dividers,available,"output-dividers"){update(rules.copy(dividers=it))}
                                Text(stringResource(R.string.output_nup_dpi_note),style=MaterialTheme.typography.bodySmall)
                            }
                            PrintModes(rules.mode,available){mode->
                                if(mode==PrintMode.CUSTOM_SIZE && suggestSize){
                                    // Seed once. Page and mode changes must never resize a user-entered target.
                                    if(rules.keepAspect){
                                        val scale=100.0/maxOf(g.width,g.height)
                                        customW=format(g.width*scale)
                                        customH=format(g.height*scale)
                                    }
                                    suggestSize=false
                                }
                                update(rules.copy(mode=mode))
                            }
                            if(rules.mode==PrintMode.FILL && rules.keepAspect)Text(stringResource(R.string.output_fill_crop),style=MaterialTheme.typography.bodySmall)
                            if(rules.mode==PrintMode.ORIGINAL_SIZE){
                                val physical=g.physicalWidthMm?.let{"${format(it)} × ${format(checkNotNull(g.physicalHeightMm))} mm"}?:stringResource(R.string.output_unknown)
                                SettingsEntry(ScanIcon.INFO,stringResource(R.string.output_original_size),{if(available)showSize=true},
                                    modifier=Modifier.testTag("output-original"),summary=physical)
                                if(!multiple){
                                    Disclosure(stringResource(R.string.output_manage_sizes),manageSizes,available,"output-manage-sizes"){manageSizes=!manageSizes}
                                    if(manageSizes){
                                        val defaultSize=remember(prefsVersion){prefs.documentDefault(document.id)}
                                        SettingsEntry(ScanIcon.INFO,stringResource(R.string.output_default_size),{if(available)showDefault=true},
                                            summary=defaultSize?.let{"${format(it.width)} × ${format(it.height)} mm"}?:stringResource(R.string.output_unknown))
                                        Text(stringResource(R.string.output_default_notice),style=MaterialTheme.typography.bodySmall)
                                        Row(verticalAlignment=Alignment.CenterVertically){
                                            Checkbox(batchUnknownOnly,{batchUnknownOnly=it},enabled=available)
                                            Text(stringResource(R.string.output_unknown_only))
                                        }
                                        TextButton(enabled=available,onClick={showBatchSize=true}){Text(stringResource(R.string.output_batch_size))}
                                        Text(stringResource(R.string.output_batch_notice),style=MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                            if(rules.mode==PrintMode.CUSTOM_SIZE){
                                val aspect=g.width.toDouble()/g.height
                                if(customPaper)Text(stringResource(R.string.output_custom_size),style=MaterialTheme.typography.titleSmall)
                                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                                    listOf(CustomBasis.LONG_EDGE to R.string.output_basis_long,CustomBasis.WIDTH to R.string.output_width,
                                        CustomBasis.HEIGHT to R.string.output_height,CustomBasis.BOTH to R.string.output_basis_both).forEach{(b,label)->
                                        FilterChip(selected=rules.basis==b,enabled=available,onClick={update(rules.copy(basis=b))},
                                            label={Text(stringResource(label))},modifier=Modifier.testTag("output-basis-${b.name}"))
                                    }
                                }
                                if(rules.basis==CustomBasis.BOTH){
                                    NumberFieldPair { field ->
                                        NumberField(customW,{v->customW=v;if(rules.keepAspect)v.toDoubleOrNull()?.let{customH=format(it/aspect)}},stringResource(R.string.output_width),field.testTag("output-custom-width"),enabled=available)
                                        NumberField(customH,{v->customH=v;if(rules.keepAspect)v.toDoubleOrNull()?.let{customW=format(it*aspect)}},stringResource(R.string.output_height),field.testTag("output-custom-height"),enabled=available)
                                    }
                                }else{
                                    NumberField(customLen,{customLen=it},stringResource(when(rules.basis){CustomBasis.WIDTH->R.string.output_width;CustomBasis.HEIGHT->R.string.output_height;else->R.string.output_basis_long}),
                                        Modifier.fillMaxWidth().testTag("output-custom-length"),enabled=available)
                                    PrintLayout.customTarget(validRules?:rules,g.width,g.height)?.let{
                                        Text(stringResource(R.string.output_derived_size,format(it.width),format(it.height)),style=MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                            val derivedCustom=rules.mode==PrintMode.CUSTOM_SIZE&&rules.basis!=CustomBasis.BOTH
                            if(!derivedCustom&&(rules.mode==PrintMode.CUSTOM_SIZE || rules.mode==PrintMode.ORIGINAL_SIZE || more || !rules.keepAspect)){
                                PrintSwitch(stringResource(R.string.output_aspect),rules.keepAspect,available,"output-aspect"){
                                    update(rules.copy(keepAspect=it))
                                }
                            }
                            if(!rules.keepAspect&&!derivedCustom)Text(stringResource(R.string.output_stretch_warning),color=MaterialTheme.colorScheme.error)
                            if(validRules==null)Text(invalidFields,color=MaterialTheme.colorScheme.error)
                            failure?.let{LayoutFailureNotice(it.first,it.second,displayPageNumber(pages,it.first,multiple),multiple,index,available,{i->index=i},
                                if(rules.mode==PrintMode.CUSTOM_SIZE&&rules.basis==CustomBasis.BOTH){{customW=customH.also{customH=customW}}}else null,
                                if(rules.mode==PrintMode.ORIGINAL_SIZE){{i->index=i;showSize=true}}else null,
                                if(rules.mode==PrintMode.CUSTOM_SIZE&&rules.basis==CustomBasis.BOTH){{customW.toDoubleOrNull()?.let{w->it.second.pixelAspect?.let{a->customH=format(w/a)}}}}else null,
                                if(rules.mode==PrintMode.CUSTOM_SIZE&&rules.basis==CustomBasis.BOTH){{customH.toDoubleOrNull()?.let{h->it.second.pixelAspect?.let{a->customW=format(h*a)}}}}else null)}
                            HorizontalDivider()
                            val position=if(manual)stringResource(R.string.output_manual) else stringResource(R.string.output_center)
                            val marginSummary=if(separate)stringResource(R.string.output_individual) else "$left mm"
                            Disclosure(stringResource(R.string.output_more),more,available,"output-more","$position · $marginSummary"){more=!more}
                            if(more){
                                PrintSwitch(stringResource(R.string.output_manual),manual,available,"output-manual"){
                                    manual=it
                                    if(!it)update(rules.copy(horizontal=.5,vertical=.5))
                                }
                                if(manual){
                                    Text(stringResource(R.string.output_position),style=MaterialTheme.typography.titleMedium)
                                    Text(stringResource(R.string.output_horizontal)+" ${(rules.horizontal*100).roundToInt()}%")
                                    Slider(rules.horizontal.toFloat(),{update(rules.copy(horizontal=it.toDouble()))},enabled=available)
                                    Text(stringResource(R.string.output_vertical)+" ${(rules.vertical*100).roundToInt()}%")
                                    Slider(rules.vertical.toFloat(),{update(rules.copy(vertical=it.toDouble()))},enabled=available)
                                }
                                PrintSwitch(stringResource(R.string.output_individual),separate,available,"output-separate"){
                                    separate=it
                                    if(!it){right=left;top=left;bottom=left}
                                }
                                if(!separate){
                                    NumberField(left,{left=it;right=it;top=it;bottom=it},stringResource(R.string.output_uniform),
                                        Modifier.fillMaxWidth().testTag("output-margin"),min=0.0,max=1000.0,enabled=available)
                                }else{
                                    NumberFieldPair { field ->
                                        NumberField(left,{left=it},stringResource(R.string.output_left),field,min=0.0,max=1000.0,enabled=available)
                                        NumberField(right,{right=it},stringResource(R.string.output_right),field,min=0.0,max=1000.0,enabled=available)
                                    }
                                    NumberFieldPair { field ->
                                        NumberField(top,{top=it},stringResource(R.string.output_top),field,min=0.0,max=1000.0,enabled=available)
                                        NumberField(bottom,{bottom=it},stringResource(R.string.output_bottom),field,min=0.0,max=1000.0,enabled=available)
                                    }
                                }
                                PrintSwitch(stringResource(R.string.output_guides),guide,available,"output-guides"){guide=it}
                                Text(stringResource(R.string.output_driver_warning),style=MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }
}

/** Names the failing page and the real deviation; offers jump/swap/fix shortcuts for aspect mismatches. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LayoutFailureNotice(pageIndex:Int,e:LayoutException,displayNumber:Int,multiple:Boolean,current:Int,enabled:Boolean,goTo:(Int)->Unit,
    swapCustom:(()->Unit)?,fixOriginal:((Int)->Unit)?,heightFromWidth:(()->Unit)?=null,widthFromHeight:(()->Unit)?=null){
    val aspectKnown=e.problem==LayoutProblem.ASPECT_MISMATCH&&e.pixelAspect!=null&&e.targetAspect!=null
    val message=if(aspectKnown){
        val dev=checkNotNull(e.deviation)*100
        if(e.swapExplains)stringResource(R.string.output_swap_page_error,displayNumber,e.pixelAspect,e.targetAspect)
        else stringResource(R.string.output_aspect_page_error,displayNumber,e.pixelAspect,e.targetAspect,dev)
    }else stringResource(problemLabel(e.problem))
    val showGoTo=pageIndex!=current
    val showSwap=aspectKnown&&e.swapExplains&&swapCustom!=null
    val showHfw=aspectKnown&&heightFromWidth!=null
    val showWfh=aspectKnown&&widthFromHeight!=null
    val showFixOrig=e.problem==LayoutProblem.ASPECT_MISMATCH&&fixOriginal!=null
    Column{
        Text(message,color=MaterialTheme.colorScheme.error,modifier=Modifier.testTag("output-layout-error"))
        if(aspectKnown&&multiple)Text(stringResource(R.string.output_merged_page_note),style=MaterialTheme.typography.bodySmall)
        if(showGoTo||showSwap||showHfw||showWfh||showFixOrig){
            FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                if(showGoTo)TextButton(enabled=enabled,onClick={goTo(pageIndex)}){Text(stringResource(R.string.output_go_to_page))}
                if(showSwap)TextButton(enabled=enabled,onClick=swapCustom,modifier=Modifier.testTag("output-swap-size")){Text(stringResource(R.string.output_rotate_paper))}
                if(showHfw)TextButton(enabled=enabled,onClick=heightFromWidth,modifier=Modifier.testTag("output-height-from-width")){Text(stringResource(R.string.output_fix_height_by_width))}
                if(showWfh)TextButton(enabled=enabled,onClick=widthFromHeight,modifier=Modifier.testTag("output-width-from-height")){Text(stringResource(R.string.output_fix_width_by_height))}
                if(showFixOrig)TextButton(enabled=enabled,onClick={fixOriginal(pageIndex)},modifier=Modifier.testTag("output-fix-original")){Text(stringResource(R.string.output_fix_original_size))}
            }
        }
    }
}

internal data class SheetCorrection(val pageNumber:Int,val correction:Double)

/** Collects signed aspect corrections on the sheet containing [index], using original page numbers for single-doc output or merged sequence numbers when [multiple] is true. */
internal fun sheetCorrections(pages:List<OutputPage>,index:Int,multiple:Boolean=false,system:Margins=Margins(0.0,0.0,0.0,0.0)):List<SheetCorrection>{
    if(index !in pages.indices)return emptyList()
    val perSheet=pages[index].rules.perSheet.count
    val sheetStart=(index/perSheet)*perSheet
    val sheetEnd=minOf(pages.size,sheetStart+perSheet)
    return (sheetStart until sheetEnd).mapNotNull{i->
        runCatching{SheetLayout.placement(pages,i,system).correction}.getOrNull()?.let{SheetCorrection(displayPageNumber(pages,i,multiple),it)}
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SheetCorrectionNotice(corrections:List<SheetCorrection>,multiple:Boolean){
    Column(Modifier.fillMaxWidth().testTag("output-corrected"),verticalArrangement=Arrangement.spacedBy(2.dp)){
        Text(stringResource(if(multiple)R.string.output_corrected_sheet_title_merged else R.string.output_corrected_sheet_title),style=MaterialTheme.typography.bodySmall)
        FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp),verticalArrangement=Arrangement.spacedBy(2.dp)){
            corrections.forEach{item->
                Text(stringResource(R.string.output_corrected_page_ratio,item.pageNumber,item.correction*100),
                    style=MaterialTheme.typography.bodySmall,modifier=Modifier.testTag("output-corrected-page-${item.pageNumber}"))
            }
        }
    }
}

private class PreviewItem(val bitmap:Bitmap?,val placement:Placement?)

/** N-up preview: the whole sheet with every cell of the current group; guides and cut lines match the PDF. */
@Composable private fun SheetPreview(paper:MmSize,items:List<PreviewItem>,grid:SheetGrid?,dividers:Boolean,guide:Boolean,height:Dp){
    Box(Modifier.fillMaxWidth().height(height).testTag("output-preview").background(Color(0xFF383838)).padding(10.dp),contentAlignment=Alignment.Center){
        Canvas(Modifier.fillMaxSize()){
            val scale=minOf(size.width/paper.width,size.height/paper.height).toFloat()
            val origin=Offset((size.width-paper.width.toFloat()*scale)/2,(size.height-paper.height.toFloat()*scale)/2)
            fun x(mm:Double)=origin.x+mm.toFloat()*scale
            fun y(mm:Double)=origin.y+mm.toFloat()*scale
            drawRect(Color.White,origin,Size(paper.width.toFloat()*scale,paper.height.toFloat()*scale))
            items.forEach{item->
                val image=item.bitmap?.asImageBitmap();val pl=item.placement
                if(image!=null&&pl!=null){
                    val r=pl.image;val c=pl.safe
                    clipRect(x(c.left),y(c.top),x(c.right),y(c.bottom)){
                        drawImage(image,dstOffset=IntOffset(x(r.left).roundToInt(),y(r.top).roundToInt()),
                            dstSize=IntSize((r.width*scale).roundToInt().coerceAtLeast(1),(r.height*scale).roundToInt().coerceAtLeast(1)))
                    }
                }
            }
            if(guide)grid?.rects?.forEach{c->drawRect(Color(0xFF67558D),Offset(x(c.left),y(c.top)),Size(c.width.toFloat()*scale,c.height.toFloat()*scale),
                style=Stroke(1.dp.toPx(),pathEffect=PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(),4.dp.toPx()))))}
            if(dividers&&grid!=null)grid.dividers.forEach{drawLine(Color.Gray,Offset(x(it.left),y(it.top)),Offset(x(it.right),y(it.bottom)),1f)}
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PagesPerSheetSelector(selected:PagesPerSheet,enabled:Boolean,choose:(PagesPerSheet)->Unit){
    Column{
        Text(stringResource(R.string.output_pages_per_sheet),style=MaterialTheme.typography.titleSmall)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()){
            PagesPerSheet.entries.forEachIndexed{i,n->
                SegmentedButton(selected=selected==n,onClick={choose(n)},shape=SegmentedButtonDefaults.itemShape(i,PagesPerSheet.entries.size),
                    enabled=enabled,modifier=Modifier.testTag("output-nup-${n.name}")){Text(n.count.toString())}
            }
        }
    }
}

internal fun startPrint(activity:Activity,name:String,exporter:PdfExporter,rules:LayoutRules,pages:List<OutputPage>){
    val manager=activity.getSystemService(PrintManager::class.java)
    manager.print(name,ScanPrintAdapter(activity,name,exporter,pages,
        if(pages.isEmpty())rules else null,::problemLabel),ScanPrintAdapter.attributes(rules.paper))
}

internal suspend fun copyToUri(activity:Activity,file:File,uri:Uri)=withContext(Dispatchers.IO){
    require(file.isFile)
    // The generated file is complete before opening the external destination. SAF provider writes are not atomic.
    file.inputStream().use{input->checkNotNull(activity.contentResolver.openOutputStream(uri,"wt")).use{out->
        val buffer=ByteArray(64*1024)
        while(true){ensureActive();val count=input.read(buffer);if(count<0)break;out.write(buffer,0,count)}
    }}
}

@Composable private fun LayoutPreview(bitmap:Bitmap?,paper:MmSize,placement:Placement?,guide:Boolean,height:Dp){
    val image=bitmap?.asImageBitmap()
    Box(Modifier.fillMaxWidth().height(height).testTag("output-preview").background(Color(0xFF383838)).padding(10.dp),contentAlignment=Alignment.Center){
        Canvas(Modifier.fillMaxSize()){
            val scale=minOf(size.width/paper.width,size.height/paper.height).toFloat()
            val origin=Offset((size.width-paper.width.toFloat()*scale)/2,(size.height-paper.height.toFloat()*scale)/2)
            fun x(mm:Double)=origin.x+mm.toFloat()*scale
            fun y(mm:Double)=origin.y+mm.toFloat()*scale
            val safe=placement?.safe;val r=placement?.image
            drawRect(Color.White,origin,Size(paper.width.toFloat()*scale,paper.height.toFloat()*scale))
            if(image!=null&&placement!=null&&safe!=null&&r!=null){
                val clip=if(placement.clip)safe else MmRect(0.0,0.0,paper.width,paper.height)
                clipRect(x(clip.left),y(clip.top),x(clip.right),y(clip.bottom)){
                    drawImage(image,dstOffset=IntOffset(x(r.left).roundToInt(),y(r.top).roundToInt()),
                        dstSize=IntSize((r.width*scale).roundToInt().coerceAtLeast(1),(r.height*scale).roundToInt().coerceAtLeast(1)))
                }
            }
            if(guide&&safe!=null&&safe.width>0&&safe.height>0)drawRect(Color(0xFF67558D),Offset(x(safe.left),y(safe.top)),
                Size(safe.width.toFloat()*scale,safe.height.toFloat()*scale),style=Stroke(1.dp.toPx(),pathEffect=PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(),4.dp.toPx()))))
        }
    }
}

@Composable
internal fun OutputRadio(label:String,selected:Boolean,enabled:Boolean=true,onClick:()->Unit){
    Row(Modifier.fillMaxWidth().heightIn(min=48.dp).selectable(selected=selected,enabled=enabled,role=Role.RadioButton,onClick=onClick),
        verticalAlignment=Alignment.CenterVertically){
        RadioButton(selected=selected,onClick=null,enabled=enabled)
        Spacer(Modifier.width(12.dp));Text(label)
    }
}

internal fun matchingPaper(w:String,h:String):Paper? = Paper.entries.firstOrNull{p->
    (w.toDoubleOrNull()==p.mm.width&&h.toDoubleOrNull()==p.mm.height)||
    (w.toDoubleOrNull()==p.mm.height&&h.toDoubleOrNull()==p.mm.width)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PaperFields(w:String,h:String,change:(String,String)->Unit,enabled:Boolean=true,
    custom:Boolean=false,onCustomChange:(Boolean)->Unit={},allowCustom:Boolean=true,compact:Boolean=false){
    var expanded by remember{mutableStateOf(false)}
    val landscape=(w.toDoubleOrNull()?:0.0)>(h.toDoubleOrNull()?:0.0)
    val paper=matchingPaper(w,h)
    val selector: @Composable () -> Unit = {
        Box{
            OutlinedButton(enabled=enabled,onClick={expanded=true},modifier=Modifier.fillMaxWidth().testTag("paper-selector"),
                contentPadding=if(compact)PaddingValues(horizontal=6.dp) else ButtonDefaults.ContentPadding){
                Text(if(custom)stringResource(R.string.output_custom_paper) else paper?.name?.replace('_',' ')?:stringResource(R.string.output_standard_paper))
                if(!compact){Spacer(Modifier.weight(1f));Text("$w × $h mm")}
                else ScanGlyph(ScanIcon.NEXT)
            }
            DropdownMenu(expanded=expanded,onDismissRequest={expanded=false}){
                Paper.entries.forEach{p->DropdownMenuItem(text={Text(p.name.replace('_',' '))},onClick={
                    val mm=if(landscape)p.mm.landscape() else p.mm
                    change(mm.width.toString(),mm.height.toString());onCustomChange(false);expanded=false
                })}
                if(allowCustom)DropdownMenuItem(text={Text(stringResource(R.string.output_custom_paper))},onClick={onCustomChange(true);expanded=false})
            }
        }
    }
    val direction: @Composable () -> Unit = {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()){
            SegmentedButton(selected=!landscape,onClick={if(landscape)change(h,w)},shape=SegmentedButtonDefaults.itemShape(0,2),enabled=enabled){Text(stringResource(R.string.output_portrait))}
            SegmentedButton(selected=landscape,onClick={if(!landscape)change(h,w)},shape=SegmentedButtonDefaults.itemShape(1,2),enabled=enabled){Text(stringResource(R.string.output_landscape))}
        }
    }
    if(compact){
        BoxWithConstraints(Modifier.fillMaxWidth()){
            if(maxWidth>=320.dp && LocalDensity.current.fontScale<=1.15f){
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    Box(Modifier.weight(.38f)){selector()}
                    Box(Modifier.weight(.62f)){direction()}
                }
            }else Column{selector();direction()}
        }
    }else{selector();direction()}
    if(custom&&allowCustom)NumberFieldPair { field ->
        NumberField(w,{change(it,h)},stringResource(R.string.output_width),field.testTag("paper-custom-width"),enabled=enabled)
        NumberField(h,{change(w,it)},stringResource(R.string.output_height),field.testTag("paper-custom-height"),enabled=enabled)
    }
}

private fun Margins.uniform()=left==right && left==top && left==bottom

@Composable
private fun PrintSwitch(label:String,checked:Boolean,enabled:Boolean,tag:String,change:(Boolean)->Unit){
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
        Text(label,Modifier.weight(1f))
        Switch(checked=checked,onCheckedChange=change,enabled=enabled,modifier=Modifier.testTag(tag))
    }
}

@Composable
private fun Disclosure(label:String,expanded:Boolean,enabled:Boolean,tag:String,summary:String?=null,toggle:()->Unit){
    Row(Modifier.fillMaxWidth().heightIn(min=48.dp).testTag(tag)
        .clickable(enabled=enabled,role=Role.Button,onClick=toggle).padding(vertical=6.dp),
        horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically){
        Text(label,Modifier.weight(1f),style=MaterialTheme.typography.titleSmall)
        if(summary!=null)Text(summary,Modifier.weight(1f),style=MaterialTheme.typography.bodySmall,
            color=MaterialTheme.colorScheme.onSurfaceVariant)
        Text(if(expanded)"−" else "+",style=MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun PrintModes(selected:PrintMode,enabled:Boolean,choose:(PrintMode)->Unit){
    val modes=listOf(PrintMode.FIT,PrintMode.FILL,PrintMode.ORIGINAL_SIZE,PrintMode.CUSTOM_SIZE)
    BoxWithConstraints(Modifier.fillMaxWidth()){
        val scale=LocalDensity.current.fontScale
        val columns=when {
            maxWidth>=320.dp*scale -> 4
            maxWidth>=210.dp*scale -> 2
            else -> 1
        }
        Column(Modifier.fillMaxWidth().selectableGroup(),verticalArrangement=Arrangement.spacedBy(4.dp)){
            modes.chunked(columns).forEach{group->
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(4.dp)){
                    group.forEach{mode->
                        val active=selected==mode
                        Surface(modifier=Modifier.weight(1f),shape=MaterialTheme.shapes.medium,
                            color=if(active)MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                            border=if(active)androidx.compose.foundation.BorderStroke(1.dp,MaterialTheme.colorScheme.primary) else null){
                            Box(Modifier.fillMaxWidth().heightIn(min=48.dp).testTag("output-mode-${mode.name}")
                                .selectable(selected=active,enabled=enabled,role=Role.RadioButton,onClick={choose(mode)})
                                .padding(4.dp),contentAlignment=Alignment.Center){
                                Text(stringResource(modeLabel(mode)),style=MaterialTheme.typography.labelLarge,
                                    textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                            }
                        }
                    }
                }
            }
        }
    }
}
