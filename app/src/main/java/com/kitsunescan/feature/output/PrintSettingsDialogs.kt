package com.kitsunescan.feature.output

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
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
    if(pendingSave)AlertDialog(onDismissRequest={pendingSave=false},title={Text(stringResource(R.string.output_overwrite_preset))},
        confirmButton={TextButton(onClick={pendingSave=false;save()}){Text(stringResource(R.string.save))}},
        dismissButton={TextButton(onClick={pendingSave=false}){Text(stringResource(R.string.cancel))}})
    pendingDelete?.let{key->AlertDialog(onDismissRequest={pendingDelete=null},title={Text(stringResource(R.string.delete)+" "+key)},
        confirmButton={TextButton(onClick={pendingDelete=null;change{prefs.deletePreset(key)}}){Text(stringResource(R.string.delete))}},
        dismissButton={TextButton(onClick={pendingDelete=null}){Text(stringResource(R.string.cancel))}})}
    AlertDialog(onDismissRequest={if(!busy)close()},title={Text(stringResource(R.string.output_presets))},
        text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
            if(failed)Text(stringResource(R.string.output_failed),color=MaterialTheme.colorScheme.error)
            presets.forEach{preset->
                Card(Modifier.fillMaxWidth()){
                    Column(Modifier.padding(8.dp)){
                        Text(preset.name,style=MaterialTheme.typography.titleMedium)
                        Text("${preset.rules.paper.width} × ${preset.rules.paper.height} mm")
                        Row(horizontalArrangement=Arrangement.spacedBy(2.dp)){
                            TextButton(enabled=!busy,onClick={load(preset.rules)}){Text(stringResource(R.string.editor_apply))}
                            TextButton(enabled=!busy,onClick={name=preset.name;load(preset.rules)}){Text(stringResource(R.string.output_load_edit))}
                        }
                        Row{
                            TextButton(enabled=!busy,onClick={change{prefs.setDefaultPreset(if(default==preset.name)null else preset.name)}}){
                                Text(stringResource(if(default==preset.name)R.string.output_clear_default else R.string.output_make_default))
                            }
                            TextButton(enabled=!busy,onClick={pendingDelete=preset.name}){Text(stringResource(R.string.delete))}
                        }
                    }
                }
            }
            OutlinedTextField(name,{name=it},label={Text(stringResource(R.string.output_preset_name))},singleLine=true)
            Text(stringResource(R.string.output_preset_notice),style=MaterialTheme.typography.bodySmall)
            Button(enabled=!busy&&rules!=null&&name.isNotBlank()&&name.length<=80,onClick={
                if(presets.any{it.name==name.trim()})pendingSave=true else save()
            }){Text(stringResource(R.string.output_save_preset))}
        }},confirmButton={TextButton(enabled=!busy,onClick=close){Text(stringResource(R.string.close))}})
}

@Composable
internal fun CalibrationDialog(prefs:OutputPreferences,rules:LayoutRules?,close:()->Unit,export:()->Unit,print:()->Unit){
    val scope=rememberCoroutineScope()
    var printer by remember{mutableStateOf("")}
    var x by remember{mutableStateOf("100")}
    var y by remember{mutableStateOf("100")}
    var records by remember{mutableStateOf(prefs.calibrations())}
    var busy by remember{mutableStateOf(false)}
    var failed by remember{mutableStateOf(false)}
    val actualX=x.toDoubleOrNull();val actualY=y.toDoubleOrNull()
    val canPrint=rules!=null&&rules.paper.width-rules.margins.left-rules.margins.right>=115&&
        rules.paper.height-rules.margins.top-rules.margins.bottom>=115
    AlertDialog(onDismissRequest={if(!busy)close()},title={Text(stringResource(R.string.output_calibration))},
        text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text(stringResource(R.string.output_calibration_notice))
            Row{
                TextButton(enabled=canPrint&&!busy,onClick=export){Text(stringResource(R.string.output_pdf))}
                TextButton(enabled=canPrint&&!busy,onClick=print){Text(stringResource(R.string.output_print))}
            }
            if(!canPrint)Text(stringResource(R.string.output_calibration_small),color=MaterialTheme.colorScheme.error)
            OutlinedTextField(printer,{printer=it},label={Text(stringResource(R.string.output_printer))},singleLine=true)
            NumberField(x,{x=it},stringResource(R.string.output_measured_x))
            NumberField(y,{y=it},stringResource(R.string.output_measured_y))
            if(actualX!=null&&actualY!=null)Text(stringResource(R.string.output_calibration_error,
                actualX-100,actualY-100))
            Button(enabled=!busy&&rules!=null&&printer.isNotBlank()&&actualX!=null&&actualY!=null&&actualX in 1.0..200.0&&actualY in 1.0..200.0,
                onClick={
                    val r=checkNotNull(rules)
                    val record=CalibrationRecord(printer.trim(),r.paper,r.mode,checkNotNull(actualX),checkNotNull(actualY),System.currentTimeMillis())
                    busy=true;failed=false
                    scope.launch{
                        try{withContext(Dispatchers.IO){prefs.saveCalibration(record)};records=prefs.calibrations()}
                        catch(_:Exception){failed=true}finally{busy=false}
                    }
                }){Text(stringResource(R.string.save))}
            if(failed)Text(stringResource(R.string.output_failed),color=MaterialTheme.colorScheme.error)
            records.take(20).forEach{record->
                HorizontalDivider()
                Text(record.printer+" · "+java.text.DateFormat.getDateTimeInstance().format(java.util.Date(record.recordedAt)))
                Text("${record.paper.width} × ${record.paper.height} mm · ${record.mode.name}")
                Text(stringResource(R.string.output_calibration_error,record.horizontal100-100,record.vertical100-100))
            }
        }},confirmButton={TextButton(enabled=!busy,onClick=close){Text(stringResource(R.string.close))}})
}
