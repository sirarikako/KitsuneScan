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
import com.kitsunescan.core.designsystem.ScanSpacing
import com.kitsunescan.engine.ai.*
import com.kitsunescan.restoration.*
import kotlin.math.roundToInt

@Composable
private fun PaperGroup(title: Int, tag: String, reset: () -> Unit, content: @Composable () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth().testTag(tag)) {
        Text(stringResource(title), Modifier.weight(1f))
        Text(if (expanded) "−" else "+")
    }
    if (expanded) {
        content()
        OutlinedButton(onClick = reset, modifier = Modifier.testTag("$tag-reset")) {
            Text(stringResource(R.string.paper_reset))
        }
    }
    HorizontalDivider()
}

@Composable
private fun Decimal(label: String, value: Double, range: IntRange, tag: String, change: (Double) -> Unit) {
    var step by remember(value) { mutableFloatStateOf((value * 100).roundToInt().toFloat()) }
    Text(label + " · " + String.format(java.util.Locale.ROOT, "%.2f", step / 100), style = MaterialTheme.typography.labelLarge)
    Slider(value = step, onValueChange = { step = it }, onValueChangeFinished = { change(step.roundToInt() / 100.0) },
        valueRange = range.first.toFloat()..range.last.toFloat(), steps = range.last - range.first - 1,
        modifier = Modifier.testTag(tag))
}

