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
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
private fun modeLabel(mode:PrintMode)=when(mode){
    PrintMode.ORIGINAL_SIZE->R.string.output_mode_original
    PrintMode.CUSTOM_SIZE->R.string.output_mode_custom
    PrintMode.FIT->R.string.output_mode_fit
    PrintMode.FILL->R.string.output_mode_fill
}
private fun problemLabel(problem:LayoutProblem)=when(problem){
    LayoutProblem.MARGINS->R.string.output_bad_margins
    LayoutProblem.UNKNOWN_SIZE->R.string.output_unknown_error
    LayoutProblem.ASPECT_MISMATCH->R.string.output_aspect_warning
    LayoutProblem.TOO_LARGE->R.string.output_too_large
    LayoutProblem.PAPER_CHANGED->R.string.output_paper_changed
}
private enum class ExportType(val mime:String,val extension:String){
    PDF("application/pdf","pdf"), PNG("image/png","png"), ZIP("application/zip","zip")
}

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
        prefs.presets().firstOrNull{it.name==prefs.defaultPreset()}?.rules?:LayoutRules()))}
    val rules=remember(rulesJson){OutputPreferences.decode(rulesJson)}
    fun update(value:LayoutRules){rulesJson=OutputPreferences.encode(value)}
    var paperW by rememberSaveable{mutableStateOf(rules.paper.width.toString())}
    var paperH by rememberSaveable{mutableStateOf(rules.paper.height.toString())}
    var customW by rememberSaveable{mutableStateOf(rules.custom.width.toString())}
    var customH by rememberSaveable{mutableStateOf(rules.custom.height.toString())}
    var left by rememberSaveable{mutableStateOf(rules.margins.left.toString())}
    var top by rememberSaveable{mutableStateOf(rules.margins.top.toString())}
    var right by rememberSaveable{mutableStateOf(rules.margins.right.toString())}
    var bottom by rememberSaveable{mutableStateOf(rules.margins.bottom.toString())}
    var tab by rememberSaveable{mutableIntStateOf(if(printFirst)1 else 0)}
    var index by rememberSaveable{mutableIntStateOf(0)}
    var guide by rememberSaveable{mutableStateOf(true)}
    var showDefault by rememberSaveable{mutableStateOf(false)}
    var showBatchSize by rememberSaveable{mutableStateOf(false)}
    var batchUnknownOnly by rememberSaveable{mutableStateOf(true)}
    var showPresets by rememberSaveable{mutableStateOf(false)}
    var showCalibration by rememberSaveable{mutableStateOf(false)}
    var prefsVersion by remember{mutableIntStateOf(0)}
    var stagedPath by rememberSaveable{mutableStateOf<String?>(null)}
    val failed=stringResource(R.string.output_failed)
    val saved=stringResource(R.string.output_saved)
    val cancelled=stringResource(R.string.output_cancelled)
    val mockError=stringResource(R.string.output_mock_error)
    val invalidFields=stringResource(R.string.output_invalid_fields)
    fun loadRules(value:LayoutRules){
        update(value);paperW=value.paper.width.toString();paperH=value.paper.height.toString()
        customW=value.custom.width.toString();customH=value.custom.height.toString()
        left=value.margins.left.toString();top=value.margins.top.toString();right=value.margins.right.toString();bottom=value.margins.bottom.toString()
    }
    val validRules=runCatching{
        rules.copy(paper=MmSize(paperW.toDouble(),paperH.toDouble()),
            custom=if(rules.mode==PrintMode.CUSTOM_SIZE)MmSize(customW.toDouble(),customH.toDouble())else rules.custom,
            margins=Margins(left.toDouble(),top.toDouble(),right.toDouble(),bottom.toDouble()))
    }.getOrNull()

    val multiple = documentIds != null && documentIds.size > 1
    LaunchedEffect(document.id,selected,documentIds){
        try{snapshots=if(documentIds==null)data.documents.outputSnapshots(document.id,selected) else data.documents.outputDocumentSnapshots(documentIds);index=index.coerceIn(0,snapshots.lastIndex)}
        catch(e:CancellationException){throw e}catch(e:Exception){error=e.message?:failed}
        finally{loading=false}
    }
    val page=snapshots.getOrNull(index)
    val mock=snapshots.any{it.restoration?.actualBackend=="MOCK"}
    val pages=validRules?.let{r->snapshots.map{OutputPage(it,r)}}.orEmpty()
    val layoutFailure=pages.firstNotNullOfOrNull{p->
        try{p.placement();null}catch(e:LayoutException){e.problem}catch(_:IllegalArgumentException){LayoutProblem.UNKNOWN_SIZE}
    }
    val canLayout=!loading&&!working&&pages.isNotEmpty()&&layoutFailure==null&&!mock&&validRules!=null
    var preview by remember{mutableStateOf<Bitmap?>(null)}
    LaunchedEffect(page?.revision?.id){
        preview=null
        if(page!=null)try{preview=data.renderer.render(page,RenderSpec(maxEdge=960))}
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
                catch(e:CancellationException){throw e}catch(e:Exception){error=e.message?:failed}
                finally{File(path).delete();working=false}
            }
        }else path?.let{File(it).delete()}
    }
    val createPng=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")){uri->
        val path=stagedPath;stagedPath=null
        if(uri!=null&&path!=null){
            working=true;exportJob=scope.launch{
                try{copyToUri(activity,File(path),uri);status=saved}
                catch(e:CancellationException){throw e}catch(e:Exception){error=e.message?:failed}
                finally{File(path).delete();working=false}
            }
        }else path?.let{File(it).delete()}
    }
    val createZip=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")){uri->
        val path=stagedPath;stagedPath=null
        if(uri!=null&&path!=null){
            working=true;exportJob=scope.launch{
                try{copyToUri(activity,File(path),uri);status=saved}
                catch(e:CancellationException){throw e}catch(e:Exception){error=e.message?:failed}
                finally{File(path).delete();working=false}
            }
        }else path?.let{File(it).delete()}
    }
    fun prepare(type:ExportType,share:Boolean=false,calibration:Boolean=false){
        if(working||stagedPath!=null)return
        if(calibration&&validRules==null)return
        if(!calibration&&(mock||snapshots.isEmpty()||(type==ExportType.PDF&&!canLayout)))return
        working=true;error=null;status=null;progress=0f
        exportJob=scope.launch{
            var file:File?=null
            var handedOff=false
            try{
                val dir=File(activity.cacheDir,"exports")
                val safeName=if(calibration)"KitsuneScan-calibration" else (if(multiple)"KitsuneScan" else document.name).replace(Regex("[^\\p{L}\\p{N}._-]"),"_").take(64).ifBlank{"KitsuneScan"}
                file=withContext(Dispatchers.IO){
                    check(dir.isDirectory||dir.mkdirs())
                    // Retain shared outputs long enough for recipient apps; expire old cache folders only.
                    dir.listFiles()?.filter{it.isDirectory&&System.currentTimeMillis()-it.lastModified()>24*60*60*1000L}?.forEach{it.deleteRecursively()}
                    val folder=File(dir,java.util.UUID.randomUUID().toString())
                    check(folder.mkdirs())
                    File(folder,safeName+"."+type.extension)
                }
                val target=checkNotNull(file)
                val updateProgress:(Int,Int)->Unit={a,b->scope.launch{progress=a.toFloat()/b}}
                if(calibration)exporter.calibration(checkNotNull(validRules),target)
                else if(type==ExportType.PDF)exporter.write(pages,target,progress=updateProgress)
                else ImageExporter(data.renderer).write(snapshots,target,updateProgress)
                ensureActive()
                if(share){
                    val uri=FileProvider.getUriForFile(activity,activity.packageName+".camera",target)
                    val intent=Intent(Intent.ACTION_SEND).apply{
                        setType(type.mime);putExtra(Intent.EXTRA_STREAM,uri)
                        clipData=android.content.ClipData.newRawUri(target.name,uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    activity.startActivity(Intent.createChooser(intent,null))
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
            catch(e:Exception){error=e.message?:failed;stagedPath=null}
            finally{if(!handedOff)file?.delete();working=false}
        }
    }
    fun print(calibration:Boolean=false){
        if(working||stagedPath!=null)return
        if(!calibration&&!canLayout)return
        val actual=validRules?:return
        try{
            val manager=activity.getSystemService(PrintManager::class.java)
            val name=if(calibration)"KitsuneScan calibration"else if(multiple)"KitsuneScan" else document.name
            manager.print(name,ScanPrintAdapter(activity,name,exporter,if(calibration)emptyList()else pages,
                if(calibration)actual else null),ScanPrintAdapter.attributes(actual.paper))
        }catch(e:Exception){error=e.message?:failed}
    }
    fun back(){if(!working&&stagedPath==null)close()}
    BackHandler{back()}
    if(showBatchSize)PhysicalSizeDialog(null,null,stringResource(R.string.output_batch_size),{showBatchSize=false}){size->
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
    if(showCalibration)CalibrationDialog(prefs,validRules,close={showCalibration=false},
        export={showCalibration=false;prepare(ExportType.PDF,calibration=true)},
        print={showCalibration=false;print(true)})
    Scaffold(topBar={ScanTopBar(title={Text(stringResource(R.string.output_title))},
        navigationIcon={ScanIconButton(ScanIcon.BACK,stringResource(R.string.back),{back()},enabled=!working&&stagedPath==null)})}){padding->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal=16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement=Arrangement.spacedBy(8.dp)){
            if(loading){LinearProgressIndicator(Modifier.fillMaxWidth());return@Column}
            if(error!=null)Text(checkNotNull(error),color=MaterialTheme.colorScheme.error)
            if(status!=null)Text(checkNotNull(status))
            Text(stringResource(R.string.output_scope,snapshots.size),style=MaterialTheme.typography.titleMedium)
            if(mock)Text(mockError,color=MaterialTheme.colorScheme.error)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                FilterChip(selected=tab==0,onClick={tab=0},label={Text(stringResource(R.string.output_export))})
                FilterChip(selected=tab==1,onClick={tab=1},label={Text(stringResource(R.string.output_print))})
            }
            if(working){
                LinearProgressIndicator(progress={progress},modifier=Modifier.fillMaxWidth())
                TextButton(onClick={exportJob?.cancel()}){Text(stringResource(R.string.cancel))}
            }
            if(page!=null){
                val g=page.geometry
                val physical=g.physicalWidthMm?.let{"${format(it)} × ${format(checkNotNull(g.physicalHeightMm))} mm"}?:stringResource(R.string.output_unknown)
                Text("${g.width} × ${g.height} px · $physical")
                Row(verticalAlignment=Alignment.CenterVertically){
                    ScanIconButton(ScanIcon.PREVIOUS,stringResource(R.string.action_previous),{index--},enabled=index>0)
                    Text("${index+1} / ${snapshots.size}",Modifier.weight(1f))
                    ScanIconButton(ScanIcon.NEXT,stringResource(R.string.action_next),{index++},enabled=index<snapshots.lastIndex)
                    FilterChip(selected=guide,onClick={guide=!guide},label={Text(stringResource(R.string.output_guides))})
                }
                val placement=runCatching{pages.getOrNull(index)?.placement()}.getOrNull()
                if(validRules!=null&&placement!=null){
                    LayoutPreview(preview,validRules.paper,placement,guide)
                    Text(stringResource(R.string.output_actual_size,format(placement.image.width),format(placement.image.height)))
                }else preview?.let{Image(it.asImageBitmap(),null,Modifier.fillMaxWidth().height(180.dp),contentScale=ContentScale.Fit)}
            }
            if(tab==0){
                Text(stringResource(R.string.output_raster_notice),style=MaterialTheme.typography.bodySmall)
                val type=if(snapshots.size==1)ExportType.PNG else ExportType.ZIP
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    Button(enabled=!working&&!mock&&snapshots.isNotEmpty()&&stagedPath==null,onClick={prepare(type)}){Text(type.name)}
                    OutlinedButton(enabled=!working&&!mock&&snapshots.isNotEmpty()&&stagedPath==null,onClick={prepare(type,true)}){Text(stringResource(R.string.output_share)+" "+type.name)}
                }
            }
            HorizontalDivider()
            SizeFields(paperW,paperH,{w,h->paperW=w;paperH=h},stringResource(R.string.output_paper))
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                PrintMode.entries.forEach{mode->FilterChip(selected=rules.mode==mode,onClick={update(rules.copy(mode=mode))},label={Text(stringResource(modeLabel(mode)))})}
            }
            if(rules.mode==PrintMode.CUSTOM_SIZE)SizeFields(customW,customH,{w,h->customW=w;customH=h},
                stringResource(R.string.output_custom_size),page?.geometry?.let{it.width.toDouble()/it.height})
            Row(verticalAlignment=Alignment.CenterVertically){
                Text(stringResource(R.string.output_aspect),Modifier.weight(1f))
                Switch(checked=rules.keepAspect,onCheckedChange={update(rules.copy(keepAspect=it))})
            }
            if(!rules.keepAspect)Text(stringResource(R.string.output_stretch_warning),color=MaterialTheme.colorScheme.error)
            Text(stringResource(R.string.output_margins),style=MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                NumberField(left,{left=it},stringResource(R.string.output_left),Modifier.weight(1f))
                NumberField(top,{top=it},stringResource(R.string.output_top),Modifier.weight(1f))
            }
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                NumberField(right,{right=it},stringResource(R.string.output_right),Modifier.weight(1f))
                NumberField(bottom,{bottom=it},stringResource(R.string.output_bottom),Modifier.weight(1f))
            }
            Text(stringResource(R.string.output_position))
            Text(stringResource(R.string.output_horizontal)+" ${(rules.horizontal*100).roundToInt()}%")
            Slider(rules.horizontal.toFloat(),{update(rules.copy(horizontal=it.toDouble()))})
            Text(stringResource(R.string.output_vertical)+" ${(rules.vertical*100).roundToInt()}%")
            Slider(rules.vertical.toFloat(),{update(rules.copy(vertical=it.toDouble()))})
            TextButton(onClick={update(rules.copy(horizontal=.5,vertical=.5))}){Text(stringResource(R.string.output_center))}
            if(validRules==null)Text(invalidFields,color=MaterialTheme.colorScheme.error)
            layoutFailure?.let{Text(stringResource(problemLabel(it)),color=MaterialTheme.colorScheme.error)}
            Text(stringResource(R.string.output_driver_warning),style=MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                if(tab==0){
                    Button(enabled=canLayout&&stagedPath==null,onClick={prepare(ExportType.PDF)}){Text(stringResource(R.string.output_pdf))}
                    OutlinedButton(enabled=canLayout&&stagedPath==null,onClick={prepare(ExportType.PDF,true)}){Text(stringResource(R.string.output_share))}
                }else Button(enabled=canLayout&&stagedPath==null,onClick={print()}){Text(stringResource(R.string.output_print))}
            }
            HorizontalDivider()
            if(!multiple){
            val defaultSize=remember(prefsVersion){prefs.documentDefault(document.id)}
            TextButton(enabled=!working,onClick={showDefault=true}){
                Text(stringResource(R.string.output_default_size)+": "+(defaultSize?.let{"${format(it.width)} × ${format(it.height)} mm"}?:stringResource(R.string.output_unknown)))
            }
            Text(stringResource(R.string.output_default_notice),style=MaterialTheme.typography.bodySmall)
            Row(verticalAlignment=Alignment.CenterVertically){
                Checkbox(batchUnknownOnly,{batchUnknownOnly=it},enabled=!working)
                Text(stringResource(R.string.output_unknown_only))
            }
            TextButton(enabled=!working&&snapshots.isNotEmpty(),onClick={showBatchSize=true}){Text(stringResource(R.string.output_batch_size))}
            Text(stringResource(R.string.output_batch_notice),style=MaterialTheme.typography.bodySmall)
            }
            TextButton(enabled=!working,onClick={showPresets=true}){Text(stringResource(R.string.output_presets))}
            TextButton(enabled=!working&&validRules!=null,onClick={showCalibration=true}){Text(stringResource(R.string.output_calibration))}
            Spacer(Modifier.height(20.dp))
        }
    }
}

