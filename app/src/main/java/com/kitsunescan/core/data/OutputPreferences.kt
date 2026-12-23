package com.kitsunescan.core.data

import android.content.Context
import com.kitsunescan.engine.output.*
import org.json.JSONObject

/** Error percentage relative to a nominal 100 mm ruler. */
internal fun relativeCalibrationError(measured:Double):Double {
    require(measured.isFinite()&&measured>0)
    return measured-100.0
}

data class PrintPreset(val name:String,val rules:LayoutRules)
data class CalibrationRecord(val printer:String,val paper:MmSize,val mode:PrintMode,
    val horizontal100:Double,val vertical100:Double,val recordedAt:Long,
    val left:Double?=null,val right:Double?=null,val top:Double?=null,val bottom:Double?=null)

/** Small local settings, independent of document assets; private, no credentials. */
class OutputPreferences(context:Context) {
    private val prefs=context.applicationContext.getSharedPreferences("output_settings_v1",Context.MODE_PRIVATE)
    fun documentDefault(id:String):MmSize?=prefs.getString("size:$id",null)?.let {
        val json=JSONObject(it);MmSize(json.getDouble("w"),json.getDouble("h"))
    }
    fun setDocumentDefault(id:String,size:MmSize?) {
        val edit=prefs.edit()
        if(size==null)edit.remove("size:$id") else edit.putString("size:$id",JSONObject().put("w",size.width).put("h",size.height).toString())
        check(edit.commit())
    }
    fun presets():List<PrintPreset> = prefs.all.keys.filter{it.startsWith("preset:")}.sorted().mapNotNull { key ->
        runCatching{PrintPreset(key.removePrefix("preset:"),decode(checkNotNull(prefs.getString(key,null))))}.getOrNull()
    }
    fun savePreset(name:String,rules:LayoutRules) {
        require(name.isNotBlank()&&name.length<=80)
        check(prefs.edit().putString("preset:"+name.trim(),encode(rules)).commit())
    }
    fun deletePreset(name:String) {
        val edit=prefs.edit().remove("preset:$name")
        if(defaultPreset()==name)edit.remove("default")
        check(edit.commit())
    }
    fun defaultPreset():String?=prefs.getString("default",null)
    fun setDefaultPreset(name:String?) {
        require(name==null||presets().any{it.name==name})
        check(prefs.edit().putString("default",name).commit())
    }
    fun saveCalibration(record:CalibrationRecord) {
        require(record.printer.isNotBlank()&&record.horizontal100.isFinite()&&record.vertical100.isFinite()&&record.horizontal100>0&&record.vertical100>0)
        require(listOfNotNull(record.left,record.right,record.top,record.bottom).all{it.isFinite()&&it in 0.0..1000.0})
        val j=JSONObject().put("printer",record.printer).put("w",record.paper.width).put("h",record.paper.height)
            .put("mode",record.mode.name).put("x",record.horizontal100).put("y",record.vertical100).put("time",record.recordedAt).put("left",record.left).put("right",record.right).put("top",record.top).put("bottom",record.bottom)
        check(prefs.edit().putString("calibration:"+record.recordedAt,j.toString()).commit())
    }
    fun calibrations():List<CalibrationRecord> = prefs.all.keys.filter{it.startsWith("calibration:")}.mapNotNull{key->
        runCatching{
            val j=JSONObject(checkNotNull(prefs.getString(key,null)))
            CalibrationRecord(j.getString("printer"),MmSize(j.getDouble("w"),j.getDouble("h")),PrintMode.valueOf(j.getString("mode")),
                j.getDouble("x"),j.getDouble("y"),j.getLong("time"),
                j.optDouble("left").takeIf{it.isFinite()},j.optDouble("right").takeIf{it.isFinite()},
                j.optDouble("top").takeIf{it.isFinite()},j.optDouble("bottom").takeIf{it.isFinite()})
        }.getOrNull()
    }.sortedByDescending{it.recordedAt}
    companion object {
        fun encode(r:LayoutRules)=JSONObject().put("w",r.paper.width).put("h",r.paper.height)
            .put("autoOrientation",r.autoOrientation).put("mode",r.mode.name).put("cw",r.custom.width).put("ch",r.custom.height)
            .put("l",r.margins.left).put("t",r.margins.top).put("r",r.margins.right).put("b",r.margins.bottom)
            .put("aspect",r.keepAspect).put("x",r.horizontal).put("y",r.vertical)
            .put("basis",r.basis.name).put("len",r.length)
            .put("nup",r.perSheet.name).put("order",r.order.name).put("gutter",r.gutter).put("div",r.dividers).toString()
        fun decode(s:String):LayoutRules {
            val j=JSONObject(s)
            return LayoutRules(MmSize(j.getDouble("w"),j.getDouble("h")),PrintMode.valueOf(j.getString("mode")),
                MmSize(j.getDouble("cw"),j.getDouble("ch")),Margins(j.getDouble("l"),j.getDouble("t"),j.getDouble("r"),j.getDouble("b")),
                j.getBoolean("aspect"),j.getDouble("x"),j.getDouble("y"),
                // Presets saved before the basis option keep their explicit width × height.
                runCatching{CustomBasis.valueOf(j.getString("basis"))}.getOrDefault(CustomBasis.BOTH),
                j.optDouble("len",100.0).takeIf{it.isFinite()&&it in 1.0..2000.0}?:100.0,
                runCatching{PagesPerSheet.valueOf(j.getString("nup"))}.getOrDefault(PagesPerSheet.ONE),
                runCatching{SheetOrder.valueOf(j.getString("order"))}.getOrDefault(SheetOrder.ROWS),
                j.optDouble("gutter",5.0).takeIf{it.isFinite()&&it in 0.0..30.0}?:5.0,j.optBoolean("div",false),
                autoOrientation=j.optBoolean("autoOrientation",false))
        }
    }
}
