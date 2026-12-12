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
    errorNonce: Long,
    enabled: Boolean,
    maxHeight: Dp,
    vm: EditorViewModel,
    cancel: () -> Unit,
    done: () -> Unit
) {
    Column(Modifier.fillMaxWidth().heightIn(max = minOf(300.dp, maxHeight)).padding(horizontal = 16.dp)) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.editor_adjust), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(enabled = enabled, onClick = { vm.adjustment(Adjustment(filter = value.filter)) }) {
                    Text(stringResource(R.string.editor_reset))
                }
            }
            AdjustmentSlider(
                R.string.editor_brightness, value.brightness, -100..100, enabled, errorNonce,
                { vm.previewAdjustment(value.copy(brightness = it)) }
            ) { vm.adjustment(value.copy(brightness = it)) }
            AdjustmentSlider(
                R.string.editor_contrast, value.contrast, -100..100, enabled, errorNonce,
                { vm.previewAdjustment(value.copy(contrast = it)) }
            ) { vm.adjustment(value.copy(contrast = it)) }
            AdjustmentSlider(
                R.string.editor_sharpen, value.sharpen, 0..100, enabled, errorNonce,
                { vm.previewAdjustment(value.copy(sharpen = it)) }
            ) { vm.adjustment(value.copy(sharpen = it)) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(enabled = enabled, onClick = cancel, modifier = Modifier.testTag("adjust-cancel")) {
                Text(stringResource(R.string.cancel))
            }
            Button(enabled = enabled, onClick = done, modifier = Modifier.testTag("adjust-done")) {
                Text(stringResource(R.string.editor_apply))
            }
        }
    }
}

@Composable
private fun AdjustmentSlider(
    label: Int,
    value: Int,
    range: IntRange,
    enabled: Boolean,
    errorNonce: Long,
    preview: (Int) -> Unit,
    save: (Int) -> Unit
) {
    // A rejected write leaves the saved value unchanged. Reset the gesture on that
    // failure as well as on a new saved value, never on a transient preview frame.
    var current by remember(value, errorNonce) { mutableFloatStateOf(value.toFloat()) }
    Text(stringResource(label) + "  " + current.toInt(), style = MaterialTheme.typography.labelMedium)
    Slider(
        current,
        { current = it; preview(it.toInt()) },
        enabled = enabled,
        modifier = Modifier.testTag("adjust-slider-$label"),
        valueRange = range.first.toFloat()..range.last.toFloat(),
        onValueChangeFinished = { save(current.toInt()) }
    )
}

@Composable
internal fun FilterPanel(
    snapshot: RenderSnapshot,
    enabled: Boolean,
    maxHeight: Dp,
    vm: EditorViewModel,
    close: () -> Unit
) {
    val value = Adjustment.parse(snapshot.adjustment?.parametersJson)
    val labels = listOf(R.string.editor_original, R.string.editor_enhance, R.string.editor_gray, R.string.editor_bw)
    Column(Modifier.fillMaxWidth().heightIn(max = maxHeight).verticalScroll(rememberScrollState()).padding(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.editor_filters), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            ScanIconButton(ScanIcon.CHECK, stringResource(R.string.editor_done), close, enabled = enabled)
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            PageFilter.entries.forEachIndexed { i, filter ->
                // Keep displayed pixels across filter-only writes. A new working revision still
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
                val name = stringResource(labels[i])
                val colors = MaterialTheme.colorScheme
                val shape = MaterialTheme.shapes.small
                Column(horizontalAlignment = Alignment.CenterHorizontally,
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
                    Text(name, Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.labelLarge,
                        color = if (selected) colors.primary else colors.onSurfaceVariant)
                }
            }
        }
    }
}