@Composable
internal fun PaperSettings(preferences: LocalAiPreferences) {
    val params by preferences.state.collectAsStateWithLifecycle()
    val p = params.paper
    val e = p.enhancement
    val b = p.edges
    val ink = p.ink
    fun enhance(next: ColorEnhancementOptions) = preferences.updatePaper { it.copy(enhancement = next) }
    fun edges(next: BorderCleanupOptions) = preferences.updatePaper { it.copy(edges = next) }
    fun color(next: ColorPreeraseOptions) = preferences.updatePaper { it.copy(ink = next) }

    Column(Modifier.fillMaxWidth().padding(horizontal = ScanSpacing.page),
        verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
        QualitySection(stringResource(R.string.paper_defaults))
        QualitySheetControls(params, params.choice, preferences::setChoice)
        Text(stringResource(R.string.paper_auto_desc), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.paper_details_desc), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { preferences.setChoice(ProcessingChoice(PaperMode.AUTO, true, false)) }) {
            Text(stringResource(R.string.paper_reset))
        }
        PaperGroup(R.string.paper_enhance, "settings-enhance", { enhance(PaperConfig.defaults.enhancement) }) {
            QualityInt(stringResource(R.string.paper_background), e.backgroundEdge, 160..640,
                { enhance(e.copy(backgroundEdge = it)) }, "paper-background")
            QualityInt(stringResource(R.string.paper_close), e.closingKernel, 3..41,
                { enhance(e.copy(closingKernel = it)) }, "paper-close", increment = 2)
            QualityInt(stringResource(R.string.paper_blur), e.smoothingKernel, 3..51,
                { enhance(e.copy(smoothingKernel = it)) }, "paper-blur", increment = 2)
            QualitySwitch(stringResource(R.string.paper_sharpen), e.sharpen,
                { enhance(e.copy(sharpen = it)) }, "paper-sharpen")
            if (e.sharpen) {
                Decimal(stringResource(R.string.paper_amount), e.amount, 0..150, "paper-amount") { enhance(e.copy(amount = it)) }
                Decimal(stringResource(R.string.paper_sigma), e.minimumSigma, 30..200, "paper-sigma") { enhance(e.copy(minimumSigma = it)) }
                QualityInt(stringResource(R.string.paper_divisor), e.sigmaDivisor, 800..3200,
                    { enhance(e.copy(sigmaDivisor = it)) }, "paper-divisor")
            }
            Decimal(stringResource(R.string.paper_black), e.blackClip, 0..40, "paper-black") { enhance(e.copy(blackClip = it)) }
            Decimal(stringResource(R.string.paper_white), e.whiteClip, 70..100, "paper-white") { enhance(e.copy(whiteClip = it)) }
            Decimal("Gamma", e.gamma, 50..300, "paper-gamma") { enhance(e.copy(gamma = it)) }
        }
        PaperGroup(R.string.paper_binary, "settings-gaussian", {
            val defaults = QualityPresetConfig.factory(QualityPreset.BALANCED)
            preferences.updatePreset(QualityPreset.BALANCED) {
                it.copy(window = defaults.window, offset = defaults.offset, scaleWindowOverride = defaults.scaleWindowOverride)
            }
        }) {
            GaussianSettings(params.effectiveQuality) { next -> preferences.updatePreset(QualityPreset.BALANCED) { next } }
        }
        PaperGroup(R.string.paper_edges, "settings-edges", { edges(BorderCleanupOptions()) }) {
            QualitySwitch(stringResource(R.string.paper_remove), b.removeBorder,
                { edges(b.copy(removeBorder = it)) }, "paper-remove")
            QualitySwitch(stringResource(R.string.paper_shadow), b.compensateShadow,
                { edges(b.copy(compensateShadow = it)) }, "paper-shadow")
            QualityChoices(stringResource(R.string.paper_strength), BorderCleanupStrength.entries, b.strength,
                { stringResource(when (it) {
                    BorderCleanupStrength.CONSERVATIVE -> R.string.paper_soft
                    BorderCleanupStrength.BALANCED -> R.string.paper_balanced
                    BorderCleanupStrength.STRONG -> R.string.paper_strong
                }) }, { edges(b.copy(strength = it)) }, tag = "paper-strength")
            Decimal(stringResource(R.string.paper_depth), b.boundary.maxSearchPercent, 200..800, "paper-depth") {
                edges(b.copy(boundary = b.boundary.copy(maxSearchPercent = it)))
            }
            QualitySwitch(stringResource(R.string.paper_residual), b.boundary.cleanupResidual,
                { edges(b.copy(boundary = b.boundary.copy(cleanupResidual = it))) }, "paper-residual")
            QualitySwitch(stringResource(R.string.paper_text), b.protectStrokes,
                { edges(b.copy(protectStrokes = it)) }, "paper-text")
            QualitySwitch(stringResource(R.string.paper_color), b.protectColor,
                { edges(b.copy(protectColor = it)) }, "paper-color")
            Decimal(stringResource(R.string.paper_legacy), b.searchPercent, 50..500, "paper-legacy") {
                edges(b.copy(searchPercent = it))
            }
            QualityInt(stringResource(R.string.paper_dark), b.darkThreshold, 30..200,
                { edges(b.copy(darkThreshold = it)) }, "paper-dark")
            QualityInt(stringResource(R.string.paper_transition), b.transitionPixels, 1..10,
                { edges(b.copy(transitionPixels = it)) }, "paper-transition")
        }
        PaperGroup(R.string.paper_ink, "settings-ink", { color(ColorPreeraseOptions()) }) {
            Text(stringResource(R.string.paper_warning), style = MaterialTheme.typography.bodySmall)
            QualityChoices(stringResource(R.string.paper_target), InkColors.entries, ink.colors,
                { stringResource(it.labelId()) }, { color(ink.copy(colors = it)) }, tag = "ink-target")
            QualityChoices(stringResource(R.string.paper_method), InkDetection.entries, ink.method,
                { when (it) {
                    InkDetection.COMBINED -> stringResource(R.string.paper_combo)
                    InkDetection.LOCAL -> stringResource(R.string.paper_local)
                    else -> it.name
                } }, { color(ink.copy(method = it)) }, tag = "ink-method")
            QualityInt(stringResource(R.string.paper_sensitivity), ink.strength, 0..100,
                { color(ink.copy(strength = it)) }, "ink-strength")
            QualityInt(stringResource(R.string.paper_dilation), ink.dilation, 0..3,
                { color(ink.copy(dilation = it)) }, "ink-dilation")
        }
    }
}
