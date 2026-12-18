package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.renderer.*
import kotlinx.coroutines.CancellationException

@Composable
internal fun AdjustmentPanel(
    value: Adjustment,
    enabled: Boolean,
    maxHeight: Dp,
    vm: EditorViewModel
) {
    Column(
        Modifier.fillMaxWidth().heightIn(max = minOf(300.dp, maxHeight))
            .padding(horizontal = 16.dp).padding(top = ScanSpacing.small)
    ) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            AdjustmentSlider(R.string.editor_brightness, value.brightness, -100..100,
                enabled, AdjustmentField.BRIGHTNESS, vm)
            AdjustmentSlider(R.string.editor_contrast, value.contrast, -100..100,
                enabled, AdjustmentField.CONTRAST, vm)
            AdjustmentSlider(R.string.editor_sharpen, value.sharpen, 0..100,
                enabled, AdjustmentField.SHARPEN, vm)
        }
    }
}

@Composable
private fun AdjustmentSlider(
    label: Int,
    value: Int,
    range: IntRange,
    enabled: Boolean,
    field: AdjustmentField,
    vm: EditorViewModel
) {
    var gesture by remember(field) { mutableStateOf<SliderGesture?>(null) }
    fun finish() {
        gesture?.let(vm::finishSlider)
        gesture = null
    }
    DisposableEffect(vm, field) { onDispose { finish() } }
    // A sign or extra digit must not add a line and move the canvas.
    Text(
        stringResource(label) + "  " + value,
        modifier = Modifier.testTag("adjust-label-$label"),
        maxLines = 1,
        softWrap = false,
        style = MaterialTheme.typography.labelMedium
    )
    Slider(
        value.toFloat(),
        { amount ->
            val active = gesture
            if (active == null) gesture = vm.beginSlider(field, amount.toInt())
            else vm.updateSlider(active, amount.toInt())
        },
        enabled = enabled,
        modifier = Modifier.testTag("adjust-slider-$label"),
        valueRange = range.first.toFloat()..range.last.toFloat(),
        onValueChangeFinished = ::finish
    )
}

@Composable
internal fun FilterPanel(
    snapshot: RenderSnapshot,
    enabled: Boolean,
    maxHeight: Dp,
    vm: EditorViewModel
) {
    val value = Adjustment.parse(snapshot.adjustment?.parametersJson)
    val labels = listOf(R.string.editor_original, R.string.editor_enhance, R.string.editor_gray, R.string.editor_bw)
    val names = labels.map { stringResource(it) }
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelLarge
    val density = LocalDensity.current
    val minCell = remember(names, labelStyle, measurer, density) {
        with(density) {
            maxOf(72.dp, names.maxOf { measurer.measure(it, style = labelStyle, maxLines = 1).size.width }.toDp())
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().heightIn(max = maxHeight)
        .verticalScroll(rememberScrollState()).padding(8.dp)) {
        val gap = 8.dp
        val fits = minCell * names.size + gap * (names.size - 1) <= maxWidth
        val scroll = rememberScrollState()
        Row(
            Modifier.fillMaxWidth().testTag("filter-options")
                .then(if (fits) Modifier else Modifier.horizontalScroll(scroll)).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(gap)
        ) {
            PageFilter.entries.forEachIndexed { i, filter ->
                // Keep displayed pixels across filter changes. A new working revision still
                // needs a fresh publication ticket for unfinished requests.
                val thumb by key(snapshot.page.id, snapshot.geometry.id, snapshot.restoration?.id,
                    snapshot.mask?.id, value.copy(filter = filter)) {
                    produceState<Bitmap?>(null, snapshot.revision.id) {
                        try { this.value = vm.renderFilter(snapshot, filter) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { this.value = null }
                    }
                }
                val selected = value.filter == filter
                val name = names[i]
                val colors = MaterialTheme.colorScheme
                val shape = MaterialTheme.shapes.small
                Column(modifier = if (fits) Modifier.weight(1f) else Modifier.width(minCell),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
                    Box(
                        Modifier.size(width = 72.dp, height = (maxHeight - 100.dp).coerceIn(ScanSpacing.touch, 84.dp))
                            .clip(shape).background(LocalCanvasTone.current.color)
                            .then(if (selected) Modifier.border(3.dp, colors.primary, shape) else Modifier)
                            .testTag("filter-${filter.name}")
                            .semantics { contentDescription = name }
                            .selectable(selected, enabled = enabled, role = Role.RadioButton) {
                                vm.adjustment(value.copy(filter = filter))
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        thumb?.let {
                            Image(it.asImageBitmap(), null, Modifier.fillMaxSize()
                                .testTag("filter-thumbnail-${filter.name}"), contentScale = ContentScale.Fit)
                        }
                        if (selected) {
                            Box(Modifier.align(Alignment.TopEnd).background(colors.primary, MaterialTheme.shapes.extraSmall)) {
                                ScanGlyph(ScanIcon.CHECK, tint = colors.onPrimary)
                            }
                        }
                    }
                    Text(name, Modifier.clearAndSetSemantics {}, style = labelStyle, maxLines = 1, softWrap = false,
                        color = if (selected) colors.primary else colors.onSurfaceVariant)
                }
            }
        }
    }
}
