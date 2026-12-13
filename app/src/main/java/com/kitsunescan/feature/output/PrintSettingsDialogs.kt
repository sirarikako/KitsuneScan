package com.kitsunescan.feature.output

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.background
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.kitsunescan.core.designsystem.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.ScanDialog
import com.kitsunescan.core.data.*
import com.kitsunescan.engine.output.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PresetDialog(prefs:OutputPreferences,rules:LayoutRules?,close:()->Unit,load:(LayoutRules)->Unit){
    val scope=rememberCoroutineScope()
    var presets by remember{mutableStateOf(prefs.presets())}
    var default by remember{mutableStateOf(prefs.defaultPreset())}
    var name by remember{mutableStateOf("")}
    var pendingDelete by remember{mutableStateOf<String?>(null)}
    var pendingSave by remember{mutableStateOf(false)}
    var busy by remember{mutableStateOf(false)}
    var failed by remember{mutableStateOf(false)}
    fun change(action:()->Unit){
        if(busy)return
        busy=true;failed=false
        scope.launch{
            try{withContext(Dispatchers.IO){action()};presets=prefs.presets();default=prefs.defaultPreset()}
            catch(_:Exception){failed=true}finally{busy=false}
        }
    }
    fun save(){
        val value=rules?:return
        val key=name.trim()
        change{prefs.savePreset(key,value)}
    }
    if(pendingSave)ScanDialog(onDismissRequest={pendingSave=false},title={Text(stringResource(R.string.output_overwrite_preset))},
        confirmButton={ScanDialogAction(ScanDialogActionRole.Primary, onClick={pendingSave=false;save()}){Text(stringResource(R.string.save))}},
        dismissButton={ScanDialogAction(ScanDialogActionRole.Neutral, onClick={pendingSave=false}){Text(stringResource(R.string.cancel))}})
    pendingDelete?.let{key->ScanDialog(onDismissRequest={pendingDelete=null},title={Text(stringResource(R.string.delete)+" "+key)},
        confirmButton={ScanDialogAction(ScanDialogActionRole.Destructive, onClick={pendingDelete=null;change{prefs.deletePreset(key)}}){Text(stringResource(R.string.delete))}},
        dismissButton={ScanDialogAction(ScanDialogActionRole.Secondary, onClick={pendingDelete=null}){Text(stringResource(R.string.cancel))}})}
    FullOutputPage(stringResource(R.string.output_presets),{if(!busy)close()}){
        Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
            if(failed)Text(stringResource(R.string.output_failed),color=MaterialTheme.colorScheme.error)
            presets.forEach{preset->
                var menu by remember(preset.name){mutableStateOf(false)}
                ListItem(headlineContent={Text(preset.name)},
                    supportingContent={PresetSummary(preset.rules,default==preset.name)},
                    modifier=Modifier.clickable(enabled=!busy){load(preset.rules)},
                    trailingContent={
                        Box{
                            ScanIconButton(ScanIcon.MORE,stringResource(R.string.output_presets),{menu=true},enabled=!busy)
                            DropdownMenu(menu,{menu=false}){
                                DropdownMenuItem(text={Text(stringResource(R.string.output_load_edit))},onClick={menu=false;load(preset.rules)})
                                DropdownMenuItem(text={Text(stringResource(if(default==preset.name)R.string.output_clear_default else R.string.output_make_default))},onClick={menu=false;change{prefs.setDefaultPreset(if(default==preset.name)null else preset.name)}})
                                DropdownMenuItem(text={Text(stringResource(R.string.delete))},onClick={menu=false;pendingDelete=preset.name})
                            }
                        }
                    })
                HorizontalDivider()
            }
            OutlinedTextField(name,{name=it},label={Text(stringResource(R.string.output_preset_name))},singleLine=true)
            Text(stringResource(R.string.output_preset_notice),style=MaterialTheme.typography.bodySmall)
            Button(enabled=!busy&&rules!=null&&name.isNotBlank()&&name.length<=80,onClick={
                if(presets.any{it.name==name.trim()})pendingSave=true else save()
            }){Text(stringResource(R.string.output_save_preset))}
        }
    }
}