private suspend fun copyToUri(activity:Activity,file:File,uri:Uri)=withContext(Dispatchers.IO){
    require(file.isFile)
    // The generated file is complete before opening the external destination. SAF provider writes are not atomic.
    file.inputStream().use{input->checkNotNull(activity.contentResolver.openOutputStream(uri,"wt")).use{out->
        val buffer=ByteArray(64*1024)
        while(true){ensureActive();val count=input.read(buffer);if(count<0)break;out.write(buffer,0,count)}
    }}
}

@Composable private fun LayoutPreview(bitmap:Bitmap?,paper:MmSize,placement:Placement,guide:Boolean){
    val image=bitmap?.asImageBitmap()
    Box(Modifier.fillMaxWidth().height(260.dp).background(Color(0xFF383838)).padding(10.dp),contentAlignment=Alignment.Center){
        Canvas(Modifier.fillMaxSize()){
            val scale=minOf(size.width/paper.width,size.height/paper.height).toFloat()
            val origin=Offset((size.width-paper.width.toFloat()*scale)/2,(size.height-paper.height.toFloat()*scale)/2)
            fun x(mm:Double)=origin.x+mm.toFloat()*scale
            fun y(mm:Double)=origin.y+mm.toFloat()*scale
            val safe=placement.safe;val r=placement.image
            drawRect(Color.White,origin,Size(paper.width.toFloat()*scale,paper.height.toFloat()*scale))
            if(image!=null){
                val clip=if(placement.clip)safe else MmRect(0.0,0.0,paper.width,paper.height)
                clipRect(x(clip.left),y(clip.top),x(clip.right),y(clip.bottom)){
                    drawImage(image,dstOffset=IntOffset(x(r.left).roundToInt(),y(r.top).roundToInt()),
                        dstSize=IntSize((r.width*scale).roundToInt().coerceAtLeast(1),(r.height*scale).roundToInt().coerceAtLeast(1)))
                }
            }
            if(guide)drawRect(Color(0xFF67558D),Offset(x(safe.left),y(safe.top)),
                Size(safe.width.toFloat()*scale,safe.height.toFloat()*scale),style=Stroke(1.dp.toPx()))
        }
    }
}
