package com.kitsunescan.core.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.engine.ai.*
import com.kitsunescan.restoration.MirrorEnhancement
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class QualityPresetPreferencesTest {
    @Test fun migrateIndependentlyPersistRestoreAndRecoverCorruptPresets() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "quality-preset-test-" + UUID.randomUUID()
        val prefs = target.getSharedPreferences(name, Context.MODE_PRIVATE)
        val isolated = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
        try {
            prefs.edit().putInt("window", 51).putInt("offset", 8).putString("backend", "CPU").commit()
            val first = LocalAiPreferences(isolated)
            assertEquals(QualityPreset.BALANCED, first.current.preset)
            assertEquals(LocalBackendChoice.CPU, first.current.backend)
            for (config in first.presets.value.values) {
                assertEquals(51, config.window)
                assertEquals(8, config.offset)
            }
            first.updatePreset(QualityPreset.PRESERVE_CONTENT) { it.copy(window = 71, offset = 12) }
            first.updatePreset(QualityPreset.REMOVE_HANDWRITING) {
                it.copy(scaleMode = QualityScaleMode.X2_5, mirror = MirrorEnhancement.HORIZONTAL_FLIP)
            }
            first.selectPreset(QualityPreset.REMOVE_HANDWRITING)
            val second = LocalAiPreferences(isolated)
            assertEquals(QualityPreset.REMOVE_HANDWRITING, second.current.preset)
            assertEquals(QualityScaleMode.X2_5, second.current.effectiveQuality.scaleMode)
            assertEquals(MirrorEnhancement.HORIZONTAL_FLIP, second.current.effectiveQuality.mirror)
            assertEquals(71, second.presets.value.getValue(QualityPreset.PRESERVE_CONTENT).window)
            assertEquals(51, second.presets.value.getValue(QualityPreset.BALANCED).window)
            second.resetPreset(QualityPreset.PRESERVE_CONTENT)
            assertEquals(QualityPresetConfig.factory(QualityPreset.PRESERVE_CONTENT),
                second.presets.value.getValue(QualityPreset.PRESERVE_CONTENT))
            assertEquals(QualityScaleMode.X2_5, second.current.effectiveQuality.scaleMode)
            prefs.edit().putString("qualityPreset_REMOVE_HANDWRITING", "{broken")
                .putString("qualityPreset_BALANCED", "{\"offset\":7}").commit()
            val third = LocalAiPreferences(isolated)
            assertEquals(QualityPresetConfig.factory(QualityPreset.REMOVE_HANDWRITING), third.current.effectiveQuality)
            assertEquals(QualityPresetConfig.factory(QualityPreset.BALANCED).copy(offset = 7),
                third.presets.value.getValue(QualityPreset.BALANCED))
            third.resetDefaults()
            assertEquals(QualityPreset.BALANCED, LocalAiPreferences(isolated).current.preset)
            assertEquals(QualityPreset.entries.associateWith(QualityPresetConfig::factory),
                LocalAiPreferences(isolated).presets.value)
        } finally {
            target.deleteSharedPreferences(name)
        }
    }
}
