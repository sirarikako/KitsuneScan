package com.kitsunescan.feature.quality

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.ScanGlyph
import com.kitsunescan.core.designsystem.ScanIcon
import com.kitsunescan.core.designsystem.ScanSpacing
import com.kitsunescan.engine.ai.*
import com.kitsunescan.restoration.*
import kotlin.math.roundToInt

internal fun QualityPreset.titleId(): Int = when (this) {
    QualityPreset.PRESERVE_CONTENT -> R.string.quality_preserve
    QualityPreset.BALANCED -> R.string.quality_balanced
    QualityPreset.REMOVE_HANDWRITING -> R.string.quality_remove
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
    }
    QualitySwitch(stringResource(R.string.quality_mirror), config.mirror == MirrorEnhancement.HORIZONTAL_FLIP,
        { onChange(config.copy(mirror = if (it) MirrorEnhancement.HORIZONTAL_FLIP else MirrorEnhancement.NONE)) },
        "quality-mirror", stringResource(R.string.quality_mirror_desc), enabled)
}

@Composable
internal fun QualitySheetControls(
    parameters: LocalRestorationParameters,
    choice: ProcessingChoice,
    onChoiceChanged: (ProcessingChoice) -> Unit,
    width: Int? = null,
    height: Int? = null,
    enabled: Boolean = true
): LocalRestorationParameters {
    val options = parameters.paper
    var expanded by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = ScanSpacing.touch).testTag("paper-mode")
            .clickable(enabled = enabled, role = Role.Button) { expanded = true },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.paper_mode), Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyMedium)
        Box(Modifier.weight(1f, fill = false)) {
            val colors = MaterialTheme.colorScheme
            Surface(
                shape = MaterialTheme.shapes.small,
                color = colors.primaryContainer,
                contentColor = colors.onPrimaryContainer
            ) {
                Row(Modifier.heightIn(min = 40.dp).padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(choice.mode.labelId()), Modifier.weight(1f, fill = false).testTag("paper-current"),
                        style = MaterialTheme.typography.labelLarge)
                    ScanGlyph(ScanIcon.EXPAND_MORE)
                }
            }
            DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                listOf(PaperMode.AUTO, PaperMode.COLOR_ENHANCEMENT, PaperMode.GAUSSIAN_BINARY, PaperMode.NONE).forEach { mode ->
                    DropdownMenuItem(text = { Text(stringResource(mode.labelId())) },
                        trailingIcon = { if (choice.mode == mode) ScanGlyph(ScanIcon.CHECK) },
                        onClick = { expanded = false; onChoiceChanged(choice.copy(mode = mode)) },
                        modifier = Modifier.testTag("paper-" + mode.name))
                }
            }
        }
    }
    val edgesAvailable = options.edges.removeBorder || options.edges.compensateShadow
    QualitySwitch(stringResource(R.string.paper_edges), choice.edges && edgesAvailable,
        { onChoiceChanged(choice.copy(edges = it)) }, "paper-edges",
        stringResource(if (edgesAvailable) R.string.paper_edges_desc else R.string.paper_no_edges),
        enabled && edgesAvailable)
    QualitySwitch(stringResource(R.string.paper_ink), choice.ink,
        { onChoiceChanged(choice.copy(ink = it)) }, "paper-ink", stringResource(options.ink.colors.labelId()), enabled)
    if (width != null && height != null && runCatching {
            RestorationScalePlanner.plan(width, height, parameters.effectiveQuality.scaleMode)
        }.isFailure) {
        Text(stringResource(R.string.quality_pixel_limit), color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag("quality-scale-estimate"))
    }
    return parameters.withChoice(choice)
}

private fun PaperMode.labelId() = when (this) {
    PaperMode.AUTO -> R.string.paper_auto
    PaperMode.NONE -> R.string.paper_none
    PaperMode.COLOR_ENHANCEMENT -> R.string.paper_enhance
    PaperMode.GAUSSIAN_BINARY -> R.string.paper_binary
}

internal fun InkColors.labelId() = when (this) {
    InkColors.RED -> R.string.paper_red
    InkColors.BLUE -> R.string.paper_blue
    InkColors.RED_BLUE -> R.string.paper_both
}

@Composable
internal fun GaussianSettings(config: QualityPresetConfig, onChange: (QualityPresetConfig) -> Unit) {
    QualityInt(stringResource(R.string.quality_window), config.window, 11..151,
        { onChange(config.copy(window = it)) }, "quality-window", increment = 2)
    QualityInt(stringResource(R.string.quality_offset), config.offset, 0..30,
        { onChange(config.copy(offset = it)) }, "quality-offset")
    QualityChoices(stringResource(R.string.quality_scale_window), ScaleWindowOverride.entries, config.scaleWindowOverride,
            { stringResource(when (it) {
                ScaleWindowOverride.AUTO -> R.string.quality_auto
                ScaleWindowOverride.ON -> R.string.quality_on
                ScaleWindowOverride.OFF -> R.string.quality_off
            }) }, { onChange(config.copy(scaleWindowOverride = it)) }, tag = "quality-scale-window")
}