@Composable
internal fun CalibrationDialog(prefs:OutputPreferences,initial:LayoutRules,close:()->Unit,outputBusy:Boolean,
    error:String?,status:String?,cancelOutput:()->Unit,export:(LayoutRules)->Unit,print:(LayoutRules)->Unit){
    var w by rememberSaveable{mutableStateOf(initial.paper.width.toString())}
    var h by rememberSaveable{mutableStateOf(initial.paper.height.toString())}
    var custom by rememberSaveable{mutableStateOf(matchingPaper(w,h)==null)}
    var modeName by rememberSaveable{mutableStateOf(initial.mode.name)}
    var sessionMargin by rememberSaveable { mutableStateOf<Int?>(null) }
    val paper = runCatching { MmSize(w.toDouble(), h.toDouble()) }.getOrNull()
    val rules = paper?.let {
        initial.copy(paper = it, mode = PrintMode.valueOf(modeName),
            margins = sessionMargin?.let { mm -> CalibrationLayout.uniform(mm) } ?: initial.margins)
    }
    val layout = rules?.let { CalibrationLayout(it) }
    val scope=rememberCoroutineScope()
    var printer by rememberSaveable{mutableStateOf("")}
    var x by rememberSaveable{mutableStateOf("100")}
    var y by rememberSaveable{mutableStateOf("100")}
    var records by remember{mutableStateOf(prefs.calibrations())}
    var left by rememberSaveable{mutableStateOf("")};var right by rememberSaveable{mutableStateOf("")}
    var top by rememberSaveable{mutableStateOf("")};var bottom by rememberSaveable{mutableStateOf("")}
    val marginsValid=listOf(left,right,top,bottom).all{it.isBlank()||it.toDoubleOrNull()?.let{v->v.isFinite()&&v in 0.0..1000.0}==true}
    var busy by remember{mutableStateOf(false)}
    var failed by remember{mutableStateOf(false)}
    val actualX=x.toDoubleOrNull();val actualY=y.toDoubleOrNull()
    val canPrint=layout?.canDraw==true
    val ready=!busy&&!outputBusy
    val validMeasurement=actualX!=null&&actualY!=null&&actualX.isFinite()&&actualY.isFinite()&&actualX>0&&actualY>0
    FullOutputPage(stringResource(R.string.output_calibration),{if(ready)close()}){
        Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text(stringResource(R.string.output_paper),style=MaterialTheme.typography.titleMedium)
            PaperFields(w,h,{a,b->w=a;h=b},ready,custom,{custom=it})
            Text(stringResource(R.string.output_print_mode),style=MaterialTheme.typography.titleMedium)
            PrintMode.entries.forEach{mode->OutputRadio(stringResource(modeLabel(mode)),modeName==mode.name,ready){modeName=mode.name}}
            CalibrationMargins(layout, sessionMargin, ready) { sessionMargin = it }
            if (layout != null && layout.canDraw) {
                CalibrationPreview(layout)
                Text(stringResource(R.string.output_calibration_notice))
            }
            error?.let{Text(it,color=MaterialTheme.colorScheme.error)}
            status?.let{Text(it)}
            if(outputBusy){
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(onClick=cancelOutput){Text(stringResource(R.string.cancel))}
            }
            Row{
                TextButton(modifier=Modifier.testTag("calibration-pdf"),enabled=canPrint&&ready,onClick={rules?.let(export)}){Text(stringResource(R.string.output_pdf))}
                TextButton(modifier=Modifier.testTag("calibration-print"),enabled=canPrint&&ready,onClick={rules?.let(print)}){Text(stringResource(R.string.output_print))}
            }
            OutlinedTextField(printer,{printer=it},label={Text(stringResource(R.string.output_printer))},singleLine=true,enabled=ready,modifier=Modifier.fillMaxWidth().testTag("calibration-printer"))
            NumberField(x,{x=it},stringResource(R.string.output_measured_x),Modifier.testTag("calibration-x"),min=Double.MIN_VALUE,max=Double.MAX_VALUE,enabled=ready)
            NumberField(y,{y=it},stringResource(R.string.output_measured_y),Modifier.testTag("calibration-y"),min=Double.MIN_VALUE,max=Double.MAX_VALUE,enabled=ready)
            Text(stringResource(R.string.output_measured_margins))
            NumberFieldPair { field ->
                NumberField(left,{left=it},stringResource(R.string.output_left),field,min=0.0,allowBlank=true,enabled=ready)
                NumberField(right,{right=it},stringResource(R.string.output_right),field,min=0.0,allowBlank=true,enabled=ready)
            }
            NumberFieldPair { field ->
                NumberField(top,{top=it},stringResource(R.string.output_top),field,min=0.0,allowBlank=true,enabled=ready)
                NumberField(bottom,{bottom=it},stringResource(R.string.output_bottom),field,min=0.0,allowBlank=true,enabled=ready)
            }
            if(validMeasurement)Text(stringResource(R.string.output_calibration_error,
                relativeCalibrationError(checkNotNull(actualX)),relativeCalibrationError(checkNotNull(actualY))),modifier=Modifier.testTag("calibration-error"))
            Button(enabled=ready&&rules!=null&&printer.isNotBlank()&&marginsValid&&validMeasurement,modifier=Modifier.testTag("calibration-save-record"),
                onClick={
                    val r=checkNotNull(rules)
                    val record=CalibrationRecord(printer.trim(),r.paper,r.mode,checkNotNull(actualX),checkNotNull(actualY),System.currentTimeMillis(),left.toDoubleOrNull(),right.toDoubleOrNull(),top.toDoubleOrNull(),bottom.toDoubleOrNull())
                    busy=true;failed=false
                    scope.launch{
                        try{withContext(Dispatchers.IO){prefs.saveCalibration(record)};records=prefs.calibrations()}
                        catch(_:Exception){failed=true}finally{busy=false}
                    }
                }){Text(stringResource(R.string.save))}
            if(failed)Text(stringResource(R.string.output_failed),color=MaterialTheme.colorScheme.error)
            records.take(20).forEach{record->
                HorizontalDivider()
                ListItem(headlineContent={Text(record.printer)},supportingContent={
                    Column{
                        Text(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(record.recordedAt)))
                        Text("${record.paper.width} × ${record.paper.height} mm · "+stringResource(modeLabel(record.mode)))
                        Text(stringResource(R.string.output_calibration_error,relativeCalibrationError(record.horizontal100),relativeCalibrationError(record.vertical100)))
                        Text(listOf(record.left,record.right,record.top,record.bottom).joinToString(" / "){it?.toString()?:"—"}+" mm")
                    }
                })
            }
        }
    }
}

