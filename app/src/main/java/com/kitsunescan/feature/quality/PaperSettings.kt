package com.kitsunescan.feature.quality

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.ScanSpacing
import com.kitsunescan.engine.ai.*
import com.kitsunescan.feature.settings.SettingsSection
import com.kitsunescan.feature.settings.SettingsChoice
import com.kitsunescan.feature.settings.SettingsSlider
import com.kitsunescan.feature.settings.SegmentedToggle
import com.kitsunescan.restoration.*
import kotlin.math.roundToInt

@Composable
private fun Decimal(label: String, value: Double, range: IntRange, tag: String, change: (Double) -> Unit) {
    SettingsSlider(label, (value * 100).roundToInt().toFloat(), range.first.toFloat()..range.last.toFloat(),
        range.last - range.first - 1, tag, { String.format(java.util.Locale.ROOT, "%.2f", it / 100) }) {
        change(it.roundToInt() / 100.0)
    }
}

@Composable
internal fun ProcessingDefaults(params: LocalRestorationParameters, change: (ProcessingChoice) -> Unit) {
    val choice = params.choice
    val options = params.paper
    val edgesAvailable = options.edges.removeBorder || options.edges.compensateShadow
    SettingsSection(stringResource(R.string.paper_defaults)) {
        item {
            SettingsChoice(stringResource(R.string.paper_mode),
                listOf(PaperMode.AUTO, PaperMode.COLOR_ENHANCEMENT, PaperMode.GAUSSIAN_BINARY, PaperMode.NONE),
                choice.mode, { stringResource(it.labelId()) }, { change(choice.copy(mode = it)) },
                tag = "settings-paper-mode", choiceTag = "settings-paper",
                hint = if (choice.mode == PaperMode.AUTO) stringResource(R.string.paper_auto_desc) else null)
        }
        item {
            SegmentedToggle(stringResource(R.string.paper_edges), choice.edges && edgesAvailable,
                { change(choice.copy(edges = it)) }, "paper-edges",
                stringResource(if (edgesAvailable) R.string.paper_edges_desc else R.string.paper_no_edges), edgesAvailable)
        }
        item {
            SegmentedToggle(stringResource(R.string.paper_ink), choice.ink, { change(choice.copy(ink = it)) },
                "paper-ink", stringResource(options.ink.colors.labelId()))
        }
    }
    Hint(R.string.paper_details_desc)
}

