package com.kitsunescan.feature.quality

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.kitsunescan.R
import com.kitsunescan.feature.settings.SettingsSection
import com.kitsunescan.engine.ai.*
import com.kitsunescan.feature.settings.SettingsChoice
import com.kitsunescan.feature.settings.SegmentedToggle
import com.kitsunescan.restoration.*

@Composable
internal fun RecognitionSettings(config: QualityPresetConfig, change: (QualityPresetConfig) -> Unit) {
    val composition = config.composition
    fun modify(transform: (QualityComposition) -> QualityComposition) {
        change(config.copy(composition = transform(composition)))
    }
    SettingsSection {
        item {
            SettingsChoice(stringResource(R.string.quality_scale), QualityScaleMode.entries, config.scaleMode,
                { mode -> mode.factor?.let { it.toString().removeSuffix(".0") + "×" } ?: stringResource(R.string.quality_auto) },
                { change(config.copy(scaleMode = it)) }, tag = "quality-scale")
        }
        item {
            SettingsChoice(stringResource(R.string.quality_interpolation), ScaleInterpolation.entries, config.interpolation,
                { it.name }, { change(config.copy(interpolation = it)) }, tag = "quality-interpolation")
        }
        item {
            SegmentedToggle(stringResource(R.string.quality_mirror), config.mirror == MirrorEnhancement.HORIZONTAL_FLIP,
                { change(config.copy(mirror = if (it) MirrorEnhancement.HORIZONTAL_FLIP else MirrorEnhancement.NONE)) },
                "quality-mirror", stringResource(R.string.quality_mirror_desc))
        }
    }
    SettingsSection(stringResource(R.string.quality_composition_section)) {
        item {
            SettingsChoice(stringResource(R.string.quality_output_mode), AiOutputMode.entries, composition.mode,
                { stringResource(when (it) {
                    AiOutputMode.FULL -> R.string.quality_full
                    AiOutputMode.MASKED -> R.string.quality_masked
                    AiOutputMode.HARD_ERASE -> R.string.quality_hard_erase
                    AiOutputMode.HYBRID -> R.string.quality_hybrid
                }) }, { value -> modify { QualityPresetResolver.withMode(it, value) } }, tag = "quality-output-mode",
                dialog = true, description = { stringResource(when (it) {
                    AiOutputMode.FULL -> R.string.quality_full_hint
                    AiOutputMode.MASKED -> R.string.quality_masked_hint
                    AiOutputMode.HARD_ERASE -> R.string.quality_hard_hint
                    AiOutputMode.HYBRID -> R.string.quality_hybrid_hint
                }) })
        }
        if (composition.mode != AiOutputMode.FULL) fields {
            Hint(R.string.quality_score_desc)
            QualityScore(stringResource(R.string.quality_handwriting_threshold), composition.handwritingThreshold,
                { value -> modify { QualityPresetResolver.withHandwritingThreshold(it, value) } }, "quality-handwriting-threshold")
            if (composition.mode == AiOutputMode.HYBRID) {
                QualityScore(stringResource(R.string.quality_hard_threshold), composition.hardEraseThreshold,
                    { value -> modify { QualityPresetResolver.withHardEraseThreshold(it, value) } }, "quality-hard-threshold")
            }
        }
    }
}

