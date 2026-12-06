package com.kitsunescan.core.data

import android.content.Context
import com.kitsunescan.engine.ai.LocalBackendChoice
import com.kitsunescan.engine.ai.LocalRestorationParameters
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persists local AI execution settings (S18). Changes affect future jobs only
 * and never modify historical restoration revisions.
 */
class LocalAiPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(read())
    val state: StateFlow<LocalRestorationParameters> = _state.asStateFlow()

    val current: LocalRestorationParameters get() = _state.value

    fun update(transform: (LocalRestorationParameters) -> LocalRestorationParameters) {
        val next = transform(_state.value)
        write(next)
        _state.value = next
    }

    fun resetDefaults() {
        val defaults = LocalRestorationParameters()
        write(defaults)
        _state.value = defaults
    }

    private fun read(): LocalRestorationParameters {
        val backend = runCatching {
            LocalBackendChoice.valueOf(prefs.getString(KEY_BACKEND, LocalBackendChoice.AUTO.name).orEmpty())
        }.getOrDefault(LocalBackendChoice.AUTO)
        val threads = prefs.getInt(KEY_THREADS, 4).takeIf { it in 1..16 } ?: 4
        val strict = prefs.getBoolean(KEY_STRICT, false)
        val window = prefs.getInt(KEY_WINDOW, 101).takeIf { it in 11..151 && it % 2 == 1 } ?: 101
        val offset = prefs.getInt(KEY_OFFSET, 10).takeIf { it in 0..30 } ?: 10
        val reuseSession = prefs.getBoolean(KEY_REUSE_SESSION, true)
        return LocalRestorationParameters(
            backend = backend,
            threads = threads,
            strict = strict,
            window = window,
            offset = offset,
            reuseSession = reuseSession
        )
    }

    private fun write(params: LocalRestorationParameters) {
        check(
            prefs.edit()
                .putString(KEY_BACKEND, params.backend.name)
                .putInt(KEY_THREADS, params.threads)
                .putBoolean(KEY_STRICT, params.strict)
                .putInt(KEY_WINDOW, params.window)
                .putInt(KEY_OFFSET, params.offset)
                .putBoolean(KEY_REUSE_SESSION, params.reuseSession)
                .commit()
        )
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
        private const val KEY_MIGRATED_LEGACY_LOCAL_HTP = "migrated_legacy_local_import_htp"
    }
}
