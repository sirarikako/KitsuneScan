package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.renderer.*
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BrushEditorScreen(session: BrushSession, busy: Boolean, vm: EditorViewModel, snack: SnackbarHostState) {
    val snapshot = session.snapshot
    var viewport by remember(snapshot) { mutableStateOf(session.viewport) }
    var tool by remember(snapshot) { mutableStateOf<BrushTool?>(null) }
    var width by remember(snapshot) { mutableFloatStateOf(.025f) }
    var cursor by remember(snapshot) { mutableStateOf<BrushPoint?>(null) }
    val activeStroke = remember(snapshot) { mutableStateOf<BrushStroke?>(null) }
    var active by activeStroke
    var canvasOwnsTouch by remember(snapshot) { mutableStateOf(false) }
    var magnifier by remember(snapshot) { mutableStateOf<Rect?>(null) }
    var holdingOriginal by remember(snapshot) { mutableStateOf(false) }
    var askExit by remember(snapshot) { mutableStateOf(false) }
    val view = if (holdingOriginal) BrushView.ORIGINAL else viewport.view
    val added = session.added
    val regions = remember(snapshot.mask?.regionsJson) { MaskRegions.parse(snapshot.mask?.regionsJson) }
    val existingStrokes = remember(snapshot.mask?.strokesJson) { BrushStrokes.parse(snapshot.mask?.strokesJson) }
    val overlap = remember(added, regions, existingStrokes) {
        (existingStrokes + added).any { stroke ->
            regions.any { stroke.overlaps(it, snapshot.geometry.width, snapshot.geometry.height) }
        }
    }
    val zoomed = viewport.zoom > 1f
    val (displayed, failed) = rememberBrushPreview(snapshot, vm, added, activeStroke, zoomed)
    val preview = displayed?.images?.preview
    val original = displayed?.images?.original
    val result = displayed?.images?.result
    val toolsEnabled = view != BrushView.ORIGINAL && !busy && !failed && active == null
    val originalEnabled = viewport.view == BrushView.RESULT && !busy && !failed &&
        active == null && original != null && !askExit
    LaunchedEffect(originalEnabled) {
        if (!originalEnabled) holdingOriginal = false
    }

    fun close() {
        if (busy) return
        if (added.isEmpty()) vm.closeBrush() else askExit = true
    }

    BackHandler { close() }

    if (askExit) {
        ScanDialog(
            onDismissRequest = { askExit = false },
            title = { Text(stringResource(R.string.brush_exit_title)) },
            text = { Text(stringResource(R.string.brush_exit_message)) },
            confirmButton = {
                TextButton(onClick = { askExit = false; vm.applyBrush() }) {
                    Text(stringResource(R.string.brush_apply))
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { askExit = false; vm.closeBrush() }) {
                        Text(stringResource(R.string.editor_discard))
                    }
                    TextButton(onClick = { askExit = false }) {
                        Text(stringResource(R.string.editor_continue))
                    }
                }
            }
        )
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
        topBar = {
            ScanTopBar(
                title = {
                    val titleStyle = LocalTextStyle.current
                    Text(
                        stringResource(R.string.brush_title),
                        modifier = Modifier.heightIn(max = TopAppBarDefaults.TopAppBarExpandedHeight)
                            .testTag("brush-title"),
                        autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = titleStyle.fontSize),
                        maxLines = 2,
                        style = titleStyle.copy(lineHeight = 1.15.em)
                    )
                },
                navigationIcon = { ScanIconButton(ScanIcon.BACK, stringResource(R.string.back), ::close,
                    Modifier.testTag("brush-back"), !busy) },
                actions = {
                    BrushOriginalButton(
                        enabled = originalEnabled,
                        showing = holdingOriginal,
                        onPreview = { holdingOriginal = it }
                    )
                    ScanIconButton(ScanIcon.UNDO, stringResource(R.string.action_undo), vm::undoBrushStroke,
                        Modifier.testTag("brush-undo"), toolsEnabled && added.isNotEmpty())
                    ScanIconButton(ScanIcon.REDO, stringResource(R.string.action_redo), vm::redoBrushStroke,
                        Modifier.testTag("brush-redo"), toolsEnabled && session.undone.isNotEmpty())
                    ScanIconButton(
                        ScanIcon.CHECK, stringResource(R.string.brush_apply), vm::applyBrush,
                        modifier = Modifier.testTag("brush-apply"),
                        enabled = !busy && !failed && active == null && added.isNotEmpty(),
                        colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.primary)
                    )
                }
            )
        }
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            val panelHeight = maxHeight * .47f
            BrushEditorBody(Modifier.fillMaxSize(), snack, content = {
                ComparisonModes(viewport.view, { mode ->
                    holdingOriginal = false
                    viewport = viewport.copy(view = mode)
                    cursor = null
                }, "brush", !busy && active == null)

                val before = original
                val after = result
                val prepared = preview
                val canvas = Modifier.weight(1f).fillMaxWidth().clipToBounds().background(LocalCanvasTone.current.color)
                Box(canvas) {
                    if (before == null || after == null || prepared == null) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            if (failed) Surface { Text(stringResource(R.string.preview_failed), Modifier.padding(8.dp)) }
                            else CircularProgressIndicator()
                        }
                    } else {
                        val handleLabel = stringResource(R.string.editor_compare_handle)
                        val tone = LocalCanvasTone.current.color
                        val magnifying = stringResource(R.string.brush_lens)
                        val canRestore = prepared.reference != null
                        val canErase = prepared.white != null
                        BoxWithConstraints(Modifier.fillMaxSize().testTag("brush-canvas").semantics {
                            if (magnifier != null && active != null) stateDescription = magnifying
                        }.pointerInput(snapshot, busy, failed, canRestore, canErase, viewport.view, holdingOriginal) {
                            var lastTapTime = 0L
                            var lastTapPosition = Offset.Unspecified
                            val densityGap = 4.dp.toPx()
                            val handleRadius = 24.dp.toPx()
                            val widthPx = snapshot.geometry.width
                            val heightPx = snapshot.geometry.height
                            if (busy || failed || holdingOriginal) return@pointerInput
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                // A child that claims down owns the whole gesture, including any later fingers.
                                if (down.isConsumed || holdingOriginal) return@awaitEachGesture
                                val viewportRect = Rect(Offset.Zero, Size(size.width.toFloat(), size.height.toFloat()))
                                val gestureView = viewport.view
                                val layout = BrushLayout(viewportRect, widthPx, heightPx, viewport, gestureView, densityGap)
                                val strokeWidth = width
                                val selected = tool?.takeIf { if (it == BrushTool.RESTORE) canRestore else canErase }
                                val crop = layout.clip
                                val drawing = selected != null && layout.resultArea.contains(down.position) && crop != null
                                val paths = mutableListOf<MutableList<BrushPoint>>()
                                var last = down.position
                                var moved = false
                                var transformed = false
                                var interrupted = false
                                var pressed = true
                                fun publishStroke() {
                                    if (paths.isNotEmpty()) {
                                        active = BrushStroke(checkNotNull(selected), strokeWidth, checkNotNull(crop), paths.map { it.toList() })
                                    }
                                }
                                if (drawing) {
                                    magnifier = brushMagnifierBounds(viewportRect.size, down.position,
                                        160.dp.toPx(), 120.dp.toPx(), 8.dp.toPx())
                                    val point = layout.point(down.position)
                                    cursor = point
                                    paths.add(mutableListOf(point))
                                    publishStroke()
                                }
                                down.consume()
                                canvasOwnsTouch = true
                                try {
                                    while (pressed) {
                                        val event = awaitPointerEvent()
                                        pressed = event.changes.any { it.pressed }
                                        val change = event.changes.firstOrNull { it.id == down.id }
                                        if (event.changes.any { it.isConsumed }) {
                                            interrupted = true
                                            break
                                        }
                                        if (event.changes.count { it.pressed } > 1) {
                                            active = null
                                            magnifier = null
                                            transformed = true
                                            val focus = event.calculateCentroid(useCurrent = false)
                                            val pan = event.calculatePan()
                                            val base = viewport
                                            val zoom = (base.zoom * event.calculateZoom()).coerceIn(1f, 8f)
                                            val focusCenter = layout.paneCenter(focus)
                                            val shift = if (focus == Offset.Unspecified) Offset.Zero else
                                                (focus - focusCenter - base.pan) * (1 - zoom / base.zoom)
                                            viewport = base.copy(zoom = zoom, pan = layout.limitPan(base.pan + pan + shift, zoom))
                                            event.changes.forEach { it.consume() }
                                        } else if (change != null && change.position != last && !transformed) {
                                            val delta = change.position - last
                                            moved = moved || (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                                            when {
                                                drawing -> {
                                                    val clipped = clipSegment(last, change.position, layout.resultArea)
                                                    if (clipped != null) {
                                                        val from = layout.point(clipped.first)
                                                        val to = layout.point(clipped.second)
                                                        if (!layout.resultArea.contains(last)) paths.add(mutableListOf(from))
                                                        val path = paths.last()
                                                        if (path.last() != to) path.add(to)
                                                        cursor = to
                                                        publishStroke()
                                                    }
                                                }
                                                gestureView == BrushView.ORIGINAL ||
                                                    (gestureView == BrushView.SIDE && layout.originalArea.contains(down.position)) -> {
                                                    val state = viewport
                                                    viewport = state.copy(pan = layout.limitPan(state.pan + delta, state.zoom))
                                                }
                                            }
                                            last = change.position
                                            change.consume()
                                        }
                                    }
                                    if (drawing && !transformed && !interrupted) active?.let(vm::addBrushStroke)
                                    if (!drawing && !moved && !transformed && !interrupted) {
                                        if (down.uptimeMillis - lastTapTime in 1..viewConfiguration.doubleTapTimeoutMillis &&
                                            lastTapPosition != Offset.Unspecified &&
                                            (lastTapPosition - down.position).getDistance() < handleRadius
                                        ) {
                                            viewport = viewport.copy(zoom = if (viewport.zoom > 1f) 1f else 2.5f,
                                                pan = Offset.Zero)
                                            lastTapTime = 0L
                                        } else {
                                            lastTapTime = down.uptimeMillis
                                            lastTapPosition = down.position
                                        }
                                    }
                                } finally {
                                    canvasOwnsTouch = false
                                    active = null
                                    magnifier = null
                                }
                            }
                        }) {
                            val density = LocalDensity.current
                            val gap = with(density) { 4.dp.toPx() }
                            val radius = with(density) { (ScanSpacing.touch / 2).toPx() }
                            val canvasBounds = Rect(0f, 0f, constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
                            val layout = BrushLayout(canvasBounds, snapshot.geometry.width, snapshot.geometry.height, viewport, view, gap)
                            val target = layout.position(cursor ?: BrushPoint(.5f, .5f))
                            val brushRadius = (active?.width ?: width) * layout.resultPage.size.minDimension / 2
                            val area = layout.resultArea
                            Canvas(Modifier.fillMaxSize()) {
                                drawBrushPage(before, layout.originalPage, layout.originalArea)
                                drawBrushPage(after, layout.resultPage, area, displayed.patches.values)
                                if (view == BrushView.SLIDE) {
                                    drawComparisonDivider(layout.divider, layout.slideTop, layout.slideBottom)
                                }
                                if (tool != null && view != BrushView.ORIGINAL && !area.isEmpty) {
                                    clipRect(area.left, area.top, area.right, area.bottom) {
                                        drawBrushOutline(target, brushRadius)
                                    }
                                }
                            }
                            if (view == BrushView.SLIDE && !layout.visibleResultPage.isEmpty) {
                                val halfWidth = minOf(radius, canvasBounds.width / 2f)
                                val halfHeight = minOf(radius, canvasBounds.height / 2f)
                                val handleLeft = layout.divider.coerceIn(halfWidth, canvasBounds.right - halfWidth) - halfWidth
                                val handleTop = (layout.visibleResultPage.center.y - halfHeight)
                                    .coerceIn(0f, canvasBounds.bottom - 2f * halfHeight)
                                ComparisonHandle(Modifier.absoluteOffset {
                                    IntOffset(handleLeft.roundToInt(), handleTop.roundToInt())
                                }.semantics {
                                    contentDescription = handleLabel
                                    progressBarRangeInfo = ProgressBarRangeInfo(viewport.split, 0f..1f)
                                    if (!busy && !failed) setProgress { value ->
                                        viewport = viewport.copy(split = value.coerceIn(0f, 1f))
                                        true
                                    }
                                }.testTag("brush-compare-handle").pointerInput(snapshot, busy, failed, canvasBounds) {
                                    if (busy || failed) return@pointerInput
                                    awaitEachGesture {
                                        val down = awaitFirstDown()
                                        if (canvasOwnsTouch) return@awaitEachGesture
                                        down.consume()
                                        do {
                                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                                                ?: break
                                            if (change.isConsumed) break
                                            val dx = change.position.x - change.previousPosition.x
                                            if (dx != 0f) {
                                                val current = BrushLayout(canvasBounds, snapshot.geometry.width,
                                                    snapshot.geometry.height, viewport, BrushView.SLIDE, gap)
                                                viewport = viewport.copy(split = current.draggedSplit(dx))
                                            }
                                            change.consume()
                                        } while (change.pressed)
                                    }
                                })
                            }
                            val lensBounds = magnifier
                            if (lensBounds != null && active != null && view != BrushView.ORIGINAL) {
                                val lens = remember { Path() }
                                Canvas(Modifier.absoluteOffset {
                                    IntOffset(lensBounds.left.roundToInt(), lensBounds.top.roundToInt())
                                }.size(
                                    with(density) { lensBounds.width.toDp() },
                                    with(density) { lensBounds.height.toDp() }
                                ).testTag("brush-magnifier")) {
                                    lens.rewind()
                                    lens.addRoundRect(RoundRect(Rect(Offset.Zero, size), CornerRadius(16.dp.toPx())))
                                    clipPath(lens) {
                                        drawRect(tone)
                                        withTransform({
                                            translate(center.x - target.x, center.y - target.y)
                                            scale(BrushMagnification, BrushMagnification, pivot = target)
                                        }) {
                                            drawBrushPage(after, layout.resultPage, layout.resultPage, displayed.patches.values)
                                        }
                                        drawBrushOutline(center, brushRadius * BrushMagnification)
                                    }
                                }
                            }
                            if (failed) {
                                Surface(Modifier.align(Alignment.Center)) {
                                    Text(stringResource(R.string.preview_failed), Modifier.padding(ScanSpacing.grid))
                                }
                            }
                            if (zoomed && (after.width < snapshot.geometry.width || after.height < snapshot.geometry.height)) {
                                Surface(Modifier.align(Alignment.BottomCenter).padding(ScanSpacing.small).testTag("brush-hd-pending")) {
                                    Text(stringResource(R.string.editor_compare_hd_pending), Modifier.padding(ScanSpacing.small),
                                        style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }

            }) {
                ComparisonPanel(panelHeight) {
                    val diameter = stringResource(R.string.brush_size)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(diameter, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                        Text(stringResource(R.string.brush_percent, width * 100f),
                            style = MaterialTheme.typography.labelLarge)
                    }
                    val sliderColor = MaterialTheme.colorScheme.onSurfaceVariant
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
                        Canvas(Modifier.size(12.dp)) { drawCircle(sliderColor, 2.dp.toPx()) }
                        Slider(value = width, onValueChange = { width = it }, enabled = tool != null && toolsEnabled,
                            valueRange = 0.004f..0.12f, modifier = Modifier.weight(1f)
                                .semantics { contentDescription = diameter }.testTag("brush-size"))
                        Canvas(Modifier.size(16.dp)) { drawCircle(sliderColor, 6.dp.toPx()) }
                    }
                    HorizontalDivider()
                    Row(horizontalArrangement = Arrangement.spacedBy(ScanSpacing.grid)) {
                        BrushTool.entries.forEach { option ->
                            val restore = option == BrushTool.RESTORE
                            val available = if (restore) preview?.reference != null else preview?.white != null
                            val label = stringResource(if (restore) R.string.brush_restore else R.string.brush_erase)
                            val accessible = stringResource(if (restore) R.string.brush_restore_label else R.string.brush_erase_label)
                            Column(Modifier.weight(1f)) {
                                BrushToolButton(
                                    icon = if (restore) ScanIcon.UNDO else ScanIcon.ERASER,
                                    label = label,
                                    onClick = {
                                        tool = option
                                        cursor = null
                                    },
                                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = accessible }
                                        .testTag("brush-tool-${option.name.lowercase()}"),
                                    enabled = toolsEnabled && available,
                                    selected = tool == option
                                )
                                if (preview != null && !available) Text(
                                    stringResource(if (restore) R.string.brush_missing_reference else R.string.brush_missing_white),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                    }
                    if (overlap) Text(stringResource(R.string.brush_overlap), style = MaterialTheme.typography.labelSmall)
                    if (preview?.adjustment?.let { it != Adjustment() } == true) {
                        Text(stringResource(R.string.brush_adjustment_hint), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

@Composable
internal fun BrushEditorBody(
    modifier: Modifier,
    snackbar: SnackbarHostState,
    content: @Composable ColumnScope.() -> Unit,
    panel: @Composable () -> Unit
) {
    var panelHeight by remember { mutableIntStateOf(0) }
    Box(modifier) {
        Column(Modifier.fillMaxSize()) {
            content()
            Box(Modifier.onSizeChanged { panelHeight = it.height }) { panel() }
        }
        // The measured panel includes the navigation inset. Keep the Snackbar above its top
        // and let it use the full editor body when the canvas is short.
        SnackbarHost(
            snackbar,
            Modifier.align(Alignment.BottomCenter).offset { IntOffset(0, -panelHeight) }.testTag("brush-snackbar")
        )
    }
}

@Composable
private fun BrushOriginalButton(enabled: Boolean, showing: Boolean, onPreview: (Boolean) -> Unit) {
    val interactions = remember { MutableInteractionSource() }
    val latestPreview by rememberUpdatedState(onPreview)
    val label = stringResource(R.string.brush_hold_original)
    val displayed = stringResource(if (showing) R.string.brush_original else R.string.brush_result)
    IconButton(
        onClick = { onPreview(!showing) },
        enabled = enabled,
        interactionSource = interactions,
        modifier = Modifier.sizeIn(minWidth = ScanSpacing.touch, minHeight = ScanSpacing.touch)
            .testTag("brush-hold-original")
            .semantics { stateDescription = displayed }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(pass = PointerEventPass.Initial)
                    down.consume()
                    val press = PressInteraction.Press(down.position)
                    interactions.tryEmit(press)
                    latestPreview(true)
                    var released = false
                    try {
                        val up = waitForUpOrCancellation(PointerEventPass.Initial)
                        up?.consume()
                        released = up != null
                    } finally {
                        latestPreview(false)
                        interactions.tryEmit(if (released) PressInteraction.Release(press) else PressInteraction.Cancel(press))
                    }
                }
            }
    ) {
        ScanGlyph(ScanIcon.COMPARE, label)
    }
}

private const val BrushMagnification = 1.5f

private fun brushMagnifierBounds(canvas: Size, touch: Offset, width: Float, height: Float, inset: Float): Rect {
    val padding = minOf(inset, canvas.minDimension / 4f)
    val scale = minOf(1f, (canvas.width - 2f * padding) / width, (canvas.height - 2f * padding) / height)
    val size = Size(width * scale, height * scale)
    val left = if (touch.x < canvas.width / 2f) canvas.width - padding - size.width else padding
    return Rect(Offset(left, padding), size)
}

private fun DrawScope.drawBrushPage(bitmap: Bitmap, page: Rect, area: Rect, patches: Collection<BrushPatch> = emptyList()) {
    if (area.isEmpty) return
    clipRect(area.left, area.top, area.right, area.bottom) {
        withTransform({
            translate(page.left, page.top)
            scale(page.width / bitmap.width, page.height / bitmap.height, pivot = Offset.Zero)
        }) {
            drawImage(bitmap.asImageBitmap())
            for (patch in patches) {
                drawImage(patch.bitmap.asImageBitmap(), Offset(patch.area.left.toFloat(), patch.area.top.toFloat()))
            }
        }
    }
}

@Composable
private fun BrushToolButton(
    icon: ScanIcon,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    selected: Boolean
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.heightIn(min = ScanSpacing.touch)
            .selectable(selected, enabled = enabled, role = Role.Tab, onClick = onClick),
        shape = MaterialTheme.shapes.medium,
        color = if (enabled && selected) colors.primaryContainer else colors.surfaceContainerHigh,
        contentColor = when {
            !enabled -> colors.onSurface.copy(alpha = .38f)
            selected -> colors.onPrimaryContainer
            else -> colors.onSurfaceVariant
        }
    ) {
        Box(Modifier.padding(ScanSpacing.small), contentAlignment = Alignment.Center) {
            ComparisonActionLabel(icon, label)
        }
    }
}

private fun DrawScope.drawBrushOutline(center: Offset, radius: Float) {
    drawCircle(Color.Black, radius, center, style = Stroke(2.dp.toPx()))
    drawCircle(Color.White, radius, center, style = Stroke(1.dp.toPx()))
}

internal fun BrushStroke.overlaps(region: MaskRect, widthPx: Int, heightPx: Int): Boolean {
    val cropped = Rect(region.left * widthPx, region.top * heightPx, region.right * widthPx, region.bottom * heightPx)
        .intersect(Rect(clip.left * widthPx, clip.top * heightPx, clip.right * widthPx, clip.bottom * heightPx))
    if (cropped.isEmpty) return false
    val radius = width * minOf(widthPx, heightPx) / 2
    val expanded = cropped.inflate(radius)
    return paths.any { path ->
        path.indices.any { i ->
            val a = path[(i - 1).coerceAtLeast(0)]
            val b = path[i]
            clipSegment(Offset(a.x * widthPx, a.y * heightPx), Offset(b.x * widthPx, b.y * heightPx), expanded) != null
        }
    }
}

private class BrushLayout(
    private val viewport: Rect,
    width: Int,
    height: Int,
    private val state: BrushViewport,
    view: BrushView,
    gap: Float
) {
    private val left = if (view == BrushView.SIDE) viewport.copy(right = viewport.center.x - gap / 2) else viewport
    private val right = if (view == BrushView.SIDE) viewport.copy(left = viewport.center.x + gap / 2) else viewport
    private val fit = minOf(right.width / width, right.height / height)
    private val fitWidth = width * fit
    private val fitHeight = height * fit

    private fun page(pane: Rect): Rect {
        val paneCenter = pane.center + limitPan(state.pan, state.zoom)
        val half = Offset(fitWidth * state.zoom / 2, fitHeight * state.zoom / 2)
        return Rect(paneCenter - half, paneCenter + half)
    }

    val resultPage = page(right)
    val originalPage = page(left)
    val divider = resultPage.left + resultPage.width * state.split
    val resultArea = when (view) {
        BrushView.RESULT, BrushView.SIDE -> resultPage.intersect(right)
        BrushView.SLIDE -> resultPage.intersect(right.copy(left = divider.coerceIn(right.left, right.right)))
        BrushView.ORIGINAL -> Rect.Zero
    }
    val originalArea = when (view) {
        BrushView.ORIGINAL, BrushView.SIDE -> originalPage.intersect(left)
        BrushView.SLIDE -> originalPage.intersect(left.copy(right = divider.coerceIn(left.left, left.right)))
        BrushView.RESULT -> Rect.Zero
    }
    val slideTop = maxOf(viewport.top, originalPage.top)
    val slideBottom = minOf(viewport.bottom, originalPage.bottom)
    val visibleResultPage = resultPage.intersect(right)

    fun draggedSplit(dx: Float): Float {
        val visibleDivider = divider.coerceIn(visibleResultPage.left, visibleResultPage.right)
        return ((visibleDivider + dx - resultPage.left) / resultPage.width).coerceIn(0f, 1f)
    }

    fun position(point: BrushPoint) = Offset(
        resultPage.left + point.x * resultPage.width,
        resultPage.top + point.y * resultPage.height
    )

    val clip: MaskRect? get() = if (resultArea.isEmpty) null else {
        val start = point(resultArea.topLeft)
        val end = point(resultArea.bottomRight)
        if (start.x < end.x && start.y < end.y) MaskRect(start.x, start.y, end.x, end.y) else null
    }

    fun point(position: Offset) = BrushPoint(
        ((position.x - resultPage.left) / resultPage.width).coerceIn(0f, 1f),
        ((position.y - resultPage.top) / resultPage.height).coerceIn(0f, 1f)
    )

    fun paneCenter(focus: Offset): Offset = if (focus.x < viewport.center.x) left.center else right.center

    fun limitPan(pan: Offset, zoom: Float): Offset {
        val x = ((fitWidth * zoom - right.width) / 2).coerceAtLeast(0f)
        val y = ((fitHeight * zoom - right.height) / 2).coerceAtLeast(0f)
        return Offset(pan.x.coerceIn(-x, x), pan.y.coerceIn(-y, y))
    }
}

/** Clip a center segment to the visible result, keeping out-of-bounds excursions separate. */
private fun clipSegment(start: Offset, end: Offset, rect: Rect): Pair<Offset, Offset>? {
    var first = 0f
    var last = 1f
    val delta = end - start
    fun edge(p: Float, q: Float): Boolean {
        if (p == 0f) return q >= 0f
        if (p < 0f) first = maxOf(first, q / p) else last = minOf(last, q / p)
        return first <= last
    }
    if (!edge(-delta.x, start.x - rect.left) || !edge(delta.x, rect.right - start.x) ||
        !edge(-delta.y, start.y - rect.top) || !edge(delta.y, rect.bottom - start.y)) return null
    return start + delta * first to start + delta * last
}