@Composable
internal fun Hint(text: Int) {
    Text(stringResource(text), Modifier.padding(horizontal = ScanSpacing.page, vertical = ScanSpacing.small),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun EnhancementSettings(e: ColorEnhancementOptions, enhance: (ColorEnhancementOptions) -> Unit) {
    SettingsSection {
        fields {
            QualityInt(stringResource(R.string.paper_background), e.backgroundEdge, 160..640,
                { enhance(e.copy(backgroundEdge = it)) }, "paper-background")
            QualityInt(stringResource(R.string.paper_close), e.closingKernel, 3..41,
                { enhance(e.copy(closingKernel = it)) }, "paper-close", increment = 2)
            QualityInt(stringResource(R.string.paper_blur), e.smoothingKernel, 3..51,
                { enhance(e.copy(smoothingKernel = it)) }, "paper-blur", increment = 2)
        }
        item {
            SegmentedToggle(stringResource(R.string.paper_sharpen), e.sharpen,
                { enhance(e.copy(sharpen = it)) }, "paper-sharpen")
        }
        if (e.sharpen) fields {
            Decimal(stringResource(R.string.paper_amount), e.amount, 0..150, "paper-amount") { enhance(e.copy(amount = it)) }
            Decimal(stringResource(R.string.paper_sigma), e.minimumSigma, 30..200, "paper-sigma") { enhance(e.copy(minimumSigma = it)) }
            QualityInt(stringResource(R.string.paper_divisor), e.sigmaDivisor, 800..3200,
                { enhance(e.copy(sigmaDivisor = it)) }, "paper-divisor")
        }
    }
    SettingsSection {
        fields {
            Decimal(stringResource(R.string.paper_black), e.blackClip, 0..40, "paper-black") { enhance(e.copy(blackClip = it)) }
            Decimal(stringResource(R.string.paper_white), e.whiteClip, 70..100, "paper-white") { enhance(e.copy(whiteClip = it)) }
            Decimal("Gamma", e.gamma, 50..300, "paper-gamma") { enhance(e.copy(gamma = it)) }
        }
    }
}

@Composable
internal fun EdgeSettings(b: BorderCleanupOptions, edges: (BorderCleanupOptions) -> Unit) {
    SettingsSection {
        item {
            SegmentedToggle(stringResource(R.string.paper_remove), b.removeBorder,
                { edges(b.copy(removeBorder = it)) }, "paper-remove")
        }
        item {
            SegmentedToggle(stringResource(R.string.paper_shadow), b.compensateShadow,
                { edges(b.copy(compensateShadow = it)) }, "paper-shadow")
        }
        item {
            SettingsChoice(stringResource(R.string.paper_strength), BorderCleanupStrength.entries, b.strength,
                { stringResource(when (it) {
                    BorderCleanupStrength.CONSERVATIVE -> R.string.paper_soft
                    BorderCleanupStrength.BALANCED -> R.string.paper_balanced
                    BorderCleanupStrength.STRONG -> R.string.paper_strong
                }) }, { edges(b.copy(strength = it)) }, tag = "paper-strength")
        }
        fields {
            Decimal(stringResource(R.string.paper_depth), b.boundary.maxSearchPercent, 200..800, "paper-depth") {
                edges(b.copy(boundary = b.boundary.copy(maxSearchPercent = it)))
            }
        }
    }
    SettingsSection {
        item {
            SegmentedToggle(stringResource(R.string.paper_residual), b.boundary.cleanupResidual,
                { edges(b.copy(boundary = b.boundary.copy(cleanupResidual = it))) }, "paper-residual")
        }
        item {
            SegmentedToggle(stringResource(R.string.paper_text), b.protectStrokes,
                { edges(b.copy(protectStrokes = it)) }, "paper-text")
        }
        item {
            SegmentedToggle(stringResource(R.string.paper_color), b.protectColor,
                { edges(b.copy(protectColor = it)) }, "paper-color")
        }
    }
    SettingsSection {
        fields {
            Decimal(stringResource(R.string.paper_legacy), b.searchPercent, 50..500, "paper-legacy") {
                edges(b.copy(searchPercent = it))
            }
            QualityInt(stringResource(R.string.paper_dark), b.darkThreshold, 30..200,
                { edges(b.copy(darkThreshold = it)) }, "paper-dark")
            QualityInt(stringResource(R.string.paper_transition), b.transitionPixels, 1..10,
                { edges(b.copy(transitionPixels = it)) }, "paper-transition")
        }
    }
}

@Composable
internal fun InkSettings(ink: ColorPreeraseOptions, color: (ColorPreeraseOptions) -> Unit) {
    Hint(R.string.paper_warning)
    SettingsSection {
        item {
            SettingsChoice(stringResource(R.string.paper_target), InkColors.entries, ink.colors,
                { stringResource(it.labelId()) }, { color(ink.copy(colors = it)) }, tag = "ink-target")
        }
        item {
            SettingsChoice(stringResource(R.string.paper_method), InkDetection.entries, ink.method,
                { when (it) {
                    InkDetection.COMBINED -> stringResource(R.string.paper_combo)
                    InkDetection.LOCAL -> stringResource(R.string.paper_local)
                    else -> it.name
                } }, { color(ink.copy(method = it)) }, tag = "ink-method",
                dialog = true, description = {
                    stringResource(when (it.name) {
                        "COMBINED" -> R.string.ink_combined_hint
                        "LOCAL" -> R.string.ink_local_hint
                        "LAB" -> R.string.ink_lab_hint
                        "HSV" -> R.string.ink_hsv_hint
                        else -> R.string.ink_color_hint
                    })
                })
        }
        fields {
            QualityInt(stringResource(R.string.paper_sensitivity), ink.strength, 0..100,
                { color(ink.copy(strength = it)) }, "ink-strength")
            QualityInt(stringResource(R.string.paper_dilation), ink.dilation, 0..3,
                { color(ink.copy(dilation = it)) }, "ink-dilation")
        }
    }
}
