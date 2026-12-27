package com.kitsunescan.core.data

import android.content.Context
import com.kitsunescan.engine.ai.PaperConfig
import com.kitsunescan.engine.ai.ProcessingChoice
import com.kitsunescan.engine.ai.choice
import com.kitsunescan.engine.ai.legacyMode
import com.kitsunescan.engine.ai.paper
import com.kitsunescan.engine.ai.withChoice
import com.kitsunescan.engine.ai.withPaper
import com.kitsunescan.restoration.PreprocessingOptions
import com.kitsunescan.engine.ai.LocalBackendChoice
import com.kitsunescan.engine.ai.LocalRestorationParameters
import com.kitsunescan.engine.ai.QualityConfigCodec
import com.kitsunescan.engine.ai.QualityPreset
import com.kitsunescan.engine.ai.QualityPresetConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** S18 preferences; immutable task configurations are captured separately at task creation. */
class LocalAiPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val needsBalancedMigration = !runCatching { prefs.getBoolean(KEY_BALANCED_MIGRATION, false) }.getOrDefault(false)
    private val _presets = MutableStateFlow(readPresets())
    val presets: StateFlow<Map<QualityPreset, QualityPresetConfig>> = _presets.asStateFlow()
    private val _state = MutableStateFlow(read())
    val state: StateFlow<LocalRestorationParameters> = _state.asStateFlow()
    val current: LocalRestorationParameters get() = _state.value

    init {
        // Persist migration once so changing a different preset never inherits later legacy values.
        if (needsBalancedMigration || prefs.all[KEY_SELECTED] != QualityPreset.BALANCED.name ||
            !prefs.contains(KEY_PAPER) || QualityPreset.entries.any { !prefs.contains(key(it)) }) {
            persist(current, _presets.value, initialize = true)
        }
    }

    internal fun reloadBackup() {
        _presets.value = readPresets()
        _state.value = read()
    }

    fun setChoice(choice: ProcessingChoice) = update { it.withChoice(choice) }

    fun setBinarizationEnabled(enabled: Boolean) = setChoice(current.choice.copy(mode = legacyMode(enabled)))

    fun updatePaper(change: (PreprocessingOptions) -> PreprocessingOptions) =
        update { it.withPaper(change(it.paper)) }

    fun updatePreset(preset: QualityPreset, transform: (QualityPresetConfig) -> QualityPresetConfig) {
        val updated = _presets.value + (preset to transform(_presets.value.getValue(preset)))
        val next = if (current.preset == preset) current.withPreset(preset, updated.getValue(preset)) else current
        persist(next, updated)
        _presets.value = updated
        _state.value = next
    }

    fun resetPreset(preset: QualityPreset) = updatePreset(preset) { QualityPresetConfig.factory(preset) }

    fun update(transform: (LocalRestorationParameters) -> LocalRestorationParameters) {
        val requested = transform(current)
        val selected = QualityPreset.BALANCED
        val updated = _presets.value + (selected to if (requested.preset == selected)
            requested.effectiveQuality else current.effectiveQuality)
        val next = requested.withPreset(selected, updated.getValue(selected))
        persist(next, updated)
        _presets.value = updated
        _state.value = next
    }

    internal fun reset(group: AiSettingsGroup) = update { it.restoreDefaults(group) }

    fun resetDefaults() {
        val defaults = QualityPreset.entries.associateWith(QualityPresetConfig::factory)
        val next = LocalRestorationParameters().withPaper(PaperConfig.defaults).withPreset(QualityPreset.BALANCED, defaults.getValue(QualityPreset.BALANCED))
        persist(next, defaults)
        _presets.value = defaults
        _state.value = next
    }

    private fun legacyWindow() = runCatching { prefs.getInt(KEY_WINDOW, 101) }.getOrDefault(101)
        .takeIf { it in 11..151 && it % 2 == 1 } ?: 101
    private fun legacyOffset() = runCatching { prefs.getInt(KEY_OFFSET, 10) }.getOrDefault(10)
        .takeIf { it in 0..30 } ?: 10

    private fun readPresets(): Map<QualityPreset, QualityPresetConfig> = QualityPreset.entries.associateWith { preset ->
        val defaults = QualityPresetConfig.factory(preset)
        if (preset == QualityPreset.BALANCED && needsBalancedMigration) {
            defaults
        } else if (!prefs.contains(key(preset))) {
            defaults.copy(window = legacyWindow(), offset = legacyOffset())
        } else runCatching {
            val raw = checkNotNull(prefs.getString(key(preset), null))
            QualityConfigCodec.decode(QualityConfigCodec.parse(raw), defaults)
        }.getOrDefault(defaults)
    }

    private fun read(): LocalRestorationParameters {
        val backend = runCatching {
            LocalBackendChoice.valueOf(prefs.getString(KEY_BACKEND, LocalBackendChoice.AUTO.name).orEmpty())
        }.getOrDefault(LocalBackendChoice.AUTO)
        val selected = QualityPreset.BALANCED
        val threads = runCatching { prefs.getInt(KEY_THREADS, 4) }.getOrDefault(4).takeIf { it in 1..16 } ?: 4
        val paper = runCatching {
            prefs.getString(KEY_PAPER, null)?.let { PaperConfig.decode(QualityConfigCodec.parse(it)) }
        }.getOrNull() ?: (prefs.all[KEY_BINARIZATION] as? Boolean)?.let {
            PreprocessingOptions(mode = legacyMode(it))
        } ?: PaperConfig.defaults
        return LocalRestorationParameters(
            backend = backend, threads = threads,
            strict = runCatching { prefs.getBoolean(KEY_STRICT, false) }.getOrDefault(false),
            reuseSession = runCatching { prefs.getBoolean(KEY_REUSE_SESSION, true) }.getOrDefault(true)
        ).withPaper(paper).withPreset(selected, _presets.value.getValue(selected))
    }

    private fun persist(
        params: LocalRestorationParameters,
        presets: Map<QualityPreset, QualityPresetConfig>,
        initialize: Boolean = false
    ) {
        // One commit for the complete change. Do not re-encode unrelated (especially spare) presets.
        val editor = prefs.edit()
        if (initialize || params.backend != current.backend) editor.putString(KEY_BACKEND, params.backend.name)
        if (initialize || params.threads != current.threads) editor.putInt(KEY_THREADS, params.threads)
        if (initialize || params.strict != current.strict) editor.putBoolean(KEY_STRICT, params.strict)
        if (initialize || params.reuseSession != current.reuseSession) editor.putBoolean(KEY_REUSE_SESSION, params.reuseSession)
        if (initialize || params.window != current.window) editor.putInt(KEY_WINDOW, params.window)
        if (initialize || params.offset != current.offset) editor.putInt(KEY_OFFSET, params.offset)
        if (initialize || params.binarizationEnabled != current.binarizationEnabled) {
            editor.putBoolean(KEY_BINARIZATION, params.binarizationEnabled)
        }
        if (initialize || params.paper != current.paper) {
            editor.putString(KEY_PAPER, QualityConfigCodec.encode(PaperConfig.fields(params.paper)))
        }
        if (initialize) {
            editor.putString(KEY_SELECTED, QualityPreset.BALANCED.name)
            editor.putBoolean(KEY_BALANCED_MIGRATION, true)
        }
        presets.forEach { (preset, config) ->
            if (initialize || config != _presets.value[preset]) {
                editor.putString(key(preset), QualityConfigCodec.encode(QualityConfigCodec.fields(config)))
            }
        }
        check(editor.commit())
    }

    fun hasMigratedLegacyLocalImportHtp(): Boolean =
        prefs.getBoolean(KEY_MIGRATED_LEGACY_LOCAL_HTP, false)

    fun markLegacyLocalImportHtpMigrated() {
        check(prefs.edit().putBoolean(KEY_MIGRATED_LEGACY_LOCAL_HTP, true).commit())
    }

    companion object {
        private const val PREFS_NAME = "local_ai_settings_v1"
        private const val KEY_BACKEND = "backend"
        private const val KEY_THREADS = "threads"
        private const val KEY_STRICT = "strict"
        private const val KEY_WINDOW = "window"
        private const val KEY_OFFSET = "offset"
        private const val KEY_REUSE_SESSION = "reuse_session"
        private const val KEY_SELECTED = "selectedPreset"
        private const val KEY_PAPER = "preprocessing_v1"
        private const val KEY_BINARIZATION = "binarizationEnabled"
        private const val KEY_BALANCED_MIGRATION = "migrated_balanced_defaults_v2"
        private const val KEY_MIGRATED_LEGACY_LOCAL_HTP = "migrated_legacy_local_import_htp"
        private fun key(preset: QualityPreset) = "qualityPreset_" + preset.name
    }
}
