package com.kitsunescan.feature.quality

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.ScanSpacing
import com.kitsunescan.engine.ai.*
import com.kitsunescan.restoration.*
import kotlin.math.roundToInt

internal fun QualityPreset.titleId(): Int = when (this) {
    QualityPreset.PRESERVE_CONTENT -> R.string.quality_preserve
    QualityPreset.BALANCED -> R.string.quality_balanced
    QualityPreset.REMOVE_HANDWRITING -> R.string.quality_remove
}

private fun QualityPreset.descriptionId(): Int = when (this) {
    QualityPreset.PRESERVE_CONTENT -> R.string.quality_preserve_desc
    QualityPreset.BALANCED -> R.string.quality_balanced_desc
    QualityPreset.REMOVE_HANDWRITING -> R.string.quality_remove_desc
}

@Composable
internal fun QualityPresetChoices(selected: QualityPreset, onSelect: (QualityPreset) -> Unit, enabled: Boolean = true) {
    Column(Modifier.selectableGroup()) {
        QualityPreset.entries.forEach { preset ->
            Row(
                Modifier.fillMaxWidth()
                    .selectable(selected == preset, enabled = enabled, role = Role.RadioButton, onClick = { onSelect(preset) })
                    .padding(vertical = 4.dp).testTag("quality-preset-" + preset.name),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected == preset, onClick = null, enabled = enabled)
                Spacer(Modifier.width(ScanSpacing.small))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(preset.titleId()), style = MaterialTheme.typography.bodyLarge)
                    Text(stringResource(preset.descriptionId()), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun QualitySection(title: String) {
    Text(title, style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = ScanSpacing.small))
}

@Composable
internal fun <T> QualityChoices(
    title: String, values: List<T>, selected: T, label: @Composable (T) -> String,
    onSelect: (T) -> Unit, enabled: (T) -> Boolean = { true }, tag: String
) {
    Column {
        Text(title, style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
            values.forEach { value ->
                FilterChip(selected = value == selected, onClick = { onSelect(value) },
                    enabled = enabled(value), label = { Text(label(value)) },
                    modifier = Modifier.testTag(tag + "-" + value.toString()))
            }
        }
    }
}

@Composable
internal fun QualityInt(
    label: String, value: Int, range: IntRange, onChange: (Int) -> Unit,
    tag: String, increment: Int = 1, enabled: Boolean = true
) {
    // Large areas use text entry instead of thousands of slider ticks.
    if (range.last - range.first > 200) {
        var text by remember(value) { mutableStateOf(value.toString()) }
        val parsed = text.toIntOrNull()
        val valid = parsed != null && parsed in range
        OutlinedTextField(
            value = text, onValueChange = { next ->
                text = next
                next.toIntOrNull()?.takeIf { it in range }?.let(onChange)
            },
            label = { Text(label) }, singleLine = true, enabled = enabled, isError = !valid,
            supportingText = { Text(range.first.toString() + "–" + range.last) },
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
            modifier = Modifier.fillMaxWidth().testTag(tag)
        )
    } else {
        val count = (range.last - range.first) / increment
        var pending by remember(value) { mutableFloatStateOf(((value - range.first) / increment).toFloat()) }
        val shown = (range.first + pending.roundToInt() * increment).coerceIn(range.first, range.last)
        Text(label + " · " + shown, style = MaterialTheme.typography.labelLarge)
        Slider(value = pending, onValueChange = { pending = it },
            onValueChangeFinished = { onChange((range.first + pending.roundToInt() * increment).coerceIn(range.first, range.last)) },
            valueRange = 0f..count.toFloat(), steps = (count - 1).coerceAtLeast(0),
            enabled = enabled, modifier = Modifier.testTag(tag))
    }
}

@Composable
internal fun QualityScore(label: String, value: Float, onChange: (Float) -> Unit, tag: String) {
    var pending by remember(value) { mutableFloatStateOf(value) }
    Text(label + " · " + String.format(java.util.Locale.ROOT, "%.2f", pending), style = MaterialTheme.typography.labelLarge)
    Slider(value = pending, onValueChange = { pending = it },
        onValueChangeFinished = { onChange((pending * 100).roundToInt() / 100f) },
        valueRange = 0f..1f, steps = 99, modifier = Modifier.testTag(tag))
}

@Composable
internal fun QualitySwitch(label: String, value: Boolean, onChange: (Boolean) -> Unit,
    tag: String, summary: String? = null, enabled: Boolean = true) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Switch) { onChange(!value) }
        .padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            if (summary != null) Text(summary, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = value, onCheckedChange = onChange, enabled = enabled, modifier = Modifier.testTag(tag))
    }
}

