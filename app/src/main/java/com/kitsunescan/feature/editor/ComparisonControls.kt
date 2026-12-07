package com.kitsunescan.feature.editor

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.ScanGlyph
import com.kitsunescan.core.designsystem.ScanIcon
import com.kitsunescan.core.designsystem.ScanSpacing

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

@Composable
internal fun ComparisonHandle(modifier: Modifier) {
    Box(modifier.size(ScanSpacing.touch), contentAlignment = Alignment.Center) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer) {
            Row(Modifier.padding(2.dp)) {
                ScanGlyph(ScanIcon.PREVIOUS)
                ScanGlyph(ScanIcon.NEXT)
            }
        }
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
