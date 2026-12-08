package com.kitsunescan.feature.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.renderer.GeometryEdits

internal enum class GeometryPanel(val title: Int) {
    ROTATE(R.string.geometry_rotate),
    FLIP(R.string.geometry_flip),
    STRAIGHTEN(R.string.editor_straighten),
    RATIO(R.string.geometry_ratio)
}

internal enum class GeometryTool(val icon: ScanIcon, val label: Int, val tag: String, val panel: GeometryPanel? = null) {
    ROTATE(ScanIcon.ROTATE, R.string.geometry_rotate, "geometry-rotate", GeometryPanel.ROTATE),
    FLIP(ScanIcon.FLIP, R.string.geometry_flip, "geometry-flip", GeometryPanel.FLIP),
    STRAIGHTEN(ScanIcon.ADJUST, R.string.editor_straighten, "geometry-straighten", GeometryPanel.STRAIGHTEN),
    RATIO(ScanIcon.CROP, R.string.geometry_ratio, "geometry-ratio", GeometryPanel.RATIO)
}

@Composable
internal fun GeometryToolPanel(panel: GeometryPanel, session: GeometrySession, aspect: Float, enabled: Boolean,
    maxHeight: Dp, onCollapse: () -> Unit) {
    Surface(Modifier.fillMaxWidth().heightIn(max = maxHeight).testTag("geometry-panel"),
        shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = ScanSpacing.grid)
            .padding(bottom = ScanSpacing.small)) {
            Row(Modifier.fillMaxWidth().heightIn(min = ScanSpacing.touch), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(panel.title), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (panel == GeometryPanel.STRAIGHTEN) {
                    // Reserve a fixed slot for both signs and all supported values.
                    Box(Modifier.widthIn(min = 68.dp), contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.geometry_angle_value, session.angle),
                            style = MaterialTheme.typography.labelLarge, maxLines = 1,
                            modifier = Modifier.testTag("straighten-value"))
                    }
                    TextButton(onClick = { session.resetStraighten() }, enabled = enabled && session.angle != 0f,
                        modifier = Modifier.testTag("straighten-reset")) {
                        Text(stringResource(R.string.geometry_angle_reset))
                    }
                }
                ScanIconButton(ScanIcon.EXPAND_MORE, stringResource(R.string.geometry_collapse), onCollapse,
                    Modifier.testTag("geometry-collapse"))
            }
            when (panel) {
                GeometryPanel.ROTATE -> Row(horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
                    GeometryAction(ScanIcon.ROTATE, R.string.geometry_rotate_left, enabled,
                        Modifier.weight(1f).testTag("geometry-rotate-left"), mirror = true) {
                        session.transform(GeometryEdits::rotateLeft)
                    }
                    GeometryAction(ScanIcon.ROTATE, R.string.geometry_rotate_right, enabled,
                        Modifier.weight(1f).testTag("editor-rotate")) {
                        session.transform(GeometryEdits::rotateRight)
                    }
                }
                GeometryPanel.FLIP -> Row(horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
                    GeometryAction(ScanIcon.FLIP, R.string.geometry_flip_horizontal, enabled,
                        Modifier.weight(1f).testTag("geometry-flip-horizontal")) {
                        session.transform { GeometryEdits.flip(it, true) }
                    }
                    GeometryAction(ScanIcon.FLIP, R.string.geometry_flip_vertical, enabled,
                        Modifier.weight(1f).testTag("geometry-flip-vertical"), rotation = 90f) {
                        session.transform { GeometryEdits.flip(it, false) }
                    }
                }
                GeometryPanel.STRAIGHTEN -> {
                    if (session.hasNonRectangularSelection) {
                        Text(stringResource(R.string.geometry_straighten_exits_perspective),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    StraightenRuler(session, enabled)
                }
                GeometryPanel.RATIO -> {
                    GeometryRatioChip(stringResource(R.string.geometry_perspective),
                        stringResource(R.string.geometry_perspective), session.perspective, enabled,
                        Modifier.fillMaxWidth().testTag("geometry-ratio-perspective"), compactColumn = false,
                        onClick = session::choosePerspective)
                    if (session.hasNonRectangularSelection) {
                        Text(stringResource(R.string.geometry_ratio_exits_perspective),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    for (row in CropRatio.entries.chunked(3)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
                            row.forEach { option ->
                                val selected = !session.perspective && option == session.ratio
                                val fullLabel = stringResource(option.label)
                                val label = when (option) {
                                    CropRatio.FREE -> stringResource(R.string.geometry_ratio_free_short)
                                    CropRatio.PAPER_PORTRAIT -> "↕A/B"
                                    CropRatio.PAPER_LANDSCAPE -> "↔A/B"
                                    CropRatio.ORIGINAL -> stringResource(R.string.geometry_ratio_original_short)
                                    else -> fullLabel
                                }
                                GeometryRatioChip(label, fullLabel, selected,
                                    enabled && session.ratioFrame(option, aspect) != null,
                                    Modifier.weight(1f).testTag("geometry-ratio-${option.name.lowercase()}")) {
                                    session.chooseRatio(option, aspect)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GeometryRatioChip(label: String, fullLabel: String, selected: Boolean, enabled: Boolean,
    modifier: Modifier, compactColumn: Boolean = true, onClick: () -> Unit) {
    // Keep full accessibility names and one-line labels in the fixed three-column
    // grid, including at enlarged font scale. Touch targets remain M3 defaults.
    val density = LocalDensity.current
    val typography = MaterialTheme.typography.labelMedium
    // At 360dp a selected three-column chip also reserves the check icon and
    // M3 horizontal padding. Cap long labels in physical dp, including Android's
    // non-linear font scaling. The full-width Perspective chip need not be capped.
    val compact = if (compactColumn) typography.copy(fontSize = with(density) {
        val limit = if (selected && label.length >= 4) 11.dp else 14.dp
        minOf(typography.fontSize.toDp(), limit).toSp()
    }) else typography
    FilterChip(selected = selected, enabled = enabled, onClick = onClick,
        label = {
            Text(label, Modifier.fillMaxWidth().clearAndSetSemantics {
                text = AnnotatedString(fullLabel)
            }, style = compact, textAlign = TextAlign.Center, maxLines = 1, softWrap = false,
                overflow = TextOverflow.Ellipsis)
        },
        leadingIcon = if (selected) {
            { Icon(androidx.compose.ui.res.painterResource(R.drawable.ic_scan_check),
                contentDescription = null, modifier = Modifier.size(FilterChipDefaults.IconSize)) }
        } else null, modifier = modifier)
}

@Composable
private fun GeometryAction(icon: ScanIcon, label: Int, enabled: Boolean, modifier: Modifier,
    mirror: Boolean = false, rotation: Float = 0f, onClick: () -> Unit) {
    OutlinedButton(onClick, modifier.heightIn(min = ScanSpacing.touch), enabled = enabled,
        contentPadding = PaddingValues(horizontal = ScanSpacing.small, vertical = ScanSpacing.small)) {
        Box(Modifier.graphicsLayer { scaleX = if (mirror) -1f else 1f; rotationZ = rotation }) {
            ScanGlyph(icon)
        }
        Spacer(Modifier.width(ScanSpacing.small))
        Text(stringResource(label), textAlign = TextAlign.Center)
    }
}

@Composable
private fun StraightenRuler(session: GeometrySession, enabled: Boolean) {
    val angle = session.angle
    val onAngle = session::straighten
    val pixelsPerDegree = with(LocalDensity.current) { 10.dp.toPx() }
    val label = stringResource(R.string.editor_straighten)
    val value = stringResource(R.string.geometry_angle_value, angle)
    val colors = MaterialTheme.colorScheme
    val textStyle = MaterialTheme.typography.labelSmall
    val measurer = rememberTextMeasurer()
    val textHeight = with(LocalDensity.current) { textStyle.lineHeight.toDp() }
    var unrounded by remember { mutableFloatStateOf(0f) }
    var gestureToken by remember(session) { mutableStateOf<Long?>(null) }
    DisposableEffect(session) {
        onDispose { gestureToken?.let(session::endEditGesture) }
    }
    val drag = rememberDraggableState { delta ->
        unrounded = (unrounded - delta / pixelsPerDegree).coerceIn(-15f, 15f)
        onAngle(unrounded)
    }
    Canvas(Modifier.fillMaxWidth().height(42.dp + textHeight).clipToBounds().testTag("straighten-angle")
        .semantics {
            contentDescription = label
            stateDescription = value
            progressBarRangeInfo = ProgressBarRangeInfo(angle, -15f..15f, 299)
            if (enabled) setProgress { new -> onAngle(new); true } else disabled()
        }
        .draggable(drag, Orientation.Horizontal, enabled = enabled,
            onDragStarted = {
                unrounded = angle
                gestureToken = session.beginEditGesture()
            }, onDragStopped = {
                gestureToken?.let(session::endEditGesture)
                gestureToken = null
            })) {
        val baseline = 27.dp.toPx()
        val indicator = size.width / 2
        for (tick in -30..30) {
            val degrees = tick / 2f
            val x = indicator + (degrees - angle) * pixelsPerDegree
            if (x !in 0f..size.width) continue
            val major = tick % 10 == 0
            val color = if (tick == 0) colors.primary else if (major) colors.onSurfaceVariant else colors.outline
            val tickHeight = if (major) 15.dp.toPx() else if (tick % 2 == 0) 10.dp.toPx() else 5.dp.toPx()
            drawLine(color, Offset(x, baseline - tickHeight), Offset(x, baseline),
                strokeWidth = if (tick == 0) 2.dp.toPx() else 1.dp.toPx())
            if (major) {
                val text = measurer.measure("${tick / 2}°", textStyle)
                drawText(text, color, topLeft = Offset(x - text.size.width / 2f, baseline + 6.dp.toPx()))
            }
        }
        drawLine(colors.primary, Offset(indicator, 2.dp.toPx()), Offset(indicator, baseline + 3.dp.toPx()),
            strokeWidth = 2.dp.toPx())
    }
}
