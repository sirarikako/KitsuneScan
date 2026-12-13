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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.ai.ComparisonBitmapLease
import com.kitsunescan.engine.renderer.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BrushEditorScreen(
    session: BrushSession,
    busy: Boolean,
    vm: EditorViewModel,
    viewportState: MutableState<BrushViewport>,
    host: EditorWorkspaceHost,
    fallback: Bitmap?,
    fallbackLease: ComparisonBitmapLease?,
    visualIdentity: PreviewIdentity?,
    onViewportChanged: (CanvasAnchor) -> Unit
) {
    val snapshot = session.snapshot
    var viewport by viewportState
    SideEffect { onViewportChanged(viewport.anchor) }
    var sliding by rememberSaveable(snapshot) { mutableStateOf(session.initialSliding) }
    var chosenTool by remember(snapshot) { mutableStateOf<BrushTool?>(null) }
    var width by remember(snapshot) { mutableFloatStateOf(.05f) }
    var cursor by remember(snapshot) { mutableStateOf<BrushPoint?>(null) }
    val activeStroke = remember(snapshot) { mutableStateOf<BrushStroke?>(null) }
    var active by activeStroke
    var canvasOwnsTouch by remember(snapshot) { mutableStateOf(false) }
    var canvasSize by remember(snapshot) { mutableStateOf(IntSize.Zero) }
    val originalPreview = remember(snapshot) { OriginalPreviewState() }
    var askExit by remember(snapshot) { mutableStateOf(false) }
    val fitMargin = with(LocalDensity.current) { 8.dp.toPx() }
    val added = session.added
    val regions = remember(snapshot.mask?.regionsJson) { MaskRegions.parse(snapshot.mask?.regionsJson) }
    val existingStrokes = remember(snapshot.mask?.strokesJson) { BrushStrokes.parse(snapshot.mask?.strokesJson) }
    val overlap = remember(added, regions, existingStrokes) {
        (existingStrokes + added).any { stroke ->
            regions.any { stroke.overlaps(it, snapshot.geometry.width, snapshot.geometry.height) }
        }
    }
    val zoomed = viewport.anchor.scale > 0f
    var retry by remember(session.key) { mutableIntStateOf(0) }
    val previewState = rememberBrushPreview(session, vm, activeStroke, zoomed, retry)
    val (displayed, failed) = previewState.value
    val presentation = remember(previewState, activeStroke) { BrushPresentation(session.key, previewState, activeStroke) }
    DisposableEffect(presentation) {
        vm.attachBrushPresentation(presentation)
        onDispose { vm.detachBrushPresentation(presentation) }
    }
    val applyEnabled = vm.canApplyBrush(presentation)
    val preview = displayed?.images?.preview
    val tool by rememberUpdatedState(chosenTool ?: when {
        preview?.canErase == true -> BrushTool.ERASE
        preview?.canRestore == true -> BrushTool.RESTORE
        else -> null
    })
    val original = displayed?.images?.original
    val result = displayed?.images?.result
    val comparisonEnabled = !busy && !failed && active == null && !askExit
    val originalEnabled = comparisonEnabled && original != null
    val showingOriginal = originalPreview.isShowing(originalEnabled)
    val historyEnabled = !busy && active == null && !askExit && !showingOriginal
    val toolsEnabled = historyEnabled && !failed
    val showSplit = sliding && !showingOriginal

    fun close() {
        if (busy || active != null) return
        if (added.isEmpty()) vm.closeBrush() else askExit = true
    }

    BackHandler { close() }

    if (askExit) {
        ScanDialog(
            onDismissRequest = { askExit = false },
            title = { Text(stringResource(R.string.brush_exit_title)) },
            text = { Text(stringResource(R.string.brush_exit_message)) },
            confirmButton = {
                ScanDialogActionRow {
                    ScanDialogAction(ScanDialogActionRole.Destructive, onClick = { askExit = false; vm.closeBrush() },
                        modifier = Modifier.testTag("brush-exit-discard")) {
                        Text(stringResource(R.string.editor_discard))
                    }
                    ScanDialogAction(ScanDialogActionRole.Secondary, onClick = { askExit = false },
                        modifier = Modifier.testTag("brush-exit-continue")) {
                        Text(stringResource(R.string.editor_continue))
                    }
                    ScanDialogAction(ScanDialogActionRole.Primary,
                        onClick = { if (vm.applyBrush(presentation)) askExit = false },
                        modifier = Modifier.testTag("brush-exit-apply"), enabled = applyEnabled) {
                        Text(stringResource(R.string.brush_apply))
                    }
                }
            }
        )
    }

    Box(Modifier.fillMaxSize()) {
        host(WorkspaceSlots(
            mode = WorkspaceVisualMode.BRUSH,
            top = { visualReady ->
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
                    navigationIcon = {
                        ScanIconButton(ScanIcon.BACK, stringResource(R.string.back), ::close,
                            Modifier.testTag("brush-back"), visualReady && !busy && active == null)
                    },
                    actions = {
                        ScanIconButton(ScanIcon.UNDO, stringResource(R.string.action_undo), vm::undoBrushStroke,
                            Modifier.testTag("brush-undo"), visualReady && historyEnabled && added.isNotEmpty())
                        ScanIconButton(ScanIcon.REDO, stringResource(R.string.action_redo), vm::redoBrushStroke,
                            Modifier.testTag("brush-redo"), visualReady && historyEnabled && session.undone.isNotEmpty())
                        ScanIconButton(
                            ScanIcon.CHECK, stringResource(R.string.brush_apply), { vm.applyBrush(presentation) },
                            modifier = Modifier.testTag("brush-apply"),
                            enabled = visualReady && applyEnabled && !askExit,
                            colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.primary)
                        )
                    }
                )
            },
            canvas = { visit ->
                SideEffect { presentation.displayed = displayed.takeIf { visit.interactive } }
                val before = original
                val after = result
                val prepared = preview
                val canvas = Modifier.fillMaxSize().clipToBounds().background(LocalCanvasTone.current.color)
                Box(canvas) {
                    if (before == null || after == null || prepared == null) {
                        val inherited = visit.source
                        var origin by remember { mutableStateOf<Offset?>(null) }
                        Canvas(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }
                            .testTag("brush-visual-hold")) {
                            val root = origin ?: return@Canvas
                            val fit = WorkspaceCanvasLayout(size,
                                Size(snapshot.geometry.width.toFloat(), snapshot.geometry.height.toFloat()), fitMargin)
                            val rect = fit.display(viewport.anchor).image.translate(root)
                            val visible = Rect(root, size)
                            val frame = inherited?.reposition(rect, visible) ?: fallback?.let { bitmap ->
                                WorkspaceFrame(rect, visible, viewport.anchor, leases = listOfNotNull(fallbackLease)) { bounds, alpha ->
                                    drawBrushPage(bitmap, bounds, bounds, alpha = alpha)
                                }
                            }
                            frame?.let { visit.present(this, it, ready = false) }
                        }
                    } else {
                        val tone = LocalCanvasTone.current.color
                        val magnifying = stringResource(R.string.brush_lens)
                        val canRestore = prepared.canRestore
                        val canErase = prepared.canErase
                        val eraseFill = prepared.fill
                        BoxWithConstraints(Modifier.fillMaxSize().onSizeChanged { canvasSize = it }
                            .testTag("brush-canvas").semantics {
                            if (active != null) stateDescription = magnifying
                        }.pointerInput(snapshot, busy, failed, visit.interactive, canRestore, canErase, eraseFill, showSplit, showingOriginal) {
                            var lastTapTime = 0L
                            var lastTapPosition = Offset.Unspecified
                            val handleRadius = 24.dp.toPx()
                            val widthPx = snapshot.geometry.width
                            val heightPx = snapshot.geometry.height
                            if (busy || failed || !visit.interactive) return@pointerInput
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                // A child that claims down owns the whole gesture, including any later fingers.
                                if (down.isConsumed) return@awaitEachGesture
                                val viewportRect = Rect(Offset.Zero, Size(size.width.toFloat(), size.height.toFloat()))
                                val margin = fitMargin
                                val layout = BrushLayout(viewportRect, widthPx, heightPx, viewport, showSplit, showingOriginal, margin)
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
                                        active = BrushStroke(checkNotNull(selected), strokeWidth, checkNotNull(crop), paths.map { it.toList() },
                                            fill = if (selected == BrushTool.ERASE) eraseFill else EraseFill.RECORDED)
                                    }
                                }
                                if (drawing) {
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
                                            transformed = true
                                            val focus = event.calculateCentroid(useCurrent = false)
                                            val pan = event.calculatePan()
                                            val base = viewport
                                            val navigation = BrushLayout(viewportRect, widthPx, heightPx, base, margin = margin)
                                            viewport = navigation.navigate(
                                                focus.takeUnless { it == Offset.Unspecified } ?: viewportRect.center,
                                                pan, event.calculateZoom()
                                            )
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
                                                showingOriginal -> {
                                                    viewport = BrushLayout(viewportRect, widthPx, heightPx, viewport, margin = margin)
                                                        .navigate(viewportRect.center, delta, 1f)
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
                                            viewport = BrushLayout(viewportRect, widthPx, heightPx, viewport, margin = margin)
                                                .toggleZoom()
                                            lastTapTime = 0L
                                        } else {
                                            lastTapTime = down.uptimeMillis
                                            lastTapPosition = down.position
                                        }
                                    }
                                } finally {
                                    canvasOwnsTouch = false
                                    active = null
                                }
                            }
                        }) {
                            val canvasBounds = Rect(0f, 0f, constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
                            val layout = BrushLayout(canvasBounds, snapshot.geometry.width, snapshot.geometry.height,
                                viewport, showSplit, showingOriginal, fitMargin)
                            val target = layout.position(cursor ?: BrushPoint(.5f, .5f))
                            val brushRadius = (active?.width ?: width) * layout.resultPage.size.minDimension / 2
                            val area = layout.resultArea
                            var origin by remember { mutableStateOf<Offset?>(null) }
                            Canvas(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }) {
                                val root = origin
                                if (root != null && !layout.resultPage.isEmpty) {
                                    val frame = workspaceComparisonFrame(layout, root, size, viewport.anchor,
                                        before, after, showSplit, showingOriginal, displayed.patches.values,
                                        edited = active != null || added.isNotEmpty() || displayed.frame.strokes.isNotEmpty())
                                    visit.present(this, frame)
                                }
                                if (visit.interactive && tool != null && !area.isEmpty) {
                                    clipRect(area.left, area.top, area.right, area.bottom) {
                                        drawBrushOutline(target, brushRadius)
                                    }
                                }
                            }
                            if (showSplit) {
                                ComparisonHandle(
                                    canvas = canvasBounds,
                                    page = layout.resultPage,
                                    viewport = viewportState,
                                    tag = "brush-compare-handle",
                                    enabled = visit.interactive && !busy && !failed,
                                    canStartDrag = { !canvasOwnsTouch }
                                )
                            }
                            if (zoomed && !visit.prefersSourceDetail &&
                                (after.width < snapshot.geometry.width || after.height < snapshot.geometry.height)) {
                                Surface(Modifier.align(Alignment.BottomCenter).padding(ScanSpacing.small).testTag("brush-hd-pending")) {
                                    Text(stringResource(R.string.editor_compare_hd_pending), Modifier.padding(ScanSpacing.small),
                                        style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                    if (failed) {
                        Surface(Modifier.align(Alignment.BottomCenter).padding(ScanSpacing.small)) {
                            Column(Modifier.padding(ScanSpacing.grid), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(stringResource(R.string.preview_failed))
                                TextButton(onClick = { retry++ }, modifier = Modifier.testTag("brush-preview-retry")) {
                                    Text(stringResource(R.string.retry))
                                }
                            }
                        }
                    } else if (prepared == null) {
                        Surface(Modifier.align(Alignment.BottomCenter).padding(ScanSpacing.small)) {
                            Text(stringResource(R.string.brush_checking_sources), Modifier.padding(8.dp),
                                style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            },
            bottom = { visualReady ->
                val panelHeight = maxHeight * .47f
                ComparisonPanel(panelHeight) {
                    val diameter = stringResource(R.string.brush_size)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small),
                        verticalAlignment = Alignment.CenterVertically) {
                        val percentage = stringResource(R.string.brush_percent, width * 100f)
                        Text(
                            stringResource(R.string.brush_size_status, diameter, percentage),
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.labelMedium
                        )
                        ComparisonActions(
                            sliding = sliding,
                            onToggleSlide = { sliding = it },
                            slideEnabled = visualReady && comparisonEnabled,
                            originalPreview = originalPreview,
                            originalEnabled = visualReady && originalEnabled,
                            tagPrefix = "brush"
                        )
                    }
                    val sliderColor = MaterialTheme.colorScheme.onSurfaceVariant
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)) {
                        Canvas(Modifier.size(12.dp)) { drawCircle(sliderColor, 2.dp.toPx()) }
                        Slider(value = width, onValueChange = { width = it }, enabled = visualReady && tool != null && toolsEnabled,
                            valueRange = 0.004f..0.12f, modifier = Modifier.weight(1f)
                                .semantics { contentDescription = diameter }.testTag("brush-size"))
                        Canvas(Modifier.size(16.dp)) { drawCircle(sliderColor, 6.dp.toPx()) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(ScanSpacing.grid)) {
                        BrushTool.entries.forEach { option ->
                            val restore = option == BrushTool.RESTORE
                            val available = if (restore) preview?.canRestore == true else preview?.canErase == true
                            val label = stringResource(if (restore) R.string.brush_restore else R.string.brush_erase)
                            val accessible = stringResource(if (restore) R.string.brush_restore_label else R.string.brush_erase_label)
                            Column(Modifier.weight(1f)) {
                                BrushToolButton(
                                    icon = if (restore) ScanIcon.UNDO else ScanIcon.ERASER,
                                    label = label,
                                    onClick = {
                                        chosenTool = option
                                        cursor = null
                                    },
                                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = accessible }
                                        .testTag("brush-tool-${option.name.lowercase()}"),
                                    enabled = visualReady && toolsEnabled && available,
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
            },
            canShowWithoutFrame = true,
            keepSource = displayed == null,
            identity = visualIdentity
        ))
        val stroke = active
        val point = cursor
        if (stroke != null && point != null && result != null && canvasSize != IntSize.Zero) {
            val canvasBounds = Rect(0f, 0f, canvasSize.width.toFloat(), canvasSize.height.toFloat())
            val layout = BrushLayout(canvasBounds, snapshot.geometry.width, snapshot.geometry.height,
                viewport, showSplit, showingOriginal, fitMargin)
            val target = layout.position(point)
            val visible = layout.resultPage.intersect(canvasBounds)
            val radius = stroke.width * layout.resultPage.size.minDimension / 2
            // Allow room for the lens below the toolbar, even with a zoomed-in brush.
            val clearance = with(LocalDensity.current) { 80.dp.toPx() }
            val switchAt = maxOf(visible.top + visible.height * .2f, clearance + radius)
            BrushMagnifier(
                displayed.images, displayed.patches.values, layout.resultPage, target, radius,
                atBottom = target.y < minOf(switchAt, visible.center.y)
            )
        }
    }
}

private const val BrushMagnification = 1.5f

@Composable
private fun BrushMagnifier(
    images: BrushImages,
    patches: Collection<BrushPatch>,
    page: Rect,
    target: Offset,
    brushRadius: Float,
    atBottom: Boolean
) {
    BoxWithConstraints(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = if (atBottom) Alignment.BottomCenter else Alignment.TopCenter
    ) {
        val gap = 4.dp
        val scale = minOf(1f, maxWidth / (320.dp + gap), maxHeight / 240.dp)
        val lens = Modifier.size(160.dp * scale, 120.dp * scale)
        Row(Modifier.testTag("brush-magnifier"), horizontalArrangement = Arrangement.spacedBy(gap * scale)) {
            BrushLens(lens.testTag("brush-input-lens"), target, brushRadius,
                available = images.preview.canRestore) {
                images.binaryLens?.draw(this, page, target, BrushMagnification)
                images.inputBitmap?.let { drawBrushPage(it, page, page) }
            }
            BrushLens(lens.testTag("brush-result-lens"), target, brushRadius) {
                drawBrushPage(images.result, page, page, patches)
            }
        }
    }
}

@Composable
private fun BrushLens(
    modifier: Modifier,
    target: Offset,
    brushRadius: Float,
    available: Boolean = true,
    drawPage: DrawScope.() -> Unit
) {
    val tone = LocalCanvasTone.current.color
    val lens = remember { Path() }
    Box(modifier, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val rim = minOf(1.5.dp.toPx(), size.minDimension / 4)
            val corner = CornerRadius(minOf(16.dp.toPx(), size.minDimension / 2) - rim)
            val bounds = Rect(Offset.Zero, size).deflate(rim)
            lens.rewind()
            lens.addRoundRect(RoundRect(bounds, corner))
            clipPath(lens) {
                drawRect(tone)
                if (available) {
                    withTransform({
                        translate(center.x - target.x, center.y - target.y)
                        scale(BrushMagnification, BrushMagnification, pivot = target)
                    }) {
                        drawPage()
                    }
                    drawBrushOutline(center, brushRadius * BrushMagnification)
                }
            }
            drawRoundRect(Color.Black, bounds.topLeft, bounds.size, corner, style = Stroke(2 * rim))
            drawRoundRect(Color.White, bounds.topLeft, bounds.size, corner, style = Stroke(rim * .55f))
        }
        if (!available) {
            Surface(shape = MaterialTheme.shapes.small) {
                Text(stringResource(R.string.brush_no_input), Modifier.padding(4.dp),
                    style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

internal fun DrawScope.drawBrushPage(bitmap: Bitmap, page: Rect, area: Rect,
    patches: Collection<BrushPatch> = emptyList(), alpha: Float = 1f) {
    if (area.isEmpty) return
    clipRect(area.left, area.top, area.right, area.bottom) {
        withTransform({
            translate(page.left, page.top)
            scale(page.width / bitmap.width, page.height / bitmap.height, pivot = Offset.Zero)
        }) {
            drawImage(bitmap.asImageBitmap(), dstSize = IntSize(bitmap.width, bitmap.height),
                filterQuality = FilterQuality.Medium, alpha = alpha)
            for (patch in patches) {
                drawImage(patch.bitmap.asImageBitmap(), dstOffset = IntOffset(patch.area.left, patch.area.top),
                    dstSize = IntSize(patch.bitmap.width, patch.bitmap.height),
                    filterQuality = FilterQuality.Medium, alpha = alpha)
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

internal class BrushLayout(
    private val viewport: Rect,
    width: Int,
    height: Int,
    private val state: BrushViewport,
    sliding: Boolean = false,
    showingOriginal: Boolean = false,
    margin: Float = 0f
) {
    private val mapping = WorkspaceCanvasLayout(viewport.size, Size(width.toFloat(), height.toFloat()), margin)
    val resultPage: Rect = mapping.display(state.anchor).image.translate(viewport.topLeft)
    val splitFraction = state.split
    val divider = resultPage.left + resultPage.width * splitFraction
    private val splitX = divider.coerceIn(viewport.left, viewport.right)
    val resultArea = when {
        showingOriginal -> Rect.Zero
        sliding -> resultPage.intersect(viewport.copy(left = splitX))
        else -> resultPage.intersect(viewport)
    }
    val originalArea = when {
        showingOriginal -> resultPage.intersect(viewport)
        sliding -> resultPage.intersect(viewport.copy(right = splitX))
        else -> Rect.Zero
    }
    val slideTop = maxOf(viewport.top, resultPage.top)
    val slideBottom = minOf(viewport.bottom, resultPage.bottom)
    private val display = CanvasDisplay(resultPage)
    fun position(point: BrushPoint) = display.screen(Offset(point.x, point.y))

    val clip: MaskRect? get() = if (resultArea.isEmpty) null else {
        val start = point(resultArea.topLeft)
        val end = point(resultArea.bottomRight)
        if (start.x < end.x && start.y < end.y) MaskRect(start.x, start.y, end.x, end.y) else null
    }

    fun point(position: Offset): BrushPoint {
        val normalized = display.normalized(position)
        return BrushPoint(normalized.x.coerceIn(0f, 1f), normalized.y.coerceIn(0f, 1f))
    }

    fun navigate(focal: Offset, pan: Offset, zoom: Float): BrushViewport =
        state.copy(anchor = mapping.transform(state.anchor, focal - viewport.topLeft, pan, zoom))

    fun toggleZoom(): BrushViewport =
        state.copy(anchor = if (state.anchor.scale > 0f) CanvasAnchor()
        else CanvasAnchor(scale = mapping.fitScale * 2.5f))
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
