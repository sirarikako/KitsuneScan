package com.kitsunescan.feature.editor

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.kitsunescan.R
import com.kitsunescan.engine.ai.QualityPreset
import com.kitsunescan.engine.ai.QualityPresetResolver
import com.kitsunescan.feature.quality.QualityChoices
import com.kitsunescan.feature.quality.QualitySwitch
import com.kitsunescan.feature.quality.titleId
import com.kitsunescan.restoration.AiMaskExpansionMode
import com.kitsunescan.restoration.AiOutputMode
import com.kitsunescan.restoration.QualityComposition
import kotlin.math.roundToInt

@Composable
internal fun ComparisonQualityControls(
    edit: CandidateQualityEdit,
    enabled: Boolean,
    onPreset: (QualityPreset) -> Unit,
    onAdjust: (QualityComposition, Boolean) -> Unit,
    onReset: () -> Unit
) {
    var advanced by rememberSaveable { mutableStateOf(false) }
    val c = edit.composition
    QualityChoices(stringResource(R.string.quality_mode_title), QualityPreset.entries, edit.preset,
        { stringResource(it.titleId()) }, onPreset, enabled = { enabled && !edit.dragging }, tag = "compare-preset")
    Text(stringResource(R.string.quality_score_desc), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    ComparisonScoreSlider(
        stringResource(R.string.quality_handwriting_threshold), c.handwritingThreshold,
        enabled && c.mode != AiOutputMode.FULL, "compare-handwriting-threshold"
    ) { value, dragging -> onAdjust(QualityPresetResolver.withHandwritingThreshold(c, value), dragging) }
    if (c.mode == AiOutputMode.FULL) {
        Text(stringResource(R.string.compare_full_threshold_disabled), style = MaterialTheme.typography.bodySmall)
    }
    if (edit.dragging && !c.hasSpatialPostprocessing) {
        Text(stringResource(if (edit.preview == null) R.string.compare_drag_preview_loading else R.string.compare_drag_pending),
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("compare-drag-pending"))
    }
    if (edit.dragging && c.hasSpatialPostprocessing) {
        Text(stringResource(R.string.compare_spatial_on_release), style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("compare-spatial-on-release"))
    }
    QualitySwitch(stringResource(R.string.compare_quality_advanced), advanced,
        { advanced = it }, "compare-quality-advanced", enabled = enabled && !edit.dragging)
    if (advanced) {
        // An existing S18 HARD_ERASE preset is visible, but S13 offers no independent hard-erase selection.
        val modes = listOf(AiOutputMode.FULL, AiOutputMode.MASKED, AiOutputMode.HYBRID) +
            listOf(c.mode).filter { it == AiOutputMode.HARD_ERASE }
        QualityChoices(stringResource(R.string.quality_output_mode), modes, c.mode,
            { mode -> stringResource(when (mode) {
                AiOutputMode.FULL -> R.string.quality_full
                AiOutputMode.MASKED -> R.string.quality_masked
                AiOutputMode.HARD_ERASE -> R.string.quality_hard_erase
                AiOutputMode.HYBRID -> R.string.quality_hybrid
            }) },
            { onAdjust(QualityPresetResolver.withMode(c, it), false) },
            enabled = { enabled && !edit.dragging && it != AiOutputMode.HARD_ERASE },
            tag = "compare-output-mode")
        if (c.mode == AiOutputMode.HYBRID) {
            ComparisonScoreSlider(stringResource(R.string.quality_hard_threshold), c.hardEraseThreshold,
                enabled, "compare-hard-threshold") { value, dragging ->
                onAdjust(QualityPresetResolver.withHardEraseThreshold(c, value), dragging)
            }
        }
        QualitySwitch(stringResource(R.string.quality_connected),
            c.expansionMode == AiMaskExpansionMode.HYSTERESIS_CONNECTED,
            { checked -> onAdjust(QualityPresetResolver.withExpansion(c,
                if (checked) AiMaskExpansionMode.HYSTERESIS_CONNECTED else AiMaskExpansionMode.NONE), false) },
            "compare-connected", enabled = enabled && !edit.dragging && c.mode != AiOutputMode.FULL,
            summary = if (c.expansionMode == AiMaskExpansionMode.MORPHOLOGICAL)
                stringResource(R.string.compare_morphological_retained) else null)
        if (c.expansionMode == AiMaskExpansionMode.HYSTERESIS_CONNECTED) {
            ComparisonDistanceSlider(stringResource(R.string.quality_connected_distance), c.connectedMaxDistance,
                enabled && c.mode != AiOutputMode.FULL, "compare-connected-distance") { value, dragging ->
                onAdjust(c.copy(connectedMaxDistance = value), dragging)
            }
        }
        QualitySwitch(stringResource(R.string.quality_residual_section), c.residualCleanup.enabled,
            { onAdjust(c.copy(residualCleanup = c.residualCleanup.copy(enabled = it)), false) },
            "compare-residual", enabled = enabled && !edit.dragging)
        QualitySwitch(stringResource(R.string.quality_noise_section), c.noiseCleanup.enabled,
            { onAdjust(c.copy(noiseCleanup = c.noiseCleanup.copy(enabled = it)), false) },
            "compare-noise", stringResource(R.string.quality_noise_warning), enabled && !edit.dragging)
        OutlinedButton(onClick = onReset, enabled = enabled && !edit.dragging,
            modifier = Modifier.fillMaxWidth().testTag("compare-quality-reset")) {
            Text(stringResource(R.string.compare_reset_mode))
        }
    }
}

@Composable
private fun ComparisonScoreSlider(
    label: String, value: Float, enabled: Boolean, tag: String,
    onChange: (Float, Boolean) -> Unit
) {
    // Value in the VM is authoritative; latestValue also covers rapid events before recomposition.
    var latestValue by remember { mutableFloatStateOf(value) }
    var activeDrag by remember { mutableStateOf(false) }
    val callback by rememberUpdatedState(onChange)
    LaunchedEffect(value) { if (!activeDrag) latestValue = value }
    DisposableEffect(Unit) { onDispose { if (activeDrag) callback(latestValue, false) } }
    Text(label + " · " + String.format(java.util.Locale.ROOT, "%.2f", latestValue),
        style = MaterialTheme.typography.labelLarge)
    Slider(value = latestValue, onValueChange = {
        activeDrag = true
        latestValue = (it * 20).roundToInt() / 20f
        callback(latestValue, true)
    }, onValueChangeFinished = { activeDrag = false; callback(latestValue, false) },
        valueRange = 0f..1f, steps = 19, enabled = enabled, modifier = Modifier.testTag(tag))
}

@Composable
private fun ComparisonDistanceSlider(label: String, value: Int, enabled: Boolean, tag: String,
    onChange: (Int, Boolean) -> Unit) {
    var latest by remember { mutableIntStateOf(value) }
    var activeDrag by remember { mutableStateOf(false) }
    val callback by rememberUpdatedState(onChange)
    LaunchedEffect(value) { if (!activeDrag) latest = value }
    DisposableEffect(Unit) { onDispose { if (activeDrag) callback(latest, false) } }
    Text(label + " · " + latest, style = MaterialTheme.typography.labelLarge)
    Slider(value = latest.toFloat(), onValueChange = {
        activeDrag = true
        latest = it.roundToInt().coerceIn(1, 12)
        callback(latest, true)
    }, onValueChangeFinished = { activeDrag = false; callback(latest, false) },
        valueRange = 1f..12f, steps = 10, enabled = enabled, modifier = Modifier.testTag(tag))
}
