package com.kitsunescan.feature.output

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.print.PrintManager
import androidx.activity.compose.BackHandler
import androidx.navigation3.runtime.NavEntry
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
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
    LayoutProblem.PAPER_OVERFLOW->R.string.output_share_crop
    LayoutProblem.PAPER_CHANGED->R.string.output_paper_changed
}
private enum class PdfAction { PRINT, SAVE, SHARE }

private enum class ExportType(val mime:String,val extension:String,val titleRes:Int){
    PDF("application/pdf","pdf",R.string.output_progress_export_pdf),
    PNG("image/png","png",R.string.output_progress_export_image),
    ZIP("application/zip","zip",R.string.output_progress_export_zip)
}

// The keyboard overlaps the bottom bar. Reserve only the portion above Scaffold's padding.
internal fun Modifier.outputInsets(bars: PaddingValues, keyboard: WindowInsets): Modifier =
    padding(bars).consumeWindowInsets(bars).windowInsetsPadding(keyboard)

internal class OutputSession(
    val document: DocumentRow,
    val selected: Set<String>?,
    val printFirst: Boolean,
    val documentIds: List<String>?
) {
    // The outer stack and toolbar must apply the same live export guards.
    var back: () -> Unit = {}
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OutputScreen(activity:Activity,data:ScanData,session:OutputSession,close:()->Unit){
    val document=session.document
    val selected=session.selected
    val printFirst=session.printFirst
    val documentIds=session.documentIds
    val prefs=data.outputPreferences
    val scope=rememberCoroutineScope()
    val exporter=remember(data){NativePdfExporter(data.renderer)}
    var snapshots by remember{mutableStateOf<List<RenderSnapshot>>(emptyList())}
    var loading by remember{mutableStateOf(true)}
    val controller:OutputExportController=viewModel(key="output-export-${document.id}")
    val exportState by controller.state.collectAsStateWithLifecycle()
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsStateWithLifecycle()
    var savingMetadata by remember{mutableStateOf(false)}
    val working=savingMetadata||exportState.busy
    var error by remember{mutableStateOf<String?>(null)}
    var status by remember{mutableStateOf<String?>(null)}
    var rulesJson by rememberSaveable{mutableStateOf(OutputPreferences.encode(
        prefs.presets().firstOrNull{it.name==prefs.defaultPreset()}?.rules?:LayoutRules(basis=CustomBasis.LONG_EDGE,autoOrientation=true)))}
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
    val onPaper=rules.originalOnPaper
    val missingCount=if(onPaper)snapshots.count{it.geometry.physicalWidthMm==null} else 0
    val useMargins=!onPaper || missingCount>0
    val validRules=runCatching{
        rules.copy(paper=MmSize(paperW.toDouble(),paperH.toDouble()),
            custom=if(rules.mode==PrintMode.CUSTOM_SIZE&&rules.basis==CustomBasis.BOTH)MmSize(customW.toDouble(),customH.toDouble())else rules.custom,
            length=if(rules.mode==PrintMode.CUSTOM_SIZE&&rules.basis!=CustomBasis.BOTH)customLen.toDouble()else rules.length,
            gutter=if(rules.perSheet!=PagesPerSheet.ONE)gutter.toDouble()else rules.gutter,
            margins=runCatching{Margins(left.toDouble(),top.toDouble(),right.toDouble(),bottom.toDouble())}
                .getOrElse{if(!useMargins)rules.margins else throw it})
    }.getOrNull()

    val multiple = documentIds != null && documentIds.size > 1
    LaunchedEffect(document.id,selected,documentIds){
        try{snapshots=if(documentIds==null)data.documents.outputSnapshots(document.id,selected) else data.documents.outputDocumentSnapshots(documentIds);index=index.coerceIn(0,snapshots.lastIndex.coerceAtLeast(0))}
        catch(e:CancellationException){throw e}catch(e:Exception){error=e.message?:failed}
        finally{loading=false}
    }
    val page=snapshots.getOrNull(index)
    val mock=snapshots.any{it.restoration?.actualBackend=="MOCK"}
    // Preview may show the part beyond the paper. Only pass consent to an output job
    // for the exact layout and snapshots that the user reviewed.
    var cropConfirmed by remember(validRules,snapshots){mutableStateOf(false)}
    val pages=validRules?.let{r->snapshots.map{OutputPage(it,r,allowPaperCrop=cropConfirmed)}}.orEmpty()
    val previewPages=if(onPaper)pages.map{it.copy(allowPaperCrop=true,allowFitMissing=true)} else pages
    var pending by remember(pages){mutableStateOf<PdfAction?>(null)}
    val clippedPages=mutableListOf<Int>()
    val failure=previewPages.indices.firstNotNullOfOrNull{i->
        try{
            val placement=SheetLayout.placement(previewPages,i)
            if(onPaper && placement.clip)clippedPages.add(i)
            null
        }catch(e:LayoutException){i to e}catch(_:IllegalArgumentException){i to LayoutException(LayoutProblem.UNKNOWN_SIZE)}
    }
    val needsCrop=failure==null && clippedPages.isNotEmpty()
    val canLayout=!loading&&!working&&pages.isNotEmpty()&&failure==null&&!mock&&validRules!=null&&
        (!needsCrop||cropConfirmed)
    val nup=validRules?.perSheet?.count?:1
    var preview by remember{mutableStateOf<Bitmap?>(null)}
    // Keep the export preview available while a print entry covers it.
    val needsPreview = !printFirst || nup == 1
    LaunchedEffect(page?.revision?.id,needsPreview){
        preview=null
        if(page!=null&&needsPreview)try{preview=data.renderer.render(page,RenderSpec(maxEdge=960))}
        catch(e:CancellationException){throw e}catch(_:Exception){error=failed}
    }
    LaunchedEffect(exportState.status,exportState.error){
        val (nextStatus,nextError)=controller.consumeMessages()
        if(nextStatus!=null)status=nextStatus
        if(nextError!=null)error=nextError
    }
    fun handleSaveResult(uri:Uri?,type:ExportType){
        val path=stagedPath
        stagedPath=null
        if(uri!=null&&path!=null){
            error=null;status=null
            controller.startSafCopy(activity,File(path),uri,type.titleRes)
        }else if(path!=null){
            File(path).delete()
            status=cancelled
        }
    }
    val createPdf=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")){uri->
        handleSaveResult(uri,ExportType.PDF)
    }
    val createPng=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")){uri->
        handleSaveResult(uri,ExportType.PNG)
    }
    val createZip=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")){uri->
        handleSaveResult(uri,ExportType.ZIP)
    }
    LaunchedEffect(exportState.pendingHandoff,lifecycleState){
        if(lifecycleState!=Lifecycle.State.RESUMED)return@LaunchedEffect
        val handoff=controller.consumeHandoff()?:return@LaunchedEffect
        when(handoff){
            is OutputHandoff.ShareFile->{
                try{
                    val uri=FileProvider.getUriForFile(activity,activity.packageName+".camera",handoff.file)
                    val intent=Intent(Intent.ACTION_SEND).apply{
                        setType(handoff.mime);putExtra(Intent.EXTRA_STREAM,uri)
                        clipData=android.content.ClipData.newRawUri(handoff.file.name,uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    activity.startShareChooser(intent)
                }catch(e:Exception){
                    handoff.file.delete()
                    error=e.message?:failed
                }
            }
            is OutputHandoff.SavePicker->{
                stagedPath=handoff.file.absolutePath
                try{
                    when(handoff.extension){
                        ExportType.PDF.extension->createPdf.launch(handoff.file.name)
                        ExportType.PNG.extension->createPng.launch(handoff.file.name)
                        ExportType.ZIP.extension->createZip.launch(handoff.file.name)
                        else->error("Unsupported export extension: ${handoff.extension}")
                    }
                }catch(e:Exception){
                    stagedPath=null
                    handoff.file.delete()
                    error=e.message?:failed
                }
            }
        }
    }
    fun prepare(type:ExportType,share:Boolean=false,output:List<OutputPage> = pages){
        if(working||stagedPath!=null||mock||snapshots.isEmpty()||(type==ExportType.PDF&&!canLayout))return
        error=null;status=null
        val safeName=safeOutputName(filename)
        val exportPages=if(type==ExportType.PDF) output else snapshots.map{OutputPage(it,validRules?:LayoutRules())}
        val titleRes=if(share)R.string.output_progress_prepare_share else type.titleRes
        controller.startDocumentExport(
            appContext=activity,
            renderer=data.renderer,
            titleRes=titleRes,
            safeName=safeName,
            mime=type.mime,
            extension=type.extension,
            isPdf=type==ExportType.PDF,
            pages=exportPages,
            multiple=multiple,
            share=share
        )
    }
    fun requestPdf(action:PdfAction,confirmed:Boolean=false){
        if(!canLayout||stagedPath!=null)return
        val actual=validRules?:return
        if(missingCount>0 && !confirmed){
            pending=action
            return
        }
        val output=if(confirmed)pages.map{it.copy(allowFitMissing=true)} else pages
        if(action!=PdfAction.PRINT){
            prepare(ExportType.PDF,action==PdfAction.SHARE,output)
            return
        }
        try{
            startPrint(activity,if(multiple)"KitsuneScan" else document.name,exporter,actual,output)
        }catch(e:Exception){error=e.message?:failed}
    }
    fun back(){
        if(!savingMetadata&&!controller.state.value.busy&&stagedPath==null){
            if(tab==1&&!printFirst)tab=0 else {
                controller.clearIfIdle()
                close()
            }
        }
    }
    SideEffect { session.back = ::back }
    DisposableEffect(session) { onDispose { session.back = {} } }
    pending?.let { action ->
        AlertDialog(
            onDismissRequest={pending=null},
            title={Text(stringResource(R.string.output_missing_title))},
            text={Text(stringResource(R.string.output_missing_message,missingCount))},
            dismissButton={TextButton(onClick={pending=null},modifier=Modifier.testTag("output-fit-cancel")){
                Text(stringResource(R.string.cancel))
            }},
            confirmButton={TextButton(enabled=canLayout && stagedPath==null,onClick={
                pending=null
                requestPdf(action,confirmed=true)
            },modifier=Modifier.testTag("output-fit-confirm")){
                Text(stringResource(if(action==PdfAction.PRINT)R.string.output_continue_print else R.string.output_continue_export))
            }}
        )
    }
    exportState.progress?.let{progressState->
        OutputProgressDialog(state=progressState,onCancel=controller::cancel)
    }
    if(showSize && page!=null) PhysicalSizeDialog(
        page.geometry.physicalWidthMm?.let{MmSize(it,checkNotNull(page.geometry.physicalHeightMm))}
            ?:validRules?.paper?.let{SizeOrientation.matching(it,page.geometry.width,page.geometry.height)},
        page.geometry.width.toDouble()/page.geometry.height,stringResource(R.string.output_original_size),{showSize=false}){size->
        showSize=false;savingMetadata=true;error=null
        scope.launch{
            try{
                data.documents.setPhysicalSizes(page.page.documentId,mapOf(page.page.id to page.revision.id),size,false)
                snapshots=if(documentIds==null)data.documents.outputSnapshots(document.id,selected) else data.documents.outputDocumentSnapshots(documentIds)
            }catch(e:CancellationException){throw e}catch(e:Exception){error=e.message?:failed}
            finally{savingMetadata=false}
        }
    }
    if(showBatchSize)PhysicalSizeDialog(null,null,stringResource(R.string.output_batch_size),{showBatchSize=false},
        snapshots.filter{!batchUnknownOnly||it.geometry.physicalWidthMm==null}.map{it.geometry.width.toDouble()/it.geometry.height}){size->
        showBatchSize=false
        savingMetadata=true;error=null
        val expected=snapshots.associate{it.page.id to it.revision.id}
        scope.launch{
            try{
                data.documents.setPhysicalSizes(document.id,expected,size,batchUnknownOnly)
                snapshots=data.documents.outputSnapshots(document.id,selected)
            }catch(e:CancellationException){throw e}catch(e:Exception){error=e.message?:failed}
            finally{savingMetadata=false}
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
    val render: @Composable (Boolean) -> Unit = { printing ->
        val sheetStart=(index/nup)*nup
        var sheetBitmaps by remember{mutableStateOf<List<Bitmap?>>(emptyList())}
        val sheetKey=snapshots.drop(sheetStart).take(nup).map{it.revision.id}
        LaunchedEffect(sheetKey,nup){
            sheetBitmaps=emptyList()
            if(nup>1&&printing)try{sheetBitmaps=snapshots.drop(sheetStart).take(nup).map{data.renderer.render(it,RenderSpec(maxEdge=640))}}
            catch(e:CancellationException){throw e}catch(_:Exception){error=failed}
        }
        Scaffold(topBar={ScanTopBar(
            title={Text(stringResource(if(!printing)R.string.output_export else R.string.output_print_layout))},
            navigationIcon={ScanIconButton(ScanIcon.BACK,stringResource(R.string.back),{back()},modifier=Modifier.testTag("output-back"),enabled=available||(!working&&stagedPath==null))},
            actions={if(printing)ScanIconButton(ScanIcon.BOOKMARK,stringResource(R.string.output_presets),{showPresets=true},enabled=available)}
        )},bottomBar={
            Surface(tonalElevation=3.dp){
                Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp),horizontalArrangement=Arrangement.spacedBy(12.dp)){
                    if(!printing){
                        OutlinedButton(onClick={if(currentType==ExportType.PDF)requestPdf(PdfAction.SHARE) else prepare(currentType,true)},enabled=canExport,modifier=Modifier.weight(1f).testTag("output-share")){Text(stringResource(R.string.output_share))}
                        Button(onClick={if(currentType==ExportType.PDF)requestPdf(PdfAction.SAVE) else prepare(currentType)},enabled=canExport,modifier=Modifier.weight(1f).testTag("output-save")){Text(stringResource(R.string.save))}
                    }else{
                        OutlinedButton(onClick={requestPdf(PdfAction.SAVE)},enabled=canLayout&&stagedPath==null,modifier=Modifier.weight(1f).testTag("output-save-pdf")){Text(stringResource(R.string.output_pdf))}
                        Button(onClick={requestPdf(PdfAction.PRINT)},enabled=canLayout&&stagedPath==null,modifier=Modifier.weight(1f).testTag("output-print")){ScanGlyph(ScanIcon.PRINT);Spacer(Modifier.width(8.dp));Text(stringResource(R.string.output_print))}
                    }
                }
            }
        }){padding->
            BoxWithConstraints(Modifier.fillMaxSize().outputInsets(padding, WindowInsets.ime).padding(horizontal=16.dp)){
                val pinPreview=printing && maxHeight>=384.dp
                val previewHeight=(maxHeight*.40f).coerceIn(144.dp,280.dp)
                val pagePlacement=runCatching{if(index in previewPages.indices)SheetLayout.placement(previewPages,index) else null}.getOrNull()
                val previewPanel: @Composable () -> Unit = {
                    if(page!=null && printing){
                        val placement=pagePlacement
                        if(validRules!=null){
                            if(nup>1)SheetPreview(validRules.paper,
                                (sheetStart until minOf(pages.size,sheetStart+nup)).map{i->PreviewItem(sheetBitmaps.getOrNull(i-sheetStart),runCatching{SheetLayout.placement(pages,i)}.getOrNull())},
                                runCatching{SheetLayout.grid(validRules)}.getOrNull(),validRules.dividers,guide,previewHeight)
                            else if(placement!=null)LayoutPreview(preview,validRules.paper,placement,guide&&(!onPaper||previewPages[index].usesFit),previewHeight,onPaper&&placement.clip)
                            else Box(Modifier.fillMaxWidth().height(previewHeight).testTag("output-preview"),
                                contentAlignment=Alignment.Center){
                                Text(stringResource(R.string.output_preview_invalid),color=MaterialTheme.colorScheme.error)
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
                            if(onPaper && (printing || type==ExportType.PDF)){
                                if(missingCount>0)Text(stringResource(R.string.output_missing_message,missingCount),
                                    style=MaterialTheme.typography.bodySmall,modifier=Modifier.testTag("output-fit-note"))
                                if(printing && missingCount<snapshots.size)Text(stringResource(R.string.output_original_paper_note),
                                    style=MaterialTheme.typography.bodySmall,modifier=Modifier.testTag("output-paper-note"))
                                if(needsCrop){
                                    val first=clippedPages.first()
                                    Text(stringResource(R.string.output_crop_warning,clippedPages.size,
                                        displayPageNumber(pages,first,multiple)),color=MaterialTheme.colorScheme.error)
                                    if(multiple)Text(stringResource(R.string.output_merged_page_note),style=MaterialTheme.typography.bodySmall)
                                    if(!printing || index !in clippedPages){
                                        TextButton(enabled=available,onClick={index=first;tab=1}){
                                            Text(stringResource(R.string.output_review_crop))
                                        }
                                    }
                                    PrintSwitch(stringResource(R.string.output_allow_crop),cropConfirmed,available,
                                        "output-allow-crop"){cropConfirmed=it}
                                }
                            }
                            val sheetNav=printing&&nup>1
                            if(sheetNav){
                                val corrections=sheetCorrections(pages,index,multiple)
                                if(corrections.isNotEmpty())SheetCorrectionNotice(corrections,multiple)
                            }else{
                                pagePlacement?.originalDeviation?.let{Text(stringResource(R.string.output_original_deviation,it*100),style=MaterialTheme.typography.bodySmall,modifier=Modifier.testTag("output-original-deviation"))}
                            }
                            val sheetTotal=(snapshots.size+nup-1)/nup
                            if(!printing||snapshots.size>1)Row(Modifier.fillMaxWidth().testTag("output-pages"),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center){
                                ScanIconButton(ScanIcon.PREVIOUS,stringResource(R.string.action_previous),{index=if(sheetNav)(index/nup-1)*nup else index-1},enabled=available&&index>=(if(sheetNav)nup else 1))
                                Text(if(sheetNav)"${index/nup+1} / $sheetTotal" else "${index+1} / ${snapshots.size}",Modifier.padding(horizontal=16.dp))
                                ScanIconButton(ScanIcon.NEXT,stringResource(R.string.action_next),{index=if(sheetNav)(index/nup+1)*nup else index+1},enabled=available&&(if(sheetNav)index/nup<sheetTotal-1 else index<snapshots.lastIndex))
                            }
                            if(!printing){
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
                                            (if(rules.autoOrientation)" · "+stringResource(R.string.output_auto_orientation) else "")+
                                            (if(rules.perSheet!=PagesPerSheet.ONE)" · "+stringResource(R.string.output_per_sheet_summary,rules.perSheet.count) else ""))
                                    failure?.let{LayoutFailureNotice(it.first,it.second,displayPageNumber(pages,it.first,multiple),multiple,index,available,{i->index=i},null,if(onPaper){{i->index=i;showSize=true}}else null)}
                                    if(validRules==null)Text(invalidFields,color=MaterialTheme.colorScheme.error)
                                }
                            }else{
                                PaperFields(paperW,paperH,{w,h->paperW=w;paperH=h},available,customPaper,{customPaper=it},compact=true,
                                    autoOrientation=rules.autoOrientation,onAutoChange={update(rules.copy(autoOrientation=it))})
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
                                if(!onPaper&&!derivedCustom&&(rules.mode==PrintMode.CUSTOM_SIZE || rules.mode==PrintMode.ORIGINAL_SIZE || more || !rules.keepAspect)){
                                    PrintSwitch(stringResource(R.string.output_aspect),rules.keepAspect,available,"output-aspect"){
                                        update(rules.copy(keepAspect=it))
                                    }
                                }
                                if(!onPaper&&!rules.keepAspect&&!derivedCustom)Text(stringResource(R.string.output_stretch_warning),color=MaterialTheme.colorScheme.error)
                                if(validRules==null)Text(invalidFields,color=MaterialTheme.colorScheme.error)
                                failure?.let{LayoutFailureNotice(it.first,it.second,displayPageNumber(pages,it.first,multiple),multiple,index,available,{i->index=i},
                                    if(rules.mode==PrintMode.CUSTOM_SIZE&&rules.basis==CustomBasis.BOTH){{customW=customH.also{customH=customW}}}else null,
                                    if(rules.mode==PrintMode.ORIGINAL_SIZE){{i->index=i;showSize=true}}else null,
                                    if(rules.mode==PrintMode.CUSTOM_SIZE&&rules.basis==CustomBasis.BOTH){{customW.toDoubleOrNull()?.let{w->it.second.pixelAspect?.let{a->customH=format(w/a)}}}}else null,
                                    if(rules.mode==PrintMode.CUSTOM_SIZE&&rules.basis==CustomBasis.BOTH){{customH.toDoubleOrNull()?.let{h->it.second.pixelAspect?.let{a->customW=format(h*a)}}}}else null)}
                                HorizontalDivider()
                                val position=if(manual)stringResource(R.string.output_manual) else stringResource(R.string.output_center)
                                val marginSummary=if(separate)stringResource(R.string.output_individual) else "$left mm"
                                Disclosure(stringResource(R.string.output_more),more,available,"output-more",if(!useMargins)position else "$position · $marginSummary"){more=!more}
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
                                    if(useMargins){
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
                        }
                        Spacer(Modifier.height(12.dp))
                    }
                }
            }
        }
    }

    // Both destinations share one controller, Activity Result registration and edit state.
    val stack = when {
        printFirst -> listOf("print")
        tab == 1 -> listOf("export", "print")
        else -> listOf("export")
    }
    // A retained NavEntry may have been created before snapshots were loaded.
    // Read the latest page, layout and enabled flags without recreating the entry.
    val currentRenderer by rememberUpdatedState(render)
    val pop by rememberUpdatedState { back() }
    ScanPageDisplay(stack, { pop() }) { route ->
        NavEntry(route) { currentRenderer(route == "print") }
    }
    BackHandler(enabled = working || stagedPath != null) { }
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
        else stringResource(if(fixOriginal!=null)R.string.output_original_mismatch else R.string.output_aspect_page_error,displayNumber,e.pixelAspect,e.targetAspect,dev)
    }else stringResource(problemLabel(e.problem))
    val showGoTo=pageIndex!=current
    val showSwap=aspectKnown&&e.swapExplains&&swapCustom!=null
    val showHfw=aspectKnown&&heightFromWidth!=null
    val showWfh=aspectKnown&&widthFromHeight!=null
    val showFixOrig=(aspectKnown||e.problem==LayoutProblem.UNKNOWN_SIZE)&&fixOriginal!=null
    Column{
        Text(message,color=MaterialTheme.colorScheme.error,modifier=Modifier.testTag("output-layout-error"))
        if(aspectKnown&&multiple)Text(stringResource(R.string.output_merged_page_note),style=MaterialTheme.typography.bodySmall)
        if(showGoTo||showSwap||showHfw||showWfh||showFixOrig){
            FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                if(showGoTo)TextButton(enabled=enabled,onClick={goTo(pageIndex)}){Text(stringResource(R.string.output_go_to_page))}
                if(showSwap)TextButton(enabled=enabled,onClick=swapCustom,modifier=Modifier.testTag("output-swap-size")){Text(stringResource(R.string.output_rotate_paper))}
                if(showHfw)TextButton(enabled=enabled,onClick=heightFromWidth,modifier=Modifier.testTag("output-height-from-width")){Text(stringResource(R.string.output_fix_height_by_width))}
                if(showWfh)TextButton(enabled=enabled,onClick=widthFromHeight,modifier=Modifier.testTag("output-width-from-height")){Text(stringResource(R.string.output_fix_width_by_height))}
                if(showFixOrig)TextButton(enabled=enabled,onClick={fixOriginal(pageIndex)},modifier=Modifier.testTag("output-fix-original")){Text(stringResource(if(aspectKnown) R.string.output_fix_original_size else R.string.output_confirm_paper))}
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

private fun DrawScope.drawPlacedImage(image:ImageBitmap,placement:Placement,left:Float,top:Float,scale:Float){
    val width=(placement.image.width*scale).roundToInt().coerceAtLeast(1)
    val height=(placement.image.height*scale).roundToInt().coerceAtLeast(1)
    val origin=IntOffset(left.roundToInt(),top.roundToInt())
    if(placement.clockwise){
        val pivot=Offset((origin.x+width).toFloat(),origin.y.toFloat())
        rotate(90f,pivot){
            drawImage(image,dstOffset=IntOffset(origin.x+width,origin.y),dstSize=IntSize(height,width))
        }
    }else drawImage(image,dstOffset=origin,dstSize=IntSize(width,height))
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
                        drawPlacedImage(image,pl,x(r.left),y(r.top),scale)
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

internal suspend fun copyToUri(activity:Activity,file:File,uri:Uri)=
    copyFileToUriSafely(activity,file,uri)

@Composable private fun LayoutPreview(bitmap:Bitmap?,paper:MmSize,placement:Placement,guide:Boolean,height:Dp,showCrop:Boolean){
    val image=bitmap?.asImageBitmap()
    Box(Modifier.fillMaxWidth().height(height).testTag("output-preview").background(Color(0xFF383838)).padding(10.dp),contentAlignment=Alignment.Center){
        Canvas(Modifier.fillMaxSize()){
            val safe=placement.safe;val r=placement.image
            val extent=if(showCrop) MmRect(minOf(0.0,r.left),minOf(0.0,r.top),
                maxOf(paper.width,r.right),maxOf(paper.height,r.bottom)) else MmRect(0.0,0.0,paper.width,paper.height)
            val scale=minOf(size.width/extent.width,size.height/extent.height).toFloat()
            fun x(mm:Double)=(size.width-extent.width.toFloat()*scale)/2+(mm-extent.left).toFloat()*scale
            fun y(mm:Double)=(size.height-extent.height.toFloat()*scale)/2+(mm-extent.top).toFloat()*scale
            val origin=Offset(x(0.0),y(0.0))
            drawRect(Color.White,origin,Size(paper.width.toFloat()*scale,paper.height.toFloat()*scale))
            if(image!=null){
                val clip=if(showCrop)extent else if(placement.clip)safe else MmRect(0.0,0.0,paper.width,paper.height)
                clipRect(x(clip.left),y(clip.top),x(clip.right),y(clip.bottom)){
                    drawPlacedImage(image,placement,x(r.left),y(r.top),scale)
                }
            }
            if(showCrop){
                clipRect(x(0.0),y(0.0),x(paper.width),y(paper.height),androidx.compose.ui.graphics.ClipOp.Difference){
                    drawRect(Color(0x99FF9800),Offset(x(r.left),y(r.top)),Size(r.width.toFloat()*scale,r.height.toFloat()*scale))
                }
                drawRect(Color.White,origin,Size(paper.width.toFloat()*scale,paper.height.toFloat()*scale),style=Stroke(1.dp.toPx()))
            }
            if(guide&&safe.width>0&&safe.height>0)drawRect(Color(0xFF67558D),Offset(x(safe.left),y(safe.top)),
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
    custom:Boolean=false,onCustomChange:(Boolean)->Unit={},allowCustom:Boolean=true,compact:Boolean=false,
    autoOrientation:Boolean=false,onAutoChange:((Boolean)->Unit)?=null){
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
            if(onAutoChange==null){
                SegmentedButton(selected=!landscape,onClick={if(landscape)change(h,w)},shape=SegmentedButtonDefaults.itemShape(0,2),enabled=enabled){Text(stringResource(R.string.output_portrait))}
                SegmentedButton(selected=landscape,onClick={if(!landscape)change(h,w)},shape=SegmentedButtonDefaults.itemShape(1,2),enabled=enabled){Text(stringResource(R.string.output_landscape))}
            }else{
                SegmentedButton(selected=autoOrientation,onClick={onAutoChange(true)},
                    shape=SegmentedButtonDefaults.itemShape(0,3),enabled=enabled,icon={},
                    modifier=Modifier.testTag("paper-auto")){Text(stringResource(R.string.output_auto_orientation))}
                SegmentedButton(selected=!autoOrientation&&!landscape,onClick={
                    onAutoChange(false)
                    if(landscape)change(h,w)
                },shape=SegmentedButtonDefaults.itemShape(1,3),enabled=enabled,icon={}){
                    Text(stringResource(R.string.output_portrait))
                }
                SegmentedButton(selected=!autoOrientation&&landscape,onClick={
                    onAutoChange(false)
                    if(!landscape)change(h,w)
                },shape=SegmentedButtonDefaults.itemShape(2,3),enabled=enabled,icon={}){
                    Text(stringResource(R.string.output_landscape))
                }
            }
        }
    }
    if(compact){
        BoxWithConstraints(Modifier.fillMaxWidth()){
            val minRowWidth=if(onAutoChange==null)320.dp else 480.dp
            if(maxWidth>=minRowWidth && LocalDensity.current.fontScale<=1.15f){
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
