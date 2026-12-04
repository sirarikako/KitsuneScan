package com.kitsunescan.feature.editor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.renderer.*
import com.kitsunescan.engine.output.MmSize
import com.kitsunescan.feature.output.PhysicalSizeDialog
import com.kitsunescan.engine.ai.RestorationEvent
import com.kitsunescan.engine.ai.RestorationCandidate
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import kotlin.math.hypot

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(pageId:String,session:String,close:()->Unit,vm:EditorViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(pageId,session) { vm.open(pageId,session) }
    LaunchedEffect(state.closed,session) { if(vm.state.value.closed) close() }
    var askExit by rememberSaveable { mutableStateOf(false) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var dialog by rememberSaveable { mutableIntStateOf(0) }
    val snapshot=state.snapshot
    val image=state.bitmap
    val enabled=!state.busy && snapshot!=null && !state.closed && state.candidate==null
    fun back() {
        if(state.mockRunning){vm.cancelMock();return}
        if(state.candidate!=null){vm.rejectMock();return}
        if(state.busy) return
        if(snapshot==null) close()
        else if(state.dirty) askExit=true
        else vm.finish(false)
    }
    BackHandler { back() }
    if(state.mockRunning) MockProgressDialog(state.mockProgress,vm::cancelMock)
    state.candidate?.let { candidate -> MockCompareDialog(candidate,vm::rejectMock,vm::applyMock) }
    if(askExit) ScanDialog(onDismissRequest={askExit=false},
        title={Text(stringResource(R.string.editor_exit))},
        text={Text(stringResource(R.string.editor_exit_message))},
        confirmButton={TextButton(onClick={askExit=false;vm.finish(true)}){Text(stringResource(R.string.save))}},
        dismissButton={TextButton(onClick={askExit=false;vm.finish(false)},modifier=Modifier.testTag("editor-discard")){Text(stringResource(R.string.editor_discard))}})
    if(dialog==1 && image!=null) CornerDialog(image.asImageBitmap(),snapshot!!.geometry.width.toFloat()/snapshot.geometry.height,true,{dialog=0}) { points ->
        dialog=0; vm.geometry { GeometryEdits.crop(it,points[0],points[1],points[2],points[5]) }
    }
    if(dialog==2 && image!=null) CornerDialog(image.asImageBitmap(),snapshot!!.geometry.width.toFloat()/snapshot.geometry.height,false,{dialog=0}) { points ->
        dialog=0; vm.geometry { GeometryEdits.perspective(it,points) }
    }
    if(dialog==4 && snapshot!=null) {
        val g=snapshot.geometry
        PhysicalSizeDialog(runCatching{g.physicalWidthMm?.let{MmSize(it,checkNotNull(g.physicalHeightMm))}}.getOrNull(),
            g.width.toDouble()/g.height,stringResource(R.string.output_original_size),{dialog=0}){
            dialog=0;vm.physicalSize(it)
        }
    }
    if(dialog==3) {
        var angle by remember { mutableFloatStateOf(0f) }
        ScanDialog(onDismissRequest={dialog=0},title={Text(stringResource(R.string.editor_straighten))},
            text={Column{Text("${angle.toInt()}°");Slider(angle,{angle=it},valueRange=-15f..15f,steps=29)}},
            confirmButton={TextButton(onClick={dialog=0;if(angle!=0f)vm.geometry{GeometryEdits.straighten(it,angle)}}){Text(stringResource(R.string.editor_apply))}},
            dismissButton={TextButton(onClick={dialog=0}){Text(stringResource(R.string.cancel))}})
    }
    Scaffold(topBar={ScanTopBar(title={Text(stringResource(R.string.editor_title),maxLines=1)},
        navigationIcon={ScanIconButton(ScanIcon.BACK,stringResource(R.string.back),{back()},Modifier.testTag("editor-back"),!state.busy)},
        actions={
            ScanIconButton(ScanIcon.UNDO,stringResource(R.string.action_undo),vm::undo,Modifier.testTag("editor-undo"),enabled&&state.canUndo)
            ScanIconButton(ScanIcon.REDO,stringResource(R.string.action_redo),vm::redo,Modifier.testTag("editor-redo"),enabled&&state.canRedo)
            ScanIconButton(ScanIcon.CHECK,stringResource(R.string.editor_done),{vm.finish(true)},Modifier.testTag("editor-done"),enabled)
        })}) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if(snapshot?.restoration?.actualBackend=="MOCK")
                Text(stringResource(R.string.mock_applied),color=MaterialTheme.colorScheme.error,modifier=Modifier.padding(8.dp))
            if(state.mockCancelled) Text(stringResource(R.string.mock_cancelled),modifier=Modifier.padding(8.dp))
            if(state.error) Text(stringResource(R.string.editor_error),color=MaterialTheme.colorScheme.error,modifier=Modifier.padding(8.dp))
            if(state.recovered) Text(stringResource(R.string.editor_recovered),modifier=Modifier.padding(8.dp))
            var zoom by remember(snapshot?.geometry?.id){mutableFloatStateOf(1f)}
            var offset by remember(snapshot?.geometry?.id){mutableStateOf(Offset.Zero)}
            Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().background(LocalCanvasTone.current.color)
                .pointerInput(snapshot?.geometry?.id){
                    detectTransformGestures { _,pan,scale,_ ->
                        zoom=(zoom*scale).coerceIn(1f,5f)
                        offset=if(zoom==1f)Offset.Zero else offset+pan
                    }
                },contentAlignment=Alignment.Center) {
                if(image!=null) Image(image.asImageBitmap(),stringResource(R.string.preview),
                    Modifier.fillMaxSize().padding(8.dp).graphicsLayer{scaleX=zoom;scaleY=zoom;translationX=offset.x;translationY=offset.y},
                    contentScale=ContentScale.Fit)
                if(state.busy) CircularProgressIndicator()
            }
            if(snapshot!=null) {
                TextButton(enabled=enabled,onClick={dialog=4},modifier=Modifier.align(Alignment.CenterHorizontally).testTag("editor-size")) {
                    val g=snapshot.geometry
                    val size=g.physicalWidthMm?.let{"${it} × ${g.physicalHeightMm} mm"}?:stringResource(R.string.output_unknown)
                    Text(stringResource(R.string.output_original_size)+": "+size)
                }
                Text("${snapshot.geometry.width} × ${snapshot.geometry.height} px",
                    Modifier.align(Alignment.CenterHorizontally).padding(4.dp),style=MaterialTheme.typography.labelSmall)
                Row(Modifier.fillMaxWidth().padding(horizontal=ScanSpacing.small),horizontalArrangement=Arrangement.spacedBy(4.dp)){
                    val tools = listOf(ScanIcon.CROP to R.string.editor_crop, ScanIcon.ADJUST to R.string.editor_adjust,
                        ScanIcon.PALETTE to R.string.editor_filters, ScanIcon.AI to R.string.mock_title)
                    tools.forEachIndexed{i,(icon,name)->
                        if(i != 3 || vm.mockAvailable) ScanTool(icon,stringResource(name),
                            {tab=i}, Modifier.weight(1f).testTag("editor-tab-$i"), enabled, tab==i)
                    }
                }
                Column(Modifier.fillMaxWidth().heightIn(max=230.dp).verticalScroll(rememberScrollState()).padding(12.dp)){
                    when(tab){
                        0->{
                            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                                FilledTonalButton(enabled=enabled&&image!=null,onClick={dialog=1}){Text(stringResource(R.string.editor_crop))}
                                FilledTonalButton(enabled=enabled&&image!=null,onClick={dialog=2}){Text(stringResource(R.string.editor_perspective))}
                            }
                            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                                OutlinedButton(enabled=enabled,onClick={vm.geometry(GeometryEdits::rotateRight)},modifier=Modifier.testTag("editor-rotate")){ScanGlyph(ScanIcon.ROTATE);Spacer(Modifier.width(8.dp));Text(stringResource(R.string.action_rotate))}
                                OutlinedButton(enabled=enabled,onClick={vm.geometry{GeometryEdits.flip(it,true)}}){Text(stringResource(R.string.editor_flip_h))}
                                OutlinedButton(enabled=enabled,onClick={vm.geometry{GeometryEdits.flip(it,false)}}){Text(stringResource(R.string.editor_flip_v))}
                            }
                            OutlinedButton(enabled=enabled,onClick={dialog=3}){Text(stringResource(R.string.editor_straighten))}
                            if(snapshot.restoration!=null)Text(stringResource(R.string.editor_geometry_invalidates_ai))
                        }
                        1->{
                            val value=Adjustment.parse(snapshot.adjustment?.parametersJson)
                            AdjustmentSlider(R.string.editor_brightness,value.brightness,-100..100,enabled,{vm.previewAdjustment(value.copy(brightness=it))}){vm.adjustment(value.copy(brightness=it))}
                            AdjustmentSlider(R.string.editor_contrast,value.contrast,-100..100,enabled,{vm.previewAdjustment(value.copy(contrast=it))}){vm.adjustment(value.copy(contrast=it))}
                            AdjustmentSlider(R.string.editor_sharpen,value.sharpen,0..100,enabled,{vm.previewAdjustment(value.copy(sharpen=it))}){vm.adjustment(value.copy(sharpen=it))}
                        }
                        2->{
                            val value=Adjustment.parse(snapshot.adjustment?.parametersJson)
                            val labels=listOf(R.string.editor_original,R.string.editor_enhance,R.string.editor_gray,R.string.editor_bw)
                            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                                PageFilter.entries.forEachIndexed{i,filter->
                                    FilterChip(selected=value.filter==filter,enabled=enabled,onClick={vm.adjustment(value.copy(filter=filter))},label={Text(stringResource(labels[i]))})
                                }
                            }
                        }
                        else->{
                            Text(stringResource(R.string.editor_ai_unavailable))
                            if(vm.mockAvailable){
                                Text(stringResource(R.string.mock_notice),color=MaterialTheme.colorScheme.error,
                                    style=MaterialTheme.typography.bodySmall)
                                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                                    Button(enabled=enabled,onClick={vm.startMock()},modifier=Modifier.testTag("mock-run")){Text(stringResource(R.string.mock_run))}
                                    OutlinedButton(enabled=enabled,onClick={vm.startMock(true)}){Text(stringResource(R.string.mock_fail))}
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun AdjustmentSlider(label:Int,value:Int,range:IntRange,enabled:Boolean,preview:(Int)->Unit,save:(Int)->Unit){
    var current by remember(value){mutableFloatStateOf(value.toFloat())}
    Text(stringResource(label)+"  "+current.toInt(),style=MaterialTheme.typography.labelMedium)
    Slider(current,{current=it;preview(it.toInt())},enabled=enabled,valueRange=range.first.toFloat()..range.last.toFloat(),
        onValueChangeFinished={save(current.toInt())})
}

/** Drag corners in normalized displayed-image coordinates. Rect mode moves adjacent corners together. */
@Composable private fun CornerDialog(image:androidx.compose.ui.graphics.ImageBitmap,imageAspect:Float,rect:Boolean,dismiss:()->Unit,apply:(List<Float>)->Unit){
    var points by remember{mutableStateOf(Quad.IDENTITY.points)}
    var ratio by remember{mutableStateOf<Float?>(null)}
    val presets=listOf(null,1f,3f/4,4f/3,9f/16,16f/9,1f/kotlin.math.sqrt(2f),kotlin.math.sqrt(2f),imageAspect)
    val valid=runCatching{Quad(points)}.isSuccess &&
        (!rect || (points[2]-points[0]>=.04999f && points[5]-points[1]>=.04999f))
    ScanDialog(onDismissRequest=dismiss,title={Text(stringResource(if(rect)R.string.editor_crop else R.string.editor_perspective))},
        text={Column {
            Text(stringResource(R.string.editor_drag_corners))
            if(rect)Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                val labels=listOf(stringResource(R.string.editor_ratio_free),"1:1","3:4","4:3","9:16","16:9","A/B ↕","A/B ↔",stringResource(R.string.editor_ratio_original))
                presets.forEachIndexed{i,preset->
                    val frame=runCatching{CropFrame.centered(imageAspect,preset)}.getOrNull()
                    FilterChip(selected=ratio==preset,onClick={ratio=preset;points=checkNotNull(frame).points()},
                        enabled=frame!=null,label={Text(labels[i])})
                }
            }
            Box(Modifier.fillMaxWidth().aspectRatio(imageAspect.coerceIn(.45f,2.5f))){
                Image(image,null,Modifier.fillMaxSize(),contentScale=ContentScale.FillBounds)
                Canvas(Modifier.fillMaxSize().pointerInput(rect,ratio,imageAspect){
                    var active=-1
                    detectDragGestures(onDragStart={position->
                        active=(0..3).minBy{i->hypot((position.x-points[2*i]*size.width).toDouble(),(position.y-points[2*i+1]*size.height).toDouble())}
                    },onDragEnd={active=-1},onDragCancel={active=-1}){change,delta->
                        change.consume()
                        if(active>=0){
                            val next=points.toMutableList()
                            val x=(next[2*active]+delta.x/size.width).coerceIn(0f,1f)
                            val y=(next[2*active+1]+delta.y/size.height).coerceIn(0f,1f)
                            if(rect){
                                points=CropFrame(next[0],next[1],next[2],next[5]).drag(active,x,y,imageAspect,ratio).points()
                            } else {next[2*active]=x;next[2*active+1]=y;points=next}
                        }
                    }
                }){
                    val corners=(0..3).map{Offset(points[2*it]*size.width,points[2*it+1]*size.height)}
                    val color=if(valid)Color(0xFF78E3B0)else Color.Red
                    for(i in 0..3){drawLine(color,corners[i],corners[(i+1)%4],strokeWidth=3.dp.toPx());drawCircle(color,8.dp.toPx(),corners[i])}
                }
            }
        }},confirmButton={TextButton(enabled=valid,onClick={apply(points)}){Text(stringResource(R.string.editor_apply))}},
        dismissButton={TextButton(onClick=dismiss){Text(stringResource(R.string.cancel))}})
}

@Composable private fun MockProgressDialog(event:RestorationEvent?,cancel:()->Unit){
    ScanDialog(onDismissRequest=cancel,title={Text(stringResource(R.string.mock_title))},
        text={Column(verticalArrangement=Arrangement.spacedBy(12.dp)){
            Text(stringResource(R.string.mock_notice))
            when(event){
                is RestorationEvent.Progress->{
                    LinearProgressIndicator(progress={event.completed.toFloat()/event.total},modifier=Modifier.fillMaxWidth())
                    Text(stringResource(R.string.mock_progress,event.completed,event.total))
                }
                else->{
                    LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
                    Text(stringResource(when(event){
                        RestorationEvent.LoadingModel->R.string.mock_loading
                        RestorationEvent.Saving->R.string.mock_saving
                        else->R.string.mock_preparing
                    }))
                }
            }
        }},
        confirmButton={TextButton(onClick=cancel){Text(stringResource(R.string.cancel))}})
}

@Composable private fun MockCompareDialog(candidate:RestorationCandidate,reject:()->Unit,apply:()->Unit){
    var mode by remember(candidate.row.id){mutableIntStateOf(0)}
    var position by remember(candidate.row.id){mutableFloatStateOf(.5f)}
    val before=candidate.before.asImageBitmap()
    val after=candidate.after.asImageBitmap()
    ScanDialog(onDismissRequest=reject,title={Text(stringResource(R.string.mock_compare))},
        text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text(stringResource(R.string.mock_notice),color=MaterialTheme.colorScheme.error)
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                listOf(R.string.mock_split,R.string.mock_before,R.string.mock_after,R.string.mock_side).forEachIndexed{i,label->
                    FilterChip(selected=mode==i,onClick={mode=i},label={Text(stringResource(label))})
                }
            }
            val aspect=before.width.toFloat()/before.height
            if(mode==3){
                Row(horizontalArrangement=Arrangement.spacedBy(4.dp)){
                    Column(Modifier.weight(1f)){Text(stringResource(R.string.mock_before));Image(before,null,
                        Modifier.fillMaxWidth().aspectRatio(aspect),contentScale=ContentScale.Fit)}
                    Column(Modifier.weight(1f)){Text(stringResource(R.string.mock_after));Image(after,null,
                        Modifier.fillMaxWidth().aspectRatio(aspect),contentScale=ContentScale.Fit)}
                }
            } else {
                Box(Modifier.fillMaxWidth().aspectRatio(aspect.coerceIn(.5f,2f)).background(LocalCanvasTone.current.color)){
                    Image(if(mode==2)after else before,null,Modifier.fillMaxSize(),contentScale=ContentScale.Fit)
                    if(mode==0){
                        Image(after,null,Modifier.fillMaxSize().drawWithContent{
                            clipRect(left=size.width*position){this@drawWithContent.drawContent()}
                        },contentScale=ContentScale.Fit)
                        Canvas(Modifier.fillMaxSize()){val x=size.width*position;drawLine(Color(0xFF78E3B0),Offset(x,0f),Offset(x,size.height),2.dp.toPx())}
                    }
                }
                if(mode==0)Slider(position,{position=it})
            }
        }},
        confirmButton={TextButton(onClick=apply,modifier=Modifier.testTag("mock-apply")){Text(stringResource(R.string.mock_apply))}},
        dismissButton={TextButton(onClick=reject,modifier=Modifier.testTag("mock-reject")){Text(stringResource(R.string.editor_discard))}})
}
