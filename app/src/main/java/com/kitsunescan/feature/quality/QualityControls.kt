package com.kitsunescan.feature.quality

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.ScanGlyph
import com.kitsunescan.core.designsystem.ScanIcon
import com.kitsunescan.core.designsystem.ScanSpacing
import com.kitsunescan.engine.ai.*
import com.kitsunescan.restoration.*
import com.kitsunescan.feature.settings.SettingsSection
import com.kitsunescan.feature.settings.SettingsChoice
import com.kitsunescan.feature.settings.SettingsSlider
import kotlin.math.roundToInt

@Composable
internal fun QualityInt(
    label: String, value: Int, range: IntRange, onChange: (Int) -> Unit,
    tag: String, increment: Int = 1, enabled: Boolean = true
) {
    // Large areas use text entry instead of thousands of slider ticks.
    if (range.last - range.first > 200) {
        // Keep incomplete input editable, but never cache a submitted value over the stored one.
        var draft by remember(value) { mutableStateOf<String?>(null) }
        // A floating label can escape the clipped segment when 200% text wraps.
        Text(label, style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(horizontal = ScanSpacing.page).padding(top = ScanSpacing.small)
                .clearAndSetSemantics { })
        OutlinedTextField(
            value = draft ?: value.toString(), onValueChange = { next ->
                val parsed = next.toIntOrNull()?.takeIf { it in range }
                draft = if (parsed == null) next else null
                if (parsed != null && parsed != value) onChange(parsed)
            },
            singleLine = true, enabled = enabled, isError = draft != null,
            supportingText = { Text(range.first.toString() + "–" + range.last) },
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
            modifier = Modifier.fillMaxWidth().padding(horizontal = ScanSpacing.page, vertical = ScanSpacing.small)
                .onFocusChanged { if (!it.isFocused) draft = null }.testTag(tag)
                .semantics { contentDescription = label }
        )
    } else {
        val count = (range.last - range.first) / increment
        fun actual(step: Float) = (range.first + step.roundToInt() * increment).coerceIn(range.first, range.last)
        SettingsSlider(label, ((value - range.first) / increment).toFloat(), 0f..count.toFloat(),
            (count - 1).coerceAtLeast(0), tag, { actual(it).toString() }, enabled) { onChange(actual(it)) }
    }
}

@Composable
internal fun QualityScore(label: String, value: Float, onChange: (Float) -> Unit, tag: String) {
    SettingsSlider(label, value, 0f..1f, 99, tag, { String.format(java.util.Locale.ROOT, "%.2f", it) }) {
        onChange((it * 100).roundToInt() / 100f)
    }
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

internal fun PaperMode.labelId() = when (this) {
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
    SettingsSection {
        fields {
            QualityInt(stringResource(R.string.quality_window), config.window, 11..151,
                { onChange(config.copy(window = it)) }, "quality-window", increment = 2)
            QualityInt(stringResource(R.string.quality_offset), config.offset, 0..30,
                { onChange(config.copy(offset = it)) }, "quality-offset")
        }
        item {
            SettingsChoice(stringResource(R.string.quality_scale_window), ScaleWindowOverride.entries, config.scaleWindowOverride,
                    { stringResource(when (it) {
                        ScaleWindowOverride.AUTO -> R.string.quality_auto
                        ScaleWindowOverride.ON -> R.string.quality_on
                        ScaleWindowOverride.OFF -> R.string.quality_off
                    }) }, { onChange(config.copy(scaleWindowOverride = it)) }, tag = "quality-scale-window")
        }
    }
}
