package com.kitsunescan.core.data

import android.app.LocaleManager
import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/** Only portable preferences. In particular, keep migration state and local document sizes. */
internal class BackupSettings(private val context: Context) {
    private val ui = "scan_ui"
    private val ai = "local_ai_settings_v1"
    private val output = "output_settings_v1"
    private val groups = listOf(ui, ai, output)

    private fun portable(group: String, key: String, value: Any?): Boolean = when (group) {
        ui -> when (key) {
            "card_lighting_v1", "theme_mode", "color_source", "canvas", "scanner", "mlkit_scanner_mode" -> value is String
            "seed", "pdf_dpi", "frost_radius", "frost_opacity" -> value is Int
            "home_grid", "home_sort_by_name" -> value is Boolean
            else -> false
        }
        ai -> when (key) {
            "backend", "selectedPreset", "preprocessing_v1" -> value is String
            "threads", "window", "offset" -> value is Int
            "strict", "reuse_session", "binarizationEnabled" -> value is Boolean
            else -> key.startsWith("qualityPreset_") && value is String
        }
        else -> value is String && (key == "default" || key.startsWith("preset:") ||
            key.startsWith("calibration:"))
    }

    private fun prefs(group: String) = context.getSharedPreferences(group, Context.MODE_PRIVATE)

    fun capture(documents: Set<String>): JSONObject {
        val result = JSONObject().put("language",
            context.getSystemService(LocaleManager::class.java).applicationLocales.toLanguageTags())
        for (group in groups) {
            val values = JSONObject()
            prefs(group).all.forEach { (key, value) ->
                if (portable(group, key, value)) values.put(key, value)
            }
            result.put(group, values)
        }
        val sizes = JSONObject()
        val stored = prefs(output)
        documents.forEach { sizes.put(it, stored.getString("size:$it", null)) }
        return result.put("sizes", sizes)
    }

    fun validate(json: JSONObject, docs: Set<String>) {
        val locales = android.os.LocaleList.forLanguageTags(json.getString("language"))
        require(locales.toLanguageTags() == json.getString("language"))
        for (group in groups) {
            val values = json.getJSONObject(group)
            values.keys().forEach { require(portable(group, it, values.get(it))) }
        }
        val sizes = json.getJSONObject("sizes")
        sizes.keys().forEach {
            require(it in docs)
            val size = JSONObject(sizes.getString(it))
            require(size.getDouble("w") > 0 && size.getDouble("h") > 0)
        }
    }

    private fun SharedPreferences.Editor.put(key: String, value: Any) {
        when (value) {
            is String -> putString(key, value)
            is Boolean -> putBoolean(key, value)
            is Int -> putInt(key, value)
            else -> error("Invalid preference")
        }
    }

    // Return compensation for a failed Room commit. Only touch keys managed by this import.
    fun install(json: JSONObject, ids: Map<String, String>, replaced: Set<String> = emptySet()): () -> Unit {
        val undo = mutableListOf<() -> Unit>()
        val rollback = { undo.asReversed().forEach { runCatching { it() } } }
        try {
            for (group in groups) {
                val store = prefs(group)
                val before = store.all
                val values = json.getJSONObject(group)
                val keys = before.filter { (key, value) ->
                    portable(group, key, value) ||
                        (group == output && key.startsWith("size:") && key.removePrefix("size:") in replaced)
                }.keys +
                    values.keys().asSequence().toSet()
                val edit = store.edit()
                val added = mutableListOf<String>()
                undo.add {
                    val revert = store.edit()
                    added.forEach { revert.remove(it) }
                    keys.forEach { key ->
                        val old = before[key]
                        if (old == null) revert.remove(key) else revert.put(key, old)
                    }
                    check(revert.commit())
                }
                keys.forEach { if (values.has(it)) edit.put(it, values.get(it)) else edit.remove(it) }
                if (group == output) {
                    val sizes = json.getJSONObject("sizes")
                    sizes.keys().forEach {
                        val key = "size:" + ids.getValue(it)
                        added.add(key)
                        edit.putString(key, sizes.getString(it))
                    }
                }
                check(edit.commit())
            }
        } catch (e: Throwable) {
            rollback()
            throw e
        }
        return rollback
    }
}