@Composable
internal fun CleanupSettings(composition: QualityComposition, change: (QualityComposition) -> Unit) {
    fun modify(transform: (QualityComposition) -> QualityComposition) = change(transform(composition))

    if (composition.mode != AiOutputMode.FULL) {
        SettingsSection(stringResource(R.string.quality_expansion_section)) {
            item {
                SettingsChoice(stringResource(R.string.quality_expansion_mode), AiMaskExpansionMode.entries, composition.expansionMode,
                    { stringResource(when (it) {
                        AiMaskExpansionMode.NONE -> R.string.quality_none
                        AiMaskExpansionMode.MORPHOLOGICAL -> R.string.quality_morphological
                        AiMaskExpansionMode.HYSTERESIS_CONNECTED -> R.string.quality_connected
                    }) }, { value -> modify { QualityPresetResolver.withExpansion(it, value) } }, tag = "quality-expansion-mode",
                    dialog = true, description = { stringResource(when (it) {
                        AiMaskExpansionMode.NONE -> R.string.quality_none_hint
                        AiMaskExpansionMode.MORPHOLOGICAL -> R.string.quality_morph_hint
                        AiMaskExpansionMode.HYSTERESIS_CONNECTED -> R.string.quality_connected_hint
                    }) })
            }
            if (composition.expansionMode != AiMaskExpansionMode.NONE && composition.mode == AiOutputMode.HYBRID) item {
                SettingsChoice(stringResource(R.string.quality_expansion_target), AiMaskExpansionTarget.entries, composition.expansionTarget,
                    { stringResource(when (it) {
                        AiMaskExpansionTarget.REPLACEMENT_ONLY -> R.string.quality_replacement_only
                        AiMaskExpansionTarget.HARD_ERASE_ONLY -> R.string.quality_hard_only
                        AiMaskExpansionTarget.BOTH -> R.string.quality_both
                    }) }, { value -> modify { it.copy(expansionTarget = value) } }, tag = "quality-expansion-target")
            }
            if (composition.expansionMode == AiMaskExpansionMode.MORPHOLOGICAL) fields {
                QualityInt(stringResource(R.string.quality_dilation), composition.dilationRadius, 0..8,
                    { value -> modify { it.copy(dilationRadius = value) } }, "quality-dilation")
            }
            if (composition.expansionMode == AiMaskExpansionMode.HYSTERESIS_CONNECTED) {
                fields {
                    QualityScore(stringResource(R.string.quality_seed), composition.connectedSeedThreshold,
                        { value -> modify { QualityPresetResolver.withSeed(it, value) } }, "quality-seed")
                    QualityScore(stringResource(R.string.quality_candidate), composition.connectedCandidateThreshold,
                        { value -> modify { QualityPresetResolver.withCandidate(it, value) } }, "quality-candidate")
                    QualityInt(stringResource(R.string.quality_connected_distance), composition.connectedMaxDistance, 1..12,
                        { value -> modify { it.copy(connectedMaxDistance = value) } }, "quality-connected-distance")
                }
                item {
                    SegmentedToggle(stringResource(R.string.quality_near_original), composition.connectedRestrictNearOriginalInk,
                        { value -> modify { it.copy(connectedRestrictNearOriginalInk = value) } }, "quality-near-original")
                }
            }
        }
    } else {
        Hint(R.string.quality_expansion_hidden)
    }
    val residual = composition.residualCleanup
    SettingsSection {
        item {
            SegmentedToggle(stringResource(R.string.quality_residual_section), residual.enabled,
                { value -> modify { it.copy(residualCleanup = it.residualCleanup.copy(enabled = value)) } }, "quality-residual-enabled")
        }
        if (residual.enabled) fields {
            QualityScore(stringResource(R.string.quality_residual_score), residual.minCandidateScore,
                { value -> modify { it.copy(residualCleanup = it.residualCleanup.copy(minCandidateScore = value)) } }, "quality-residual-score")
            QualityInt(stringResource(R.string.quality_neighbor_distance), residual.maxNeighborDistance, 1..12,
                { value -> modify { it.copy(residualCleanup = it.residualCleanup.copy(maxNeighborDistance = value)) } }, "quality-residual-distance")
            QualityInt(stringResource(R.string.quality_component_area), residual.maxComponentArea, 1..5000,
                { value -> modify { it.copy(residualCleanup = it.residualCleanup.copy(maxComponentArea = value)) } }, "quality-component-area")
            QualityScore(stringResource(R.string.quality_score_ratio), residual.minScorePixelRatio,
                { value -> modify { it.copy(residualCleanup = it.residualCleanup.copy(minScorePixelRatio = value)) } }, "quality-score-ratio")
        }
    }
    val noise = composition.noiseCleanup
    SettingsSection {
        item {
            SegmentedToggle(stringResource(R.string.quality_noise_section), noise.enabled,
                { value -> modify { it.copy(noiseCleanup = it.noiseCleanup.copy(enabled = value)) } }, "quality-noise-enabled",
                stringResource(R.string.quality_noise_warning))
        }
        if (noise.enabled) {
            fields {
                QualityInt(stringResource(R.string.quality_noise_area), noise.maxNoiseArea, 1..200,
                    { value -> modify { it.copy(noiseCleanup = it.noiseCleanup.copy(maxNoiseArea = value)) } }, "quality-noise-area")
                QualityScore(stringResource(R.string.quality_noise_score), noise.minScoreEvidence,
                    { value -> modify { it.copy(noiseCleanup = it.noiseCleanup.copy(minScoreEvidence = value)) } }, "quality-noise-score")
            }
            item {
                SegmentedToggle(stringResource(R.string.quality_near_ai_erased), noise.requireNearAiErased,
                    { value -> modify { it.copy(noiseCleanup = it.noiseCleanup.copy(requireNearAiErased = value)) } }, "quality-near-ai-erased")
            }
            if (noise.requireNearAiErased) fields {
                QualityInt(stringResource(R.string.quality_neighbor_distance), noise.maxNeighborDistance, 1..12,
                    { value -> modify { it.copy(noiseCleanup = it.noiseCleanup.copy(maxNeighborDistance = value)) } }, "quality-noise-distance")
            }
        }
    }
}
