package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.Trace
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.LocalCanvasTone

private data class CornerTouch(val corner: Int, val finger: Offset)

private class GeometryDrawCache {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    val imageMatrix = Matrix()
    val frame = Path()
    val source = Path()
    val lens = Path()
    val magnifiedFrame = Path()
}

internal fun fittedGeometryImage(canvas: Size, aspect: Float, margin: Float): Rect {
    return CanvasDisplay.fit(Rect(margin, margin, canvas.width - margin, canvas.height - margin), aspect, 1f).image
}

private fun geometryImageRect(canvas: Size, aspect: Float, margin: Float, zoom: Float, pan: Offset): Rect {
    val fit = fittedGeometryImage(canvas, aspect, margin)
    val width = fit.width * zoom
    val height = fit.height * zoom
    val limitX = (width - fit.width) / 2
    val limitY = (height - fit.height) / 2
    val center = fit.center + Offset(pan.x.coerceIn(-limitX, limitX), pan.y.coerceIn(-limitY, limitY))
    return Rect(center - Offset(width / 2, height / 2), Size(width, height))
}

private fun Rect.project(points: List<Float>, corner: Int) =
    CanvasDisplay(this).screen(Offset(points[2 * corner], points[2 * corner + 1]))

internal fun geometryCornerAt(position: Offset, image: Rect, points: List<Float>, radius: Float): Int? {
    if (image.isEmpty) return null
    val corner = (0..3).minBy { (image.project(points, it) - position).getDistanceSquared() }
    return corner.takeIf { (image.project(points, it) - position).getDistanceSquared() <= radius * radius }
}

