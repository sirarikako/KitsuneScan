package com.kitsunescan.core.data

import com.kitsunescan.engine.ai.*

/** These boundaries follow the settings pages, not the historical preference blobs. */
internal enum class AiSettingsGroup {
    CHOICE, ENHANCE, GAUSSIAN, EDGES, INK, RECOGNITION, CLEANUP, HANDWRITING, ENGINE
}

internal fun LocalRestorationParameters.restoreDefaults(group: AiSettingsGroup): LocalRestorationParameters {
    val base = PaperConfig.defaults
    val active = QualityPreset.BALANCED
    val defaults = QualityPresetConfig.factory(active)
    val quality = effectiveQuality
    val composition = quality.composition
    return when (group) {
        AiSettingsGroup.CHOICE -> withChoice(ProcessingChoice(base.mode, base.edgesEnabled, base.ink.enabled))
        AiSettingsGroup.ENHANCE -> withPaper(paper.copy(enhancement = base.enhancement))
        AiSettingsGroup.EDGES -> withPaper(paper.copy(edges = base.edges))
        // The ink enable flag belongs to the three default choices, not the ink parameter page.
        AiSettingsGroup.INK -> withPaper(paper.copy(ink = base.ink.copy(enabled = paper.ink.enabled)))
        AiSettingsGroup.GAUSSIAN -> withPreset(active, quality.copy(
            window = defaults.window, offset = defaults.offset, scaleWindowOverride = defaults.scaleWindowOverride
        ))
        AiSettingsGroup.RECOGNITION -> withPreset(active, quality.copy(
            scaleMode = defaults.scaleMode, interpolation = defaults.interpolation, mirror = defaults.mirror,
            composition = composition.copy(
                mode = defaults.composition.mode,
                handwritingThreshold = defaults.composition.handwritingThreshold,
                hardEraseThreshold = defaults.composition.hardEraseThreshold
            )
        ))
        AiSettingsGroup.CLEANUP -> withPreset(active, quality.copy(
            composition = defaults.composition.copy(
                mode = composition.mode,
                handwritingThreshold = composition.handwritingThreshold,
                hardEraseThreshold = composition.hardEraseThreshold
            )
        ))
        AiSettingsGroup.HANDWRITING -> withPaper(base).withPreset(active, defaults)
        AiSettingsGroup.ENGINE -> {
            val engine = LocalRestorationParameters()
            copy(backend = engine.backend, threads = engine.threads, strict = engine.strict,
                reuseSession = engine.reuseSession)
        }
    }
}
