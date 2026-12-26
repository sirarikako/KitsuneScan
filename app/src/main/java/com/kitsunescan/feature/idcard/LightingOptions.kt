package com.kitsunescan.feature.idcard

import android.content.Context
import com.kitsunescan.R
import org.json.JSONObject

internal enum class LightControl(val label: Int, val range: IntRange, val initial: Int, val percent: Boolean = false) {
    STRENGTH(R.string.light_strength, 0..100, 85, true),
    LIFT(R.string.light_lift, 10..100, 48, true),
    DIM(R.string.light_dim, 0..30, 6, true),
    THRESHOLD(R.string.light_threshold, 2..40, 10),
    GRID(R.string.light_grid, 18..54, 36),
    NEAR(R.string.light_near, 1..4, 2),
    FAR(R.string.light_far, 5..12, 6),
    WEIGHT(R.string.light_weight, 0..100, 75, true),
    BLACK(R.string.light_black, 0..100, 40),
    TARGET(R.string.light_target, 60..95, 80, true)
}

internal data class LightingOptions(private val values: Map<LightControl, Int> = emptyMap()) {
    operator fun get(key: LightControl) = values[key] ?: key.initial
    fun change(key: LightControl, value: Int): LightingOptions {
        val bounded = value.coerceIn(key.range)
        return LightingOptions(if (bounded == key.initial) values - key else values + (key to bounded))
    }

    fun save(context: Context) {
        val json = JSONObject()
        values.forEach { (key, value) -> json.put(key.name, value) }
        prefs(context).edit().putString(KEY, json.toString()).apply()
    }

    companion object {
        private const val KEY = "card_lighting_v1"
        private fun prefs(context: Context) = context.getSharedPreferences("scan_ui", Context.MODE_PRIVATE)
        fun read(context: Context): LightingOptions = runCatching {
            val json = JSONObject(prefs(context).getString(KEY, "{}") ?: "{}")
            LightControl.entries.fold(LightingOptions()) { options, key ->
                options.change(key, json.optInt(key.name, key.initial))
            }
        }.getOrDefault(LightingOptions())
    }
}