@Composable
internal fun GeometryCanvas(bitmap: Bitmap, viewport: GeometryViewport, session: GeometrySession,
    denseGrid: Boolean, valid: Boolean, interactive: Boolean,
    onSelectionInRoot: (Rect?) -> Unit, modifier: Modifier = Modifier) {
    val tone = LocalCanvasTone.current.color
    val currentAspect by rememberUpdatedState(viewport.aspect)
    val errorColor = MaterialTheme.colorScheme.error
    val drawCache = remember { GeometryDrawCache() }
    var active by remember { mutableStateOf<CornerTouch?>(null) }
    var zoom by remember(session, session.viewportReset) { mutableStateOf(1f) }
    var pan by remember(session, session.viewportReset) { mutableStateOf(Offset.Zero) }
    var measuredSize by remember { mutableStateOf(Size.Zero) }
    var origin by remember { mutableStateOf<Offset?>(null) }
    val visit = LocalWorkspaceVisit.current
    val progress = visit.progress.value
    val margin = with(LocalDensity.current) { 24.dp.toPx() }
    val normalizedSelection = axisAlignedSelection(session.points)
        .takeIf { isCropRectangle(viewport.sourceBoundary) }
    val entry = visit.source.takeIf { visit.fromMode == WorkspaceVisualMode.EDITOR }
    var enteredWithScale by remember(session) { mutableStateOf(false) }
    val expandedInRoot = entry?.let { source -> normalizedSelection?.let { expandCropBounds(source.image, it) } }
        ?.let { CanvasDisplay.fit(it, viewport.aspect, 1f).image }
    val hasEntryScale = entry != null && entry.anchor.scale > 0f && expandedInRoot != null
    fun inheritedViewport(canvas: Size): Pair<Float, Offset>? {
        if (!hasEntryScale || enteredWithScale) return null
        val expanded = checkNotNull(expandedInRoot)
        val source = checkNotNull(entry)
        val fit = fittedGeometryImage(canvas, viewport.aspect, margin)
        if (fit.isEmpty) return null
        val factor = (expanded.width / fit.width).coerceIn(1f, 6f)
        val observed = CanvasDisplay(expanded).normalized(source.viewport.center)
        return factor to Offset((.5f - observed.x) * fit.width * factor, (.5f - observed.y) * fit.height * factor)
    }
    LaunchedEffect(visit.interactive, measuredSize, expandedInRoot) {
        if (!visit.interactive || measuredSize == Size.Zero || enteredWithScale) return@LaunchedEffect
        inheritedViewport(measuredSize)?.let { (factor, offset) ->
            zoom = factor
            pan = offset
        }
        enteredWithScale = true
    }
    val latestInteractive by rememberUpdatedState(interactive && (!hasEntryScale || enteredWithScale))
    SideEffect { visit.cropPaintsSource = expandedInRoot != null }
    val description = stringResource(R.string.preview)
    val magnifying = stringResource(R.string.geometry_corner_magnifying)
    Canvas(modifier.fillMaxSize().clipToBounds().background(tone).testTag("geometry-canvas")
        .onGloballyPositioned {
            origin = it.positionInRoot()
            measuredSize = Size(it.size.width.toFloat(), it.size.height.toFloat())
        }
        .semantics {
            contentDescription = description
            if (active != null) stateDescription = magnifying
        }
        .pointerInput(session, session.base, session.perspective, session.ratio, session.angle, session.viewportReset) {
            awaitEachGesture {
                val down = awaitFirstDown()
                if (!latestInteractive) return@awaitEachGesture
                val initialSize = size
                val canvasSize = Size(size.width.toFloat(), size.height.toFloat())
                val margin = 24.dp.toPx()
                val image = geometryImageRect(canvasSize, currentAspect, margin, zoom, pan)
                if (image.isEmpty) return@awaitEachGesture
                val corner = geometryCornerAt(down.position, image, session.points, 48.dp.toPx())
                if (corner == null) {
                    // The corner owns its gesture. Other gestures navigate the source cache only.
                    do {
                        val event = awaitPointerEvent()
                        if (event.changes.any { it.isConsumed }) break
                        val previous = geometryImageRect(canvasSize, currentAspect, margin, zoom, pan)
                        val centroid = event.calculateCentroid(useCurrent = false)
                        val nextZoom = (zoom * event.calculateZoom()).coerceIn(1f, 6f)
                        if (centroid != Offset.Unspecified) {
                            val nextCenter = centroid + (previous.center - centroid) * (nextZoom / zoom) + event.calculatePan()
                            val fit = fittedGeometryImage(canvasSize, currentAspect, margin)
                            val requested = nextCenter - fit.center
                            zoom = nextZoom
                            pan = geometryImageRect(canvasSize, currentAspect, margin, zoom, requested).center - fit.center
                            event.changes.forEach { if (it.position != it.previousPosition) it.consume() }
                        }
                    } while (event.changes.any { it.pressed } && size == initialSize)
                    return@awaitEachGesture
                }
                val grabOffset = image.project(session.points, corner) - down.position
                down.consume()
                active = CornerTouch(corner, down.position)
                val editGesture = session.beginEditGesture()
                try {
                    while (size == initialSize) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed || change.isConsumed) break
                        if (change.position != change.previousPosition) {
                            val target = change.position + grabOffset
                            val point = CanvasDisplay(image).normalized(target)
                            session.drag(corner, point.x, point.y, currentAspect)
                            active = CornerTouch(corner, change.position)
                            change.consume()
                        }
                    }
                } finally {
                    active = null
                    session.endEditGesture(editGesture)
                }
            }
        }) {
        Trace.beginSection("S06 draw geometry")
        try {
            val inherited = inheritedViewport(size)
            val target = geometryImageRect(size, viewport.aspect, margin, inherited?.first ?: zoom, inherited?.second ?: pan)
            val root = origin
            val expanded = root?.let { expandedInRoot?.translate(-it) }
            val image = if (expanded != null && progress < 1f) rectBetween(expanded, target, progress) else target
            if (image.isEmpty) return@Canvas
            val corners = List(4) { image.project(session.points, it) }
            val lineColor = (if (valid) Color(0xFF78E3B0) else errorColor).copy(alpha = progress)
            val path = drawCache.frame
            path.setPolygon(corners)
            drawGeometryBitmap(bitmap, viewport.matrix, image, drawCache)
            drawCache.source.setPolygon(List(4) { image.project(viewport.sourceBoundary, it) })
            clipPath(drawCache.source) {
                clipPath(path, clipOp = ClipOp.Difference) { drawRect(Color.Black.copy(alpha = .55f * progress)) }
            }
            val imageDisplay = CanvasDisplay(image)
            val chosen = normalizedSelection?.let {
                Rect(imageDisplay.screen(it.topLeft), imageDisplay.screen(it.bottomRight))
            }
            if (entry != null && root != null && expanded != null && chosen != null && progress < 1f) {
                translate(-root.x, -root.y) {
                    entry.draw(this, chosen.translate(root), 1f - progress, Rect(root, size))
                }
            }
            if (root != null) {
                val selected = chosen?.translate(root)
                visit.targetImage = target.translate(root)
                onSelectionInRoot(selected)
                val framePoints = session.points.toList()
                val sourceBoundary = viewport.sourceBoundary.toList()
                val frameProgress = progress
                val entryLayer = entry.takeIf { expanded != null && normalizedSelection != null && frameProgress < 1f }
                visit.record(WorkspaceFrame(image.translate(root), Rect(root, size), CanvasAnchor(), selected,
                    leases = entryLayer?.leases.orEmpty()) { rect, alpha ->
                    drawCache.paint.alpha = (255 * alpha).toInt()
                    try {
                        drawGeometryBitmap(bitmap, viewport.matrix, rect, drawCache)
                    } finally {
                        drawCache.paint.alpha = 255
                    }
                    drawCache.source.setPolygon(List(4) { rect.project(sourceBoundary, it) })
                    drawCache.frame.setPolygon(List(4) { rect.project(framePoints, it) })
                    clipPath(drawCache.source) {
                        clipPath(drawCache.frame, clipOp = ClipOp.Difference) {
                            drawRect(Color.Black.copy(alpha = .55f * alpha * frameProgress))
                        }
                    }
                    if (entryLayer != null && normalizedSelection != null) {
                        val display = CanvasDisplay(rect)
                        val aligned = Rect(display.screen(normalizedSelection.topLeft),
                            display.screen(normalizedSelection.bottomRight))
                        entryLayer.draw(this, aligned, alpha * (1f - frameProgress), rect)
                    }
                    drawPath(drawCache.frame, lineColor.copy(alpha = alpha * frameProgress), style = Stroke(1.5.dp.toPx()))
                })
            }
            drawPath(path, lineColor, style = Stroke(1.5.dp.toPx()))
            val divisions = if (denseGrid) 8 else 3
            for (i in 1 until divisions) {
                val fraction = i.toFloat() / divisions
                fun between(a: Int, b: Int) = corners[a] + (corners[b] - corners[a]) * fraction
                val grid = Color.White.copy(alpha = (if (denseGrid) .6f else .8f) * progress)
                drawLine(grid, between(0, 1), between(3, 2), 1.dp.toPx())
                drawLine(grid, between(0, 3), between(1, 2), 1.dp.toPx())
            }
            corners.forEachIndexed { i, point ->
                for (neighbor in listOf(corners[(i + 3) % 4], corners[(i + 1) % 4])) {
                    val edge = neighbor - point
                    val length = edge.getDistance()
                    if (length > 0f) {
                        val end = point + edge * (minOf(length / 2, 16.dp.toPx()) / length)
                        drawLine(lineColor, point, end, 3.dp.toPx(), StrokeCap.Round)
                    }
                }
                if (active?.corner == i) drawCircle(lineColor.copy(alpha = .25f), 10.dp.toPx(), point)
                drawCircle(lineColor, if (active?.corner == i) 4.dp.toPx() else 3.dp.toPx(), point)
            }
            active?.let { touch ->
                drawCornerMagnifier(bitmap, viewport.matrix, image, corners, touch, drawCache, tone, lineColor)
            }
        } finally {
            Trace.endSection()
        }
    }
}

