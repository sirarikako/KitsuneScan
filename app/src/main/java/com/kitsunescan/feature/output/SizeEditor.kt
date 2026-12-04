package com.kitsunescan.feature.output

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.ScanDialog
import com.kitsunescan.engine.output.*
import kotlin.math.abs

@Composable
internal fun NumberField(value:String,change:(String)->Unit,label:String,modifier:Modifier=Modifier){
    OutlinedTextField(value,change,modifier=modifier,label={Text(label)},singleLine=true,
        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal))
}
@Composable
internal fun SizeFields(width:String,height:String,change:(String,String)->Unit,
    label:String,aspect:Double?=null){
    var lock by remember{mutableStateOf(false)}
    Text(label,style=MaterialTheme.typography.titleSmall)
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){
        Paper.entries.forEach{paper->
            FilterChip(selected=width.toDoubleOrNull()==paper.mm.width&&height.toDoubleOrNull()==paper.mm.height,
                onClick={change(paper.mm.width.toString(),paper.mm.height.toString());lock=false},
                label={Text(paper.name.replace('_',' '))})
        }
    }
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
        NumberField(width,{v->change(v,if(lock&&aspect!=null)v.toDoubleOrNull()?.let{(it/aspect).toString()}?:height else height)},
            stringResource(R.string.output_width),Modifier.weight(1f))
        NumberField(height,{v->change(if(lock&&aspect!=null)v.toDoubleOrNull()?.let{(it*aspect).toString()}?:width else width,v)},
            stringResource(R.string.output_height),Modifier.weight(1f))
    }
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
        TextButton(onClick={change(height,width);lock=false}){Text(stringResource(R.string.output_rotate_paper))}
        if(aspect!=null)FilterChip(selected=lock,onClick={lock=!lock},label={Text(stringResource(R.string.output_aspect))})
    }
}
@Composable
fun PhysicalSizeDialog(initial:MmSize?,aspect:Double?,title:String,dismiss:()->Unit,apply:(MmSize?)->Unit){
    var w by remember{mutableStateOf(initial?.width?.toString()?:"")}
    var h by remember{mutableStateOf(initial?.height?.toString()?:"")}
    var unknown by remember{mutableStateOf(initial==null)}
    val size=runCatching{MmSize(w.toDouble(),h.toDouble())}.getOrNull()
    ScanDialog(onDismissRequest=dismiss,title={Text(title)},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text(stringResource(R.string.output_size_notice))
            FilterChip(selected=unknown,onClick={unknown=!unknown},label={Text(stringResource(R.string.output_unknown))})
            if(!unknown){
                SizeFields(w,h,{a,b->w=a;h=b},stringResource(R.string.output_original_size),aspect)
                if(size!=null&&aspect!=null&&abs(size.aspect/aspect-1)>.005)
                    Text(stringResource(R.string.output_aspect_warning),color=MaterialTheme.colorScheme.error)
            }
        }
    },confirmButton={TextButton(enabled=unknown||size!=null,onClick={apply(if(unknown)null else size)}){
        Text(stringResource(R.string.editor_apply))
    }},dismissButton={TextButton(onClick=dismiss){Text(stringResource(R.string.cancel))}})
}