@Composable
internal fun QualityScaleChoices(mode: QualityScaleMode, onChange: (QualityScaleMode) -> Unit,
    width: Int? = null, height: Int? = null, enabled: Boolean = true) {
    QualityChoices(stringResource(R.string.quality_scale), QualityScaleMode.entries, mode,
        label = { item -> item.factor?.let { it.toString().removeSuffix(".0") + "×" }
            ?: stringResource(R.string.quality_auto) },
        onSelect = onChange,
        enabled = { item -> enabled && (width == null || height == null ||
            runCatching { RestorationScalePlanner.plan(width, height, item) }.isSuccess) },
        tag = "quality-scale")
}

@Composable
internal fun QualityPreprocessing(config: QualityPresetConfig, onChange: (QualityPresetConfig) -> Unit,
    full: Boolean, width: Int? = null, height: Int? = null, enabled: Boolean = true) {
    QualityInt(stringResource(R.string.quality_window), config.window, 11..151,
        { onChange(config.copy(window = it)) }, "quality-window", increment = 2, enabled = enabled)
    QualityInt(stringResource(R.string.quality_offset), config.offset, 0..30,
        { onChange(config.copy(offset = it)) }, "quality-offset", enabled = enabled)
    QualityScaleChoices(config.scaleMode, { onChange(config.copy(scaleMode = it)) }, width, height, enabled)
    if (width != null && height != null) {
        val plan = runCatching { RestorationScalePlanner.plan(width, height, config.scaleMode) }.getOrNull()
        Text(
            if (plan != null) stringResource(R.string.quality_scale_estimate, plan.scale.toString(), plan.width, plan.height, plan.pixels)
            else stringResource(R.string.quality_pixel_limit),
            color = if (plan != null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("quality-scale-estimate")
        )
    }
    if (full) {
        QualityChoices(stringResource(R.string.quality_interpolation), ScaleInterpolation.entries, config.interpolation,
            { it.name }, { onChange(config.copy(interpolation = it)) }, tag = "quality-interpolation")
        QualityChoices(stringResource(R.string.quality_scale_window), ScaleWindowOverride.entries, config.scaleWindowOverride,
            { stringResource(when (it) {
                ScaleWindowOverride.AUTO -> R.string.quality_auto
                ScaleWindowOverride.ON -> R.string.quality_on
                ScaleWindowOverride.OFF -> R.string.quality_off
            }) }, { onChange(config.copy(scaleWindowOverride = it)) }, tag = "quality-scale-window")
    }
    QualitySwitch(stringResource(R.string.quality_mirror), config.mirror == MirrorEnhancement.HORIZONTAL_FLIP,
        { onChange(config.copy(mirror = if (it) MirrorEnhancement.HORIZONTAL_FLIP else MirrorEnhancement.NONE)) },
        "quality-mirror", stringResource(R.string.quality_mirror_desc), enabled)
}

/** The two S11 entry points share this transient configuration; only preset selection is remembered. */
@Composable
internal fun QualitySheetControls(
    parameters: LocalRestorationParameters,
    select: (QualityPreset) -> Unit,
    width: Int? = null,
    height: Int? = null,
    enabled: Boolean = true
): LocalRestorationParameters {
    val preset = parameters.preset ?: QualityPreset.BALANCED
    val base = if (parameters.preset != null) parameters.effectiveQuality else QualityPresetConfig.factory(preset)
    var window by rememberSaveable(preset, base) { mutableIntStateOf(base.window) }
    var offset by rememberSaveable(preset, base) { mutableIntStateOf(base.offset) }
    var scaleName by rememberSaveable(preset, base) { mutableStateOf(base.scaleMode.name) }
    var mirrored by rememberSaveable(preset, base) { mutableStateOf(base.mirror == MirrorEnhancement.HORIZONTAL_FLIP) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    val config = base.copy(window = window, offset = offset, scaleMode = QualityScaleMode.valueOf(scaleName),
        mirror = if (mirrored) MirrorEnhancement.HORIZONTAL_FLIP else MirrorEnhancement.NONE)
    QualitySection(stringResource(R.string.quality_mode_title))
    QualityPresetChoices(preset, select, enabled)
    QualitySwitch(stringResource(R.string.quality_this_task), advanced, { advanced = it }, "quality-advanced",
        stringResource(R.string.quality_this_task_desc), enabled)
    if (advanced) {
        QualityPreprocessing(config, { changed ->
            window = changed.window
            offset = changed.offset
            scaleName = changed.scaleMode.name
            mirrored = changed.mirror == MirrorEnhancement.HORIZONTAL_FLIP
        }, full = false, width = width, height = height, enabled = enabled)
    } else if (width != null && height != null && runCatching {
            RestorationScalePlanner.plan(width, height, config.scaleMode)
        }.isFailure) {
        Text(stringResource(R.string.quality_pixel_limit), color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag("quality-scale-estimate"))
    }
    return parameters.withPreset(preset, config)
}