@Composable
private fun FullOutputPage(title:String,close:()->Unit,content:@Composable ()->Unit){
    Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false)){
        Surface(Modifier.fillMaxSize()){
            Scaffold(topBar={ScanTopBar(title={Text(title)},navigationIcon={ScanIconButton(ScanIcon.BACK,stringResource(R.string.back),close)})}){padding->
                Box(Modifier.fillMaxSize().outputInsets(padding, WindowInsets.ime)){content()}
            }
        }
    }
}

@Composable
private fun CalibrationMargins(
    layout: CalibrationLayout?, sessionMargin: Int?, enabled: Boolean, change: (Int?) -> Unit
) {
    if (layout == null) {
        Text(stringResource(R.string.output_invalid_fields), color = MaterialTheme.colorScheme.error)
        return
    }
    if (!layout.canDraw) {
        val reason = if (layout.paperTooSmall) stringResource(R.string.output_calibration_small)
        else stringResource(R.string.output_calibration_margin_limit,
            layout.safe.width.coerceAtLeast(0.0), layout.safe.height.coerceAtLeast(0.0))
        Text(reason, Modifier.testTag("calibration-limit"), color = MaterialTheme.colorScheme.error)
        layout.recoveryMarginMm?.let { mm ->
            OutlinedButton(onClick = { change(mm) }, enabled = enabled,
                modifier = Modifier.testTag("calibration-recover")) {
                Text(stringResource(R.string.output_calibration_recover, mm))
            }
        }
    }
    if (sessionMargin != null) {
        Text(stringResource(R.string.output_calibration_session, sessionMargin),
            Modifier.testTag("calibration-session"), style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = { change(null) }, enabled = enabled,
            modifier = Modifier.testTag("calibration-undo")) {
            Text(stringResource(R.string.output_calibration_undo))
        }
    }
}

@Composable
private fun CalibrationPreview(layout:CalibrationLayout){
    val rules=layout.rules
    Canvas(Modifier.fillMaxWidth().height(260.dp).testTag("calibration-preview").background(Color(0xFF383838)).padding(8.dp)){
        val w=PrintLayout.points(rules.paper.width).toFloat()
        val h=PrintLayout.points(rules.paper.height).toFloat()
        val scale=minOf(size.width/w,size.height/h)
        val o=Offset((size.width-w*scale)/2,(size.height-h*scale)/2)
        drawRect(Color.White,o,Size(w*scale,h*scale))
        drawIntoCanvas{canvas->
            val native=canvas.nativeCanvas
            native.save()
            try{
                native.translate(o.x,o.y)
                native.scale(scale,scale)
                CalibrationArtwork.draw(native,layout)
            }finally{native.restore()}
        }
    }
}

@Composable
private fun PresetSummary(r:LayoutRules,isDefault:Boolean){
    val paper=matchingPaper(r.paper.width.toString(),r.paper.height.toString())
    val orientation=stringResource(if(r.paper.width>r.paper.height)R.string.output_landscape else R.string.output_portrait)
    val position=if(r.horizontal==.5&&r.vertical==.5)stringResource(R.string.output_center)
        else stringResource(R.string.output_preset_position,(r.horizontal*100).toInt(),(r.vertical*100).toInt())
    Column(verticalArrangement=Arrangement.spacedBy(2.dp)){
        Text((paper?.name?.replace('_',' ')?:stringResource(R.string.output_custom_paper))+
            " · ${r.paper.width} × ${r.paper.height} mm · $orientation · "+stringResource(modeLabel(r.mode)))
        Text((if(r.mode==PrintMode.CUSTOM_SIZE)"${r.custom.width} × ${r.custom.height} mm · " else "")+position)
        Text(stringResource(R.string.output_margins)+": "+listOf(r.margins.left,r.margins.top,r.margins.right,r.margins.bottom).let{
            if(it.distinct().size==1)it.first().toString()+" mm" else it.joinToString(" / ")+" mm"
        })
        if(isDefault)Text(stringResource(R.string.output_default_marker),color=MaterialTheme.colorScheme.primary)
    }
}
