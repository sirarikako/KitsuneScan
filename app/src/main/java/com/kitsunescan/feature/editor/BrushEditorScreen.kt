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
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.renderer.*
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun BrushEditorScreen(session: BrushSession, busy: Boolean, vm: EditorViewModel, snack: SnackbarHostState) {
    val snapshot = session.snapshot
    var viewport by remember(snapshot) { mutableStateOf(session.viewport) }
    var tool by remember(snapshot) { mutableStateOf<BrushTool?>(null) }
    var width by remember(snapshot) { mutableFloatStateOf(.025f) }
    var cursor by remember(snapshot) { mutableStateOf<BrushPoint?>(null) }
    val activeStroke = remember(snapshot) { mutableStateOf<BrushStroke?>(null) }
    var active by activeStroke
    var finger by remember(snapshot) { mutableStateOf<Offset?>(null) }
    var holdingOriginal by remember(snapshot) { mutableStateOf(false) }
    var askExit by remember(snapshot) { mutableStateOf(false) }
    val originalHint = stringResource(R.string.brush_original_hint)
    val scope = rememberCoroutineScope()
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
        snackbarHost = { SnackbarHost(snack) },
        topBar = {
            ScanTopBar(
                title = { Text(stringResource(R.string.brush_title), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                navigationIcon = { ScanIconButton(ScanIcon.BACK, stringResource(R.string.back), ::close,
                    Modifier.testTag("brush-back"), !busy) },
                actions = {
                    ScanIconButton(ScanIcon.UNDO, stringResource(R.string.action_undo), vm::undoBrushStroke,
                        Modifier.testTag("brush-undo"), !busy && active == null && added.isNotEmpty())
                    ScanIconButton(ScanIcon.REDO, stringResource(R.string.action_redo), vm::redoBrushStroke,
                        Modifier.testTag("brush-redo"), !busy && active == null && session.undone.isNotEmpty())
                    FilledTonalIconButton(
                        onClick = vm::applyBrush,
                        modifier = Modifier.sizeIn(minWidth = ScanSpacing.touch, minHeight = ScanSpacing.touch)
                            .testTag("brush-apply"),
                        enabled = !busy && !failed && active == null && added.isNotEmpty()
                    ) {
                        ScanGlyph(ScanIcon.CHECK, stringResource(R.string.brush_apply))
                    }
                }
            )
        }
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            val panelHeight = maxHeight * .47f
            Column(Modifier.fillMaxSize()) {
                ComparisonModes(viewport.view, { mode ->
                    holdingOriginal = false
                    viewport = viewport.copy(view = mode)
                    cursor = null
                }, "brush", !busy && active == null)

                val before = original
                val after = result
                val prepared = preview
                val canvas = Modifier.weight(1f).fillMaxWidth().clipToBounds().background(LocalCanvasTone.current.color)
                if (before == null || after == null || prepared == null) {
                    Box(canvas, contentAlignment = Alignment.Center) {
                        if (failed) Surface { Text(stringResource(R.string.preview_failed), Modifier.padding(8.dp)) }
                        else CircularProgressIndicator()
                    }
                } else {
                    val currentViewport by rememberUpdatedState(viewport)
                    val currentTool by rememberUpdatedState(tool)
                    val currentWidth by rememberUpdatedState(width)
                    val currentView by rememberUpdatedState(view)
                    val handleLabel = stringResource(R.string.editor_compare_handle)
                    val tone = LocalCanvasTone.current.color
                    val accent = MaterialTheme.colorScheme.primary
                    val lens = remember { Path() }
                    val magnifying = stringResource(R.string.brush_lens)
                    val canRestore = prepared.reference != null
                    val canErase = prepared.white != null
                    BoxWithConstraints(canvas) {
                        val density = LocalDensity.current
                        val gap = with(density) { 4.dp.toPx() }
                        val radius = with(density) { 24.dp.toPx() }
                        val canvasSize = constraints.maxWidth to constraints.maxHeight
                        val uiLayout = BrushLayout(Rect(0f, 0f, canvasSize.first.toFloat(), canvasSize.second.toFloat()),
                            snapshot.geometry.width, snapshot.geometry.height, viewport, view, gap, radius)
                        Canvas(
                            Modifier.fillMaxSize().testTag("brush-canvas").semantics {
                                if (active != null && finger != null) stateDescription = magnifying
                            }.pointerInput(snapshot, busy, failed, canRestore, canErase, canvasSize) {
                                var lastTapTime = 0L
                                var lastTapPosition = Offset.Unspecified
                                val densityGap = 4.dp.toPx()
                                val handleRadius = 24.dp.toPx()
                                val widthPx = snapshot.geometry.width
                                val heightPx = snapshot.geometry.height
                                val viewportRect = Rect(0f, 0f, size.width.toFloat(), size.height.toFloat())
                                if (busy || failed) return@pointerInput
                                awaitEachGesture {
                                    val down = awaitFirstDown()
                                    val settings = currentViewport
                                    val layout = BrushLayout(viewportRect, widthPx, heightPx, settings, currentView, densityGap, handleRadius)
                                    val strokeWidth = currentWidth
                                    val selected = currentTool?.takeIf { if (it == BrushTool.RESTORE) canRestore else canErase }
                                    val crop = layout.clip
                                    val atHandle = currentView == BrushView.SLIDE && layout.handle != null &&
                                        kotlin.math.abs(down.position.x - layout.handle.x) <= handleRadius &&
                                        kotlin.math.abs(down.position.y - layout.handle.y) <= handleRadius
                                    val drawing = !atHandle && selected != null && layout.resultArea.contains(down.position) && crop != null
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
                                        finger = down.position
                                        val point = layout.point(down.position)
                                        cursor = point
                                        paths.add(mutableListOf(point))
                                        publishStroke()
                                    } else if (currentView == BrushView.ORIGINAL && selected != null && layout.originalArea.contains(down.position)) {
                                        scope.launch { snack.showSnackbar(originalHint, duration = SnackbarDuration.Short) }
                                    }
                                    down.consume()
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
                                                finger = null
                                                transformed = true
                                                val focus = event.calculateCentroid(useCurrent = false)
                                                val pan = event.calculatePan()
                                                val base = currentViewport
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
                                                    atHandle -> {
                                                        val state = currentViewport
                                                        viewport = state.copy(
                                                            split = (state.split + delta.x / layout.resultPage.width).coerceIn(0f, 1f),
                                                            handleY = (state.handleY + delta.y / layout.handleRange).coerceIn(0f, 1f)
                                                        )
                                                    }
                                                    drawing -> {
                                                        finger = change.position.takeIf(layout.resultArea::contains)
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
                                                    currentView == BrushView.ORIGINAL ||
                                                        (currentView == BrushView.SIDE && layout.originalArea.contains(down.position)) -> {
                                                        val state = currentViewport
                                                        viewport = state.copy(pan = layout.limitPan(state.pan + delta, state.zoom))
                                                    }
                                                }
                                                last = change.position
                                                change.consume()
                                            }
                                        }
                                        if (drawing && !transformed && !interrupted) active?.let(vm::addBrushStroke)
                                        if (!drawing && !atHandle && !moved && !transformed && !interrupted) {
                                            if (down.uptimeMillis - lastTapTime in 1..viewConfiguration.doubleTapTimeoutMillis &&
                                                lastTapPosition != Offset.Unspecified &&
                                                (lastTapPosition - down.position).getDistance() < handleRadius
                                            ) {
                                                viewport = currentViewport.copy(zoom = if (currentViewport.zoom > 1f) 1f else 2.5f,
                                                    pan = Offset.Zero)
                                                lastTapTime = 0L
                                            } else {
                                                lastTapTime = down.uptimeMillis
                                                lastTapPosition = down.position
                                            }
                                        }
                                    } finally {
                                        active = null
                                        finger = null
                                    }
                                }
                            }
                        ) {
                            val layout = BrushLayout(Rect(Offset.Zero, size), snapshot.geometry.width, snapshot.geometry.height, viewport, view,
                                4.dp.toPx(), 24.dp.toPx())
                            fun drawPage(bitmap: Bitmap, page: Rect, area: Rect, drawPatches: Boolean) {
                                if (area.isEmpty) return
                                clipRect(area.left, area.top, area.right, area.bottom) {
                                    withTransform({
                                        translate(page.left, page.top)
                                        scale(page.width / bitmap.width, page.height / bitmap.height, pivot = Offset.Zero)
                                    }) {
                                        drawImage(bitmap.asImageBitmap())
                                        if (drawPatches) displayed.patches.values.forEach {
                                            drawImage(it.bitmap.asImageBitmap(), Offset(it.area.left.toFloat(), it.area.top.toFloat()))
                                        }
                                    }
                                }
                            }
                            drawPage(before, layout.originalPage, layout.originalArea, false)
                            drawPage(after, layout.resultPage, layout.resultArea, true)
                            layout.handle?.let { drawComparisonDivider(it.x, layout.slideTop, layout.slideBottom) }
                            val pointer = cursor ?: BrushPoint(.5f, .5f)
                            if (tool != null && view != BrushView.ORIGINAL && !layout.resultArea.isEmpty) {
                                val target = Offset(layout.resultPage.left + pointer.x * layout.resultPage.width,
                                    layout.resultPage.top + pointer.y * layout.resultPage.height)
                                val brushWidth = active?.width ?: width
                                val brushRadius = brushWidth * minOf(layout.resultPage.width, layout.resultPage.height) / 2
                                val area = layout.resultArea
                                clipRect(area.left, area.top, area.right, area.bottom) {
                                    drawBrushOutline(target, brushRadius)
                                }
                                val touch = finger
                                if (active != null && touch != null) {
                                    val inset = 8.dp.toPx()
                                    val clearance = 24.dp.toPx()
                                    val preferRight = touch.x < size.width / 2f
                                    var lensRadius = minOf(60.dp.toPx(), size.minDimension / 2f - inset)
                                    var center = geometryLensCenter(size, lensRadius, inset, clearance, target, touch, preferRight)
                                    if (center == null) {
                                        lensRadius = minOf(lensRadius, 44.dp.toPx())
                                        center = geometryLensCenter(size, lensRadius, inset, clearance, target, touch, preferRight)
                                    }
                                    if (center != null && lensRadius > 0f) {
                                        drawEditorMagnifier(center, lensRadius, lens, tone, accent) {
                                            withTransform({
                                                translate(center.x - target.x, center.y - target.y)
                                                scale(3f, 3f, pivot = target)
                                            }) {
                                                drawPage(before, layout.originalPage, layout.originalArea, false)
                                                drawPage(after, layout.resultPage, area, true)
                                            }
                                            drawBrushOutline(center, brushRadius * 3f)
                                        }
                                    }
                                }
                            }
                        }
                        uiLayout.handle?.let { handle ->
                            ComparisonHandle(Modifier.absoluteOffset {
                                IntOffset((handle.x - radius).roundToInt(), (handle.y - radius).roundToInt())
                            }.semantics {
                                contentDescription = handleLabel
                                progressBarRangeInfo = ProgressBarRangeInfo(viewport.split, 0f..1f)
                                setProgress { value -> viewport = viewport.copy(split = value.coerceIn(0f, 1f)); true }
                            }.testTag("brush-compare-handle"))
                        }
                        if (viewport.view == BrushView.RESULT && active == null && !busy) {
                            val label = stringResource(R.string.brush_hold_original)
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = .94f),
                                shape = MaterialTheme.shapes.large,
                                modifier = Modifier.align(Alignment.BottomEnd).padding(ScanSpacing.grid)
                                    .heightIn(min = ScanSpacing.touch).semantics {
                                        contentDescription = label
                                        role = Role.Button
                                        onClick { holdingOriginal = !holdingOriginal; true }
                                    }.testTag("brush-hold-original").pointerInput(snapshot) {
                                        detectTapGestures(onPress = {
                                            if (active == null) holdingOriginal = true
                                            try {
                                                tryAwaitRelease()
                                            } finally {
                                                holdingOriginal = false
                                            }
                                        })
                                    }
                            ) {
                                Box(Modifier.heightIn(min = ScanSpacing.touch).padding(horizontal = ScanSpacing.grid),
                                    contentAlignment = Alignment.Center) {
                                    ComparisonActionLabel(ScanIcon.IMAGES, label)
                                }
                            }
                        }
                        if (failed) {
                            Surface(Modifier.align(Alignment.Center)) {
                                Text(stringResource(R.string.preview_failed), Modifier.padding(ScanSpacing.grid))
                            }
                        }
                        if (zoomed && (after.width < snapshot.geometry.width || after.height < snapshot.geometry.height)) {
                            Surface(Modifier.align(Alignment.BottomCenter).padding(ScanSpacing.small)) {
                                Text(stringResource(R.string.editor_compare_hd_pending), Modifier.padding(ScanSpacing.small),
                                    style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }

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
                        Slider(value = width, onValueChange = { width = it }, enabled = tool != null && !busy && active == null,
                            valueRange = 0.004f..0.12f, modifier = Modifier.weight(1f)
                                .semantics { contentDescription = diameter }.testTag("brush-size"))
                        Canvas(Modifier.size(16.dp)) { drawCircle(sliderColor, 6.dp.toPx()) }
                    }
                    HorizontalDivider()
                    Row(horizontalArrangement = Arrangement.spacedBy(ScanSpacing.grid)) {
                        BrushTool.entries.forEach { option ->
                            val restore = option == BrushTool.RESTORE
                            val available = if (restore) prepared?.reference != null else prepared?.white != null
                            val label = stringResource(if (restore) R.string.brush_restore else R.string.brush_erase)
                            val accessible = stringResource(if (restore) R.string.brush_restore_label else R.string.brush_erase_label)
                            Column(Modifier.weight(1f)) {
                                BrushToolButton(
                                    icon = if (restore) ScanIcon.UNDO else ScanIcon.DELETE,
                                    label = label,
                                    onClick = {
                                        if (view == BrushView.ORIGINAL) scope.launch {
                                            snack.showSnackbar(originalHint, duration = SnackbarDuration.Short)
                                        } else {
                                            tool = option
                                            cursor = null
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = accessible }
                                        .testTag("brush-tool-${option.name.lowercase()}"),
                                    enabled = !busy && active == null && available && !failed,
                                    selected = tool == option
                                )
                                if (prepared != null && !available) Text(
                                    stringResource(if (restore) R.string.brush_missing_reference else R.string.brush_missing_white),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                    }
                    if (overlap) Text(stringResource(R.string.brush_overlap), style = MaterialTheme.typography.labelSmall)
                    if (prepared?.adjustment?.let { it != Adjustment() } == true) {
                        Text(stringResource(R.string.brush_adjustment_hint), style = MaterialTheme.typography.labelSmall)
                    }
                }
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
        color = if (selected) colors.primaryContainer else colors.surfaceContainerHigh,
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
    gap: Float,
    handleRadius: Float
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
    private val divider = resultPage.left + resultPage.width * state.split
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
    val handleRange = (slideBottom - slideTop - 2 * handleRadius).coerceAtLeast(1f)
    val handle = if (view == BrushView.SLIDE && divider in viewport.left..viewport.right && slideBottom > slideTop) {
        Offset(divider, if (slideBottom - slideTop > 2 * handleRadius) slideTop + handleRadius + handleRange * state.handleY
            else (slideTop + slideBottom) / 2)
    } else null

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
