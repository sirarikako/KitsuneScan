package com.kitsunescan.feature.output

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.ScanDialog
import com.kitsunescan.core.designsystem.ScanDialogAction
import com.kitsunescan.core.designsystem.ScanDialogActionRole
import com.kitsunescan.engine.output.*

@Composable
internal fun NumberFieldPair(fields: @Composable (Modifier) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val spacing = Arrangement.spacedBy(8.dp)
        if (maxWidth < 288.dp * LocalDensity.current.fontScale) {
            Column(verticalArrangement = spacing) { fields(Modifier.fillMaxWidth()) }
        } else {
            Row(horizontalArrangement = spacing) { fields(Modifier.weight(1f)) }
        }
    }
}

@Composable
internal fun NumberField(value:String,change:(String)->Unit,label:String,modifier:Modifier=Modifier,min:Double=1.0,max:Double=2000.0,allowBlank:Boolean=false,enabled:Boolean=true){
    val focus=LocalFocusManager.current
    val keyboard=LocalSoftwareKeyboardController.current
    OutlinedTextField(value,change,modifier=modifier,label={Text(label)},singleLine=true,enabled=enabled,
        isError=!(allowBlank&&value.isBlank())&&(value.toDoubleOrNull()?.let{!it.isFinite()||it !in min..max}?:true),
        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal,imeAction=ImeAction.Done),
        keyboardActions=KeyboardActions(onDone={focus.clearFocus();keyboard?.hide()}))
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
fun PhysicalSizeDialog(initial:MmSize?,aspect:Double?,title:String,dismiss:()->Unit,batchAspects:List<Double> = emptyList(),requireChoice:Boolean=false,apply:(MmSize?)->Unit){
    var w by remember{mutableStateOf(initial?.width?.toString()?:"")}
    var h by remember{mutableStateOf(initial?.height?.toString()?:"")}
    var mode by remember{mutableIntStateOf(if(requireChoice)-1 else if(initial==null)0 else if(Paper.entries.any{it.mm==initial||it.mm.landscape()==initial})1 else 2)}
    val unknown=mode==0
    val size=runCatching{MmSize(w.toDouble(),h.toDouble())}.getOrNull()
    ScanDialog(onDismissRequest=dismiss,title={Text(title)},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text(stringResource(R.string.output_size_notice))
            OutputRadio(stringResource(R.string.output_unknown),mode==0){mode=0}
            OutputRadio(stringResource(R.string.output_standard_paper),mode==1){mode=1;if(matchingPaper(w,h)==null){
                val seeded=aspect?.let{SizeOrientation.matching(Paper.A4.mm,it)}?:Paper.A4.mm
                w=seeded.width.toString();h=seeded.height.toString()}}
            OutputRadio(stringResource(R.string.output_custom_paper),mode==2){mode=2}
            if(mode>0){
                if(mode==1)PaperFields(w,h,{a,b->w=a;h=b},allowCustom=false) else Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    NumberField(w,{w=it},stringResource(R.string.output_width),Modifier.weight(1f))
                    NumberField(h,{h=it},stringResource(R.string.output_height),Modifier.weight(1f))
                }
                if(size!=null&&aspect!=null&&SizeOrientation.exceedsTolerance(SizeOrientation.deviation(size,aspect))){
                    Text(stringResource(R.string.output_aspect_warning_percent,SizeOrientation.deviation(size,aspect)*100),color=MaterialTheme.colorScheme.error)
                    if(SizeOrientation.swapExplains(size,aspect)){
                        Text(stringResource(R.string.output_swap_hint))
                        TextButton(onClick={w=h.also{h=w}}){Text(stringResource(R.string.output_rotate_paper))}
                    }
                }
                if(size!=null&&batchAspects.isNotEmpty()){
                    val off=batchAspects.count{SizeOrientation.exceedsTolerance(SizeOrientation.deviation(SizeOrientation.matching(size,it),it))}
                    Text(stringResource(R.string.output_batch_orientation_notice),style=MaterialTheme.typography.bodySmall)
                    if(off>0)Text(stringResource(R.string.output_batch_deviation,off,batchAspects.size),color=MaterialTheme.colorScheme.error)
                }
            }
        }
    },confirmButton={ScanDialogAction(ScanDialogActionRole.Primary, enabled=unknown||(size!=null&&(mode!=1||matchingPaper(w,h)!=null)),onClick={apply(if(unknown)null else size)}){
        Text(stringResource(R.string.editor_apply))
    }},dismissButton={ScanDialogAction(ScanDialogActionRole.Neutral, onClick=dismiss){Text(stringResource(R.string.cancel))}})
}
