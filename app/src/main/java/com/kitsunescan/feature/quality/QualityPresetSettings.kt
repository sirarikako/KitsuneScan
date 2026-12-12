package com.kitsunescan.feature.quality

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.R
import com.kitsunescan.core.data.LocalAiPreferences
import com.kitsunescan.core.designsystem.ScanDialog
import com.kitsunescan.core.designsystem.ScanDialogAction
import com.kitsunescan.core.designsystem.ScanDialogActionRole
import com.kitsunescan.core.designsystem.ScanSpacing
import com.kitsunescan.engine.ai.QualityPreset
import com.kitsunescan.engine.ai.QualityPresetResolver
import com.kitsunescan.restoration.*

@Composable
internal fun QualityPresetSettingsContent(preferences: LocalAiPreferences) {
    val presets by preferences.presets.collectAsStateWithLifecycle()
    var selectedName by rememberSaveable { mutableStateOf(QualityPreset.BALANCED.name) }
    val selected = QualityPreset.valueOf(selectedName)
    val config = presets.getValue(selected)
    val composition = config.composition
    var confirmReset by rememberSaveable { mutableStateOf(false) }

    fun modify(transform: (QualityComposition) -> QualityComposition) {
        preferences.updatePreset(selected) { it.copy(composition = transform(it.composition)) }
    }
    key(selected) {
    Column(Modifier.fillMaxWidth().padding(horizontal = ScanSpacing.page),
        verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
        QualityChoices(stringResource(R.string.quality_mode_title), QualityPreset.entries, selected,
            { stringResource(it.titleId()) }, { selectedName = it.name }, tag = "quality-settings-preset")
        Text(stringResource(R.string.quality_balanced_only), modifier = Modifier.testTag("quality-balanced-only"),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(R.string.quality_future_only), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        QualitySection(stringResource(R.string.quality_preprocess_section))
        if (selected != QualityPreset.BALANCED) {
            GaussianSettings(config) { next -> preferences.updatePreset(selected) { next } }
        }
        QualityPreprocessing(config, { next -> preferences.updatePreset(selected) { next } }, full = true)
        HorizontalDivider()
        QualitySection(stringResource(R.string.quality_composition_section))
        QualityChoices(stringResource(R.string.quality_output_mode), AiOutputMode.entries, composition.mode,
            { stringResource(when (it) {
                AiOutputMode.FULL -> R.string.quality_full
                AiOutputMode.MASKED -> R.string.quality_masked
                AiOutputMode.HARD_ERASE -> R.string.quality_hard_erase
                AiOutputMode.HYBRID -> R.string.quality_hybrid
            }) }, { value -> modify { QualityPresetResolver.withMode(it, value) } }, tag = "quality-output-mode")
        if (composition.mode != AiOutputMode.FULL) {
            Text(stringResource(R.string.quality_score_desc), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            QualityScore(stringResource(R.string.quality_handwriting_threshold), composition.handwritingThreshold,
                { value -> modify { QualityPresetResolver.withHandwritingThreshold(it, value) } }, "quality-handwriting-threshold")
            if (composition.mode == AiOutputMode.HYBRID) {
                QualityScore(stringResource(R.string.quality_hard_threshold), composition.hardEraseThreshold,
                    { value -> modify { QualityPresetResolver.withHardEraseThreshold(it, value) } }, "quality-hard-threshold")
            }
            HorizontalDivider()
            QualitySection(stringResource(R.string.quality_expansion_section))
            QualityChoices(stringResource(R.string.quality_expansion_mode), AiMaskExpansionMode.entries, composition.expansionMode,
                { stringResource(when (it) {
                    AiMaskExpansionMode.NONE -> R.string.quality_none
                    AiMaskExpansionMode.MORPHOLOGICAL -> R.string.quality_morphological
                    AiMaskExpansionMode.HYSTERESIS_CONNECTED -> R.string.quality_connected
                }) }, { value -> modify { QualityPresetResolver.withExpansion(it, value) } }, tag = "quality-expansion-mode")
            if (composition.expansionMode != AiMaskExpansionMode.NONE && composition.mode == AiOutputMode.HYBRID) {
                QualityChoices(stringResource(R.string.quality_expansion_target), AiMaskExpansionTarget.entries, composition.expansionTarget,
                    { stringResource(when (it) {
                        AiMaskExpansionTarget.REPLACEMENT_ONLY -> R.string.quality_replacement_only
                        AiMaskExpansionTarget.HARD_ERASE_ONLY -> R.string.quality_hard_only
                        AiMaskExpansionTarget.BOTH -> R.string.quality_both
                    }) }, { value -> modify { it.copy(expansionTarget = value) } }, tag = "quality-expansion-target")
            }
            if (composition.expansionMode == AiMaskExpansionMode.MORPHOLOGICAL) {
                QualityInt(stringResource(R.string.quality_dilation), composition.dilationRadius, 0..8,
                    { value -> modify { it.copy(dilationRadius = value) } }, "quality-dilation")
            }
            if (composition.expansionMode == AiMaskExpansionMode.HYSTERESIS_CONNECTED) {
                QualityScore(stringResource(R.string.quality_seed), composition.connectedSeedThreshold,
                    { value -> modify { QualityPresetResolver.withSeed(it, value) } }, "quality-seed")
                QualityScore(stringResource(R.string.quality_candidate), composition.connectedCandidateThreshold,
                    { value -> modify { QualityPresetResolver.withCandidate(it, value) } }, "quality-candidate")
                QualityInt(stringResource(R.string.quality_connected_distance), composition.connectedMaxDistance, 1..12,
                    { value -> modify { it.copy(connectedMaxDistance = value) } }, "quality-connected-distance")
                QualitySwitch(stringResource(R.string.quality_near_original), composition.connectedRestrictNearOriginalInk,
                    { value -> modify { it.copy(connectedRestrictNearOriginalInk = value) } }, "quality-near-original")
            }
        }

        HorizontalDivider()
        QualitySection(stringResource(R.string.quality_residual_section))
        val residual = composition.residualCleanup
        QualitySwitch(stringResource(R.string.quality_residual_section), residual.enabled,
            { value -> modify { it.copy(residualCleanup = it.residualCleanup.copy(enabled = value)) } }, "quality-residual-enabled")
        if (residual.enabled) {
            QualityScore(stringResource(R.string.quality_residual_score), residual.minCandidateScore,
                { value -> modify { it.copy(residualCleanup = it.residualCleanup.copy(minCandidateScore = value)) } }, "quality-residual-score")
            QualityInt(stringResource(R.string.quality_neighbor_distance), residual.maxNeighborDistance, 1..12,
                { value -> modify { it.copy(residualCleanup = it.residualCleanup.copy(maxNeighborDistance = value)) } }, "quality-residual-distance")
            QualityInt(stringResource(R.string.quality_component_area), residual.maxComponentArea, 1..5000,
                { value -> modify { it.copy(residualCleanup = it.residualCleanup.copy(maxComponentArea = value)) } }, "quality-component-area")
            QualityScore(stringResource(R.string.quality_score_ratio), residual.minScorePixelRatio,
                { value -> modify { it.copy(residualCleanup = it.residualCleanup.copy(minScorePixelRatio = value)) } }, "quality-score-ratio")
        }
        HorizontalDivider()
        QualitySection(stringResource(R.string.quality_noise_section))
        val noise = composition.noiseCleanup
        QualitySwitch(stringResource(R.string.quality_noise_section), noise.enabled,
            { value -> modify { it.copy(noiseCleanup = it.noiseCleanup.copy(enabled = value)) } }, "quality-noise-enabled",
            stringResource(R.string.quality_noise_warning))
        if (noise.enabled) {
            QualityInt(stringResource(R.string.quality_noise_area), noise.maxNoiseArea, 1..200,
                { value -> modify { it.copy(noiseCleanup = it.noiseCleanup.copy(maxNoiseArea = value)) } }, "quality-noise-area")
            QualityScore(stringResource(R.string.quality_noise_score), noise.minScoreEvidence,
                { value -> modify { it.copy(noiseCleanup = it.noiseCleanup.copy(minScoreEvidence = value)) } }, "quality-noise-score")
            QualitySwitch(stringResource(R.string.quality_near_ai_erased), noise.requireNearAiErased,
                { value -> modify { it.copy(noiseCleanup = it.noiseCleanup.copy(requireNearAiErased = value)) } }, "quality-near-ai-erased")
            if (noise.requireNearAiErased) {
                QualityInt(stringResource(R.string.quality_neighbor_distance), noise.maxNeighborDistance, 1..12,
                    { value -> modify { it.copy(noiseCleanup = it.noiseCleanup.copy(maxNeighborDistance = value)) } }, "quality-noise-distance")
            }
        }
        HorizontalDivider()
        OutlinedButton(onClick = { confirmReset = true }, modifier = Modifier.fillMaxWidth().testTag("quality-reset-preset")) {
            Text(stringResource(R.string.quality_reset_preset))
        }
        Spacer(Modifier.height(ScanSpacing.page))
    }
    }
    if (confirmReset) {
        ScanDialog(onDismissRequest = { confirmReset = false },
            title = { Text(stringResource(R.string.quality_reset_preset)) },
            text = { Text(stringResource(R.string.quality_reset_confirm, stringResource(selected.titleId()))) },
            confirmButton = {
                ScanDialogAction(ScanDialogActionRole.Destructive, onClick = {
                    preferences.resetPreset(selected)
                    confirmReset = false
                }, modifier = Modifier.testTag("quality-reset-confirm")) { Text(stringResource(R.string.quality_reset_preset)) }
            },
            dismissButton = {
                ScanDialogAction(ScanDialogActionRole.Secondary, onClick = { confirmReset = false }) {
                    Text(stringResource(R.string.cancel))
                }
            })
    }
}
