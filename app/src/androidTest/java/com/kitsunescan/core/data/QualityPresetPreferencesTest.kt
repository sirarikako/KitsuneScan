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
    private fun isolated(block: (Context, SharedPreferences) -> Unit) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "quality-preset-test-" + UUID.randomUUID()
        val prefs = target.getSharedPreferences(name, Context.MODE_PRIVATE)
        val context = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
        try { block(context, prefs) } finally { target.deleteSharedPreferences(name) }
    }

    @Test fun freshInstallAndResetUseNewDefaults() = isolated { context, prefs ->
        val first = LocalAiPreferences(context)
        val defaults = QualityPreset.entries.associateWith(QualityPresetConfig::factory)
        assertEquals(defaults, first.presets.value)
        assertEquals(defaults.getValue(QualityPreset.BALANCED), first.current.effectiveQuality)
        assertEquals(com.kitsunescan.restoration.PaperMode.AUTO, first.current.paper.mode)
        assertEquals(.40, first.current.paper.enhancement.blackClip, 0.0)
        first.updatePaper { it.copy(enhancement = it.enhancement.copy(blackClip = .16)) }
        assertEquals(.16, LocalAiPreferences(context).current.paper.enhancement.blackClip, 0.0)
        assertTrue(first.current.paper.cleanEdges)
        assertFalse(first.current.paper.ink.enabled)
        assertTrue(prefs.getBoolean("migrated_balanced_defaults_v2", false))
        first.setBinarizationEnabled(false)
        assertFalse(LocalAiPreferences(context).current.binarizationEnabled)
        first.resetDefaults()
        assertEquals(.40, LocalAiPreferences(context).current.paper.enhancement.blackClip, 0.0)
        assertEquals(com.kitsunescan.restoration.PaperMode.AUTO, LocalAiPreferences(context).current.paper.mode)
        assertEquals(defaults, LocalAiPreferences(context).presets.value)
    }

    @Test fun existingManualModeMigratesOnlyOnce() {
        for (binary in listOf(true, false)) isolated { context, prefs ->
            prefs.edit().putBoolean("binarizationEnabled", binary).commit()
            val first = LocalAiPreferences(context)
            assertEquals(legacyMode(binary), first.current.paper.mode)
            first.updatePaper { it.copy(mode = com.kitsunescan.restoration.PaperMode.AUTO) }
            assertEquals(com.kitsunescan.restoration.PaperMode.AUTO, LocalAiPreferences(context).current.paper.mode)
        }
    }

    @Test fun upgradeResetsBalancedOnceAndPreservesOtherPreferences() = isolated { context, prefs ->
        prefs.edit().putInt("window", 51).putInt("offset", 8).putString("backend", "CPU")
            .putInt("threads", 2).putBoolean("strict", true).putBoolean("reuse_session", false)
            .putString("selectedPreset", "REMOVE_HANDWRITING")
            .putString("qualityPreset_BALANCED", "{\"offset\":7}")
            .putString("qualityPreset_PRESERVE_CONTENT", "{\"window\":71,\"offset\":12}")
            .putString("qualityPreset_REMOVE_HANDWRITING", "{\"scaleMode\":\"X2_5\"}").commit()
        val first = LocalAiPreferences(context)
        assertEquals(QualityPreset.BALANCED, first.current.preset)
        assertEquals(QualityPresetConfig.factory(QualityPreset.BALANCED), first.current.effectiveQuality)
        assertEquals("BALANCED", prefs.getString("selectedPreset", null))
        assertEquals(LocalBackendChoice.CPU, first.current.backend)
        assertEquals(2, first.current.threads)
        assertTrue(first.current.strict)
        assertFalse(first.current.reuseSession)
        assertEquals(71, first.presets.value.getValue(QualityPreset.PRESERVE_CONTENT).window)
        assertEquals(QualityScaleMode.X2_5, first.presets.value.getValue(QualityPreset.REMOVE_HANDWRITING).scaleMode)
        val original = first.current
        first.updatePreset(QualityPreset.PRESERVE_CONTENT) { it.copy(window = 81) }
        first.updatePreset(QualityPreset.REMOVE_HANDWRITING) { it.copy(offset = 14) }
        assertEquals(original, first.current)
        first.updatePreset(QualityPreset.BALANCED) { it.copy(offset = 13, mirror = MirrorEnhancement.NONE) }
        first.setBinarizationEnabled(false)
        prefs.edit().putString("selectedPreset", "PRESERVE_CONTENT").commit()
        val second = LocalAiPreferences(context)
        assertEquals(QualityPreset.BALANCED, second.current.preset)
        assertEquals(13, second.current.offset)
        assertEquals(MirrorEnhancement.NONE, second.current.effectiveQuality.mirror)
        assertFalse(second.current.binarizationEnabled)
        assertEquals(81, second.presets.value.getValue(QualityPreset.PRESERVE_CONTENT).window)
        assertEquals(14, second.presets.value.getValue(QualityPreset.REMOVE_HANDWRITING).offset)
        second.resetPreset(QualityPreset.BALANCED)
        assertEquals(QualityPresetConfig.factory(QualityPreset.BALANCED), second.current.effectiveQuality)
        assertFalse(second.current.binarizationEnabled)
    }
}