private fun Path.setPolygon(points: List<Offset>) {
    rewind()
    moveTo(points.first().x, points.first().y)
    for (i in 1 until points.size) lineTo(points[i].x, points[i].y)
    close()
}

private fun DrawScope.drawGeometryBitmap(bitmap: Bitmap, normalized: Matrix, rect: Rect, cache: GeometryDrawCache) {
    clipRect(rect.left, rect.top, rect.right, rect.bottom) {
        val matrix = cache.imageMatrix.apply {
            setScale(1f / bitmap.width, 1f / bitmap.height)
            postConcat(normalized)
            postScale(rect.width, rect.height)
            postTranslate(rect.left, rect.top)
        }
        drawContext.canvas.nativeCanvas.drawBitmap(bitmap, matrix, cache.paint)
    }
}

internal fun geometryLensCenter(canvas: Size, radius: Float, inset: Float, clearance: Float,
    corner: Offset, finger: Offset, preferRight: Boolean): Offset? {
    val near = inset + radius
    val farX = canvas.width - near
    val farY = canvas.height - near
    if (farX < near || farY < near) return null
    val firstX = if (preferRight) farX else near
    val secondX = if (preferRight) near else farX
    val distance = radius + clearance
    return listOf(Offset(firstX, near), Offset(secondX, near), Offset(firstX, farY), Offset(secondX, farY))
        .firstOrNull { (it - corner).getDistance() >= distance && (it - finger).getDistance() >= distance }
}

