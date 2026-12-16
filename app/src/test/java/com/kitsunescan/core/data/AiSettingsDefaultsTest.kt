package com.kitsunescan.core.data

import com.kitsunescan.engine.ai.*
import com.kitsunescan.feature.settings.SettingsPage
import com.kitsunescan.restoration.*
import org.junit.Assert.*
import org.junit.Test

class AiSettingsDefaultsTest {
    private val active = QualityPreset.BALANCED
    private val base = QualityPresetConfig.factory(active)
    private val paperDefaults = PaperConfig.defaults
    private val custom = base.copy(
        window = 51, offset = 8, scaleWindowOverride = ScaleWindowOverride.ON,
        scaleMode = QualityScaleMode.X2, mirror = MirrorEnhancement.NONE,
        composition = base.composition.copy(
            mode = AiOutputMode.HYBRID, handwritingThreshold = .21f, hardEraseThreshold = .82f,
            expansionMode = AiMaskExpansionMode.HYSTERESIS_CONNECTED, connectedMaxDistance = 9,
            residualCleanup = base.composition.residualCleanup.copy(enabled = true),
            noiseCleanup = base.composition.noiseCleanup.copy(enabled = true)
        )
    )
    private val paper = paperDefaults.copy(
        mode = PaperMode.NONE, edgesEnabled = false,
        enhancement = paperDefaults.enhancement.copy(blackClip = .12),
        edges = paperDefaults.edges.copy(removeBorder = false),
        ink = paperDefaults.ink.copy(enabled = true, colors = InkColors.BLUE, strength = 71)
    )
    private val changed = LocalRestorationParameters(backend = LocalBackendChoice.CPU,
        threads = 13, strict = true, reuseSession = false).withPaper(paper).withPreset(active, custom)

    @Test fun everyResetIsIsolatedAndIdempotent() {
        val expected = mapOf(
            AiSettingsGroup.CHOICE to changed.withPaper(paper.copy(
                mode = paperDefaults.mode, edgesEnabled = paperDefaults.edgesEnabled,
                ink = paper.ink.copy(enabled = paperDefaults.ink.enabled))),
            AiSettingsGroup.ENHANCE to changed.withPaper(paper.copy(enhancement = paperDefaults.enhancement)),
            AiSettingsGroup.GAUSSIAN to changed.withPreset(active, custom.copy(
                window = base.window, offset = base.offset, scaleWindowOverride = base.scaleWindowOverride)),
            AiSettingsGroup.EDGES to changed.withPaper(paper.copy(edges = paperDefaults.edges)),
            AiSettingsGroup.INK to changed.withPaper(paper.copy(ink = paperDefaults.ink.copy(enabled = true))),
            AiSettingsGroup.RECOGNITION to changed.withPreset(active, base.copy(
                window = 51, offset = 8, scaleWindowOverride = ScaleWindowOverride.ON,
                composition = base.composition.copy(expansionMode = AiMaskExpansionMode.HYSTERESIS_CONNECTED,
                    connectedMaxDistance = 9, residualCleanup = custom.composition.residualCleanup,
                    noiseCleanup = custom.composition.noiseCleanup))),
            AiSettingsGroup.CLEANUP to changed.withPreset(active, custom.copy(
                composition = base.composition.copy(mode = AiOutputMode.HYBRID,
                    handwritingThreshold = .21f, hardEraseThreshold = .82f))),
            AiSettingsGroup.HANDWRITING to changed.withPaper(paperDefaults).withPreset(active, base),
            AiSettingsGroup.ENGINE to LocalRestorationParameters().withPaper(paper).withPreset(active, custom)
        )
        assertEquals(AiSettingsGroup.entries.toSet(), expected.keys)
        for ((group, result) in expected) {
            assertEquals(group.name, result, changed.restoreDefaults(group))
            assertEquals(group.name, result, result.restoreDefaults(group))
        }
    }

    @Test fun restoredLegacyRoutesRemainReachable() {
        val fallback = SettingsPage.LOCAL_AI
        assertEquals(SettingsPage.APPEARANCE, SettingsPage.restore("EDITOR", fallback))
        assertEquals(SettingsPage.HOME, SettingsPage.restore("LANGUAGE", fallback))
        assertEquals(SettingsPage.LOCAL_AI, SettingsPage.restore("QUALITY_PRESETS", fallback))
        assertEquals(fallback, SettingsPage.restore("removed", fallback))
        SettingsPage.entries.forEach { assertEquals(it, SettingsPage.restore(it.name, fallback)) }
    }
}
