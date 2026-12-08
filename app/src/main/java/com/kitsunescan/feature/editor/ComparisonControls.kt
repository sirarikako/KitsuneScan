package com.kitsunescan.feature.editor

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.ScanGlyph
import com.kitsunescan.core.designsystem.ScanIcon
import com.kitsunescan.core.designsystem.ScanSpacing
import kotlin.math.roundToInt

private val compareLabels = mapOf(
    BrushView.RESULT to (R.string.brush_result to R.string.brush_result),
    BrushView.ORIGINAL to (R.string.brush_original to R.string.brush_original),
    BrushView.SLIDE to (R.string.compare_slide_short to R.string.compare_slide),
    BrushView.SIDE to (R.string.compare_side_short to R.string.compare_side)
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComparisonModes(
    selected: BrushView,
    onSelect: (BrushView) -> Unit,
    tagPrefix: String,
    enabled: Boolean = true
) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = ScanSpacing.grid)) {
        val columns = if (maxWidth < 312.dp || (maxWidth < 540.dp && LocalDensity.current.fontScale >= 1.5f)) 2 else 4
        Column(Modifier.selectableGroup()) {
            BrushView.entries.chunked(columns).forEach { modes ->
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    modes.forEachIndexed { index, mode ->
                        val (short, full) = compareLabels.getValue(mode)
                        val description = stringResource(full)
                        SegmentedButton(
                            selected = selected == mode,
                            onClick = { onSelect(mode) },
                            enabled = enabled,
                            shape = SegmentedButtonDefaults.itemShape(index, modes.size),
                            icon = {},
                            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
                            modifier = Modifier.heightIn(min = ScanSpacing.touch)
                                .testTag("$tagPrefix-view-${mode.name.lowercase()}")
                        ) {
                            Text(stringResource(short), textAlign = TextAlign.Center,
                                modifier = Modifier.clearAndSetSemantics { contentDescription = description })
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ComparisonPanel(
    maxHeight: Dp,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        Modifier.fillMaxWidth().heightIn(max = maxHeight),
        shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer
    ) {
        Column(
            Modifier.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ScanSpacing.grid, vertical = ScanSpacing.small),
            verticalArrangement = Arrangement.spacedBy(ScanSpacing.small),
            content = content
        )
    }
}

internal data class BrushViewport(
    val split: Float = .5f,
    val handleY: Float = .75f,
    val zoom: Float = 1f,
    val pan: Offset = Offset.Zero
)

internal val BrushViewportSaver = listSaver<BrushViewport, Float>(
    save = { listOf(it.split, it.handleY, it.zoom, it.pan.x, it.pan.y) },
    restore = { BrushViewport(split = it[0], handleY = it[1], zoom = it[2], pan = Offset(it[3], it[4])) }
)

@Composable
internal fun BoxScope.ComparisonHandle(
    canvas: Rect,
    page: Rect,
    viewport: MutableState<BrushViewport>,
    tag: String,
    enabled: Boolean = true,
    canStartDrag: () -> Boolean = { true }
) {
    val visible = page.intersect(canvas)
    if (visible.isEmpty) return
    val radius = with(LocalDensity.current) { (ScanSpacing.touch / 2).toPx() }
    val layout = ComparisonHandleLayout(canvas, page, visible, radius)
    val currentLayout by rememberUpdatedState(layout)
    val mayStart by rememberUpdatedState(canStartDrag)
    val description = stringResource(R.string.editor_compare_handle)
    Box(
        Modifier.align(Alignment.TopStart)
            .absoluteOffset { currentLayout.position(viewport.value) }
            .size(ScanSpacing.touch)
            .testTag(tag)
            .semantics {
                contentDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(viewport.value.split, 0f..1f)
                if (enabled) setProgress { value ->
                    viewport.value = viewport.value.copy(split = value.coerceIn(0f, 1f))
                    true
                }
            }
            .pointerInput(viewport, enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    if (!mayStart()) return@awaitEachGesture
                    // Consume the first down so the parent canvas cannot start a stroke or transform.
                    down.consume()
                    do {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (change.isConsumed) break
                        val delta = change.position - change.previousPosition
                        if (delta != Offset.Zero) viewport.value = currentLayout.drag(viewport.value, delta)
                        change.consume()
                    } while (change.pressed)
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer) {
            Row(Modifier.padding(2.dp)) {
                ScanGlyph(ScanIcon.PREVIOUS)
                ScanGlyph(ScanIcon.NEXT)
            }
        }
    }
}

private class ComparisonHandleLayout(
    private val canvas: Rect,
    private val page: Rect,
    private val visible: Rect,
    radius: Float
) {
    private val halfWidth = minOf(radius, canvas.width / 2)
    private val halfHeight = minOf(radius, canvas.height / 2)
    private val imageInset = minOf(halfHeight, visible.height / 2)
    private val top = (visible.top + imageInset).coerceIn(canvas.top + halfHeight, canvas.bottom - halfHeight)
    private val bottom = (visible.bottom - imageInset).coerceIn(top, canvas.bottom - halfHeight)

    private fun divider(split: Float) = page.left + page.width * split
    private fun centerY(fraction: Float) = (visible.top + visible.height * fraction).coerceIn(top, bottom)

    fun position(viewport: BrushViewport): IntOffset {
        val x = divider(viewport.split).coerceIn(canvas.left + halfWidth, canvas.right - halfWidth)
        return IntOffset((x - halfWidth).roundToInt(), (centerY(viewport.handleY) - halfHeight).roundToInt())
    }

    fun drag(viewport: BrushViewport, delta: Offset): BrushViewport {
        val split = if (delta.x == 0f) viewport.split else {
            // Start at the visible edge when the divider has been panned off-screen.
            val start = divider(viewport.split).coerceIn(visible.left, visible.right)
            ((start + delta.x - page.left) / page.width).coerceIn(0f, 1f)
        }
        val handleY = if (delta.y == 0f || bottom <= top) viewport.handleY else {
            val y = (centerY(viewport.handleY) + delta.y).coerceIn(top, bottom)
            ((y - visible.top) / visible.height).coerceIn(0f, 1f)
        }
        return viewport.copy(split = split, handleY = handleY)
    }
}

internal fun DrawScope.drawComparisonDivider(x: Float, top: Float, bottom: Float) {
    if (bottom > top) drawLine(Color.White, Offset(x, top), Offset(x, bottom), 2.dp.toPx())
}

@Composable
internal fun ComparisonActionLabel(icon: ScanIcon, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small, Alignment.CenterHorizontally)) {
        ScanGlyph(icon)
        Text(text, textAlign = TextAlign.Center)
    }
}