private fun DrawScope.drawCornerMagnifier(bitmap: Bitmap, normalized: Matrix, image: Rect,
    corners: List<Offset>, touch: CornerTouch, cache: GeometryDrawCache, tone: Color, lineColor: Color) {
    val corner = corners[touch.corner]
    val inset = 8.dp.toPx()
    val clearance = 24.dp.toPx()
    val preferRight = touch.corner == 0 || touch.corner == 3
    var radius = minOf(60.dp.toPx(), size.minDimension / 2 - inset)
    var center = geometryLensCenter(size, radius, inset, clearance, corner, touch.finger, preferRight)
    if (center == null) {
        radius = minOf(radius, 44.dp.toPx())
        center = geometryLensCenter(size, radius, inset, clearance, corner, touch.finger, preferRight)
    }
    if (radius <= 0f || center == null) return
    drawEditorMagnifier(center, radius, cache.lens, tone, lineColor) {
        fun magnify(point: Offset) = center + (point - corner) * 3f
        drawGeometryBitmap(bitmap, normalized, Rect(magnify(image.topLeft), magnify(image.bottomRight)), cache)
        cache.magnifiedFrame.setPolygon(corners.map(::magnify))
        drawPath(cache.magnifiedFrame, lineColor, style = Stroke(2.dp.toPx()))
    }
}

internal fun DrawScope.drawEditorMagnifier(
    center: Offset,
    radius: Float,
    lens: Path,
    tone: Color,
    lineColor: Color,
    content: DrawScope.() -> Unit
) {
    lens.rewind()
    lens.addOval(Rect(center, radius))
    clipPath(lens) {
        drawCircle(tone, radius, center)
        content()
        val cross = 10.dp.toPx()
        for (axis in listOf(Offset(cross, 0f), Offset(0f, cross))) {
            drawLine(Color.Black, center - axis, center + axis, 3.dp.toPx())
            drawLine(Color.White, center - axis, center + axis, 1.dp.toPx())
        }
    }
    drawCircle(Color.Black, radius, center, style = Stroke(3.dp.toPx()))
    drawCircle(lineColor, radius, center, style = Stroke(1.dp.toPx()))
}
