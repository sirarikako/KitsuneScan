package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.data.RestorationRow
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.renderer.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.hypot

/**
 * S31 Rectangle Region Restore:
 * Full-screen neutral gray canvas allowing users to add, move, resize, delete, and undo
 * normalized rectangles that restore original L1 geometry pixels through an L3 mask without re-running AI.
 */
@Composable
internal fun RegionRestoreScreen(
    snapshot: RenderSnapshot,
    restoration: RestorationRow,
    initialRegions: List<MaskRect>,
    initialBitmap: Bitmap?,
    vm: EditorViewModel,
    onClose: () -> Unit,
    onApply: (List<MaskRect>) -> Unit
) {
    var regions by remember(restoration.id, initialRegions) { mutableStateOf(initialRegions) }
    var selectedIndex by remember(restoration.id, initialRegions) {
        mutableIntStateOf(if (initialRegions.isNotEmpty()) initialRegions.lastIndex else -1)
    }
    var undoStack by remember(restoration.id, initialRegions) { mutableStateOf<List<List<MaskRect>>>(emptyList()) }
    var renderedBitmap by remember(restoration.id) { mutableStateOf(initialBitmap) }
    var rendering by remember(restoration.id) { mutableStateOf(initialBitmap == null) }
    var renderFailed by remember(restoration.id) { mutableStateOf(false) }

    val activeFilter = remember(snapshot.adjustment?.parametersJson) {
        Adjustment.parse(snapshot.adjustment?.parametersJson).filter
    }
    val strokes = remember(snapshot.mask?.id, restoration.id) { vm.strokesForRegionScreen(snapshot, restoration) }
    val overlapsStrokes = remember(regions, strokes) {
        strokes.any { stroke -> regions.any { stroke.overlaps(it, snapshot.geometry.width, snapshot.geometry.height) } }
    }
    val aspect = snapshot.geometry.width.toFloat() / snapshot.geometry.height.coerceAtLeast(1)

    LaunchedEffect(restoration.id, regions) {
        rendering = true
        renderFailed = false
        try {
            if (renderedBitmap != null) delay(60)
            renderedBitmap = vm.renderMaskPreview(snapshot, restoration, regions, maxEdge = 1440)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            renderFailed = renderedBitmap == null
        } finally {
            rendering = false
        }
    }

    fun pushUndo(previous: List<MaskRect>) {
        undoStack = (undoStack + listOf(previous)).takeLast(30)
    }

    fun addRegion() {
        pushUndo(regions)
        val next = regions + MaskRegions.defaultNewRegion(regions)
        regions = next
        selectedIndex = next.lastIndex
    }

    fun deleteSelected() {
        val index = selectedIndex
        if (index !in regions.indices) return
        pushUndo(regions)
        val next = regions.toMutableList().apply { removeAt(index) }
        regions = next
        selectedIndex = when {
            next.isEmpty() -> -1
            index >= next.size -> next.lastIndex
            else -> index
        }
    }

    fun undoRegionEdit() {
        if (undoStack.isEmpty()) return
        val previous = undoStack.last()
        undoStack = undoStack.dropLast(1)
        regions = previous
        selectedIndex = if (previous.isNotEmpty()) selectedIndex.coerceIn(0, previous.lastIndex) else -1
    }

    val latestRegions by rememberUpdatedState(regions)
    val latestSelected by rememberUpdatedState(selectedIndex)
    val primaryColor = MaterialTheme.colorScheme.primary
    val onPrimaryColor = MaterialTheme.colorScheme.onPrimary

    BackHandler { onClose() }

    Scaffold(
        topBar = {
            ScanTopBar(
                title = { Text(stringResource(R.string.region_restore_title), maxLines = 1) },
                navigationIcon = {
                    ScanIconButton(
                        ScanIcon.BACK,
                        stringResource(R.string.back),
                        onClose,
                        Modifier.testTag("region-cancel")
                    )
                },
                actions = {
                    ScanIconButton(
                        ScanIcon.CHECK,
                        stringResource(R.string.editor_apply),
                        { onApply(regions) },
                        Modifier.testTag("region-confirm")
                    )
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (activeFilter == PageFilter.BLACK_WHITE) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.fillMaxWidth().testTag("region-bw-notice")
                ) {
                    Text(
                        stringResource(R.string.region_restore_bw_notice),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = ScanSpacing.page, vertical = ScanSpacing.small)
                    )
                }
            }

            if (overlapsStrokes) {
                Text(stringResource(R.string.brush_overlap),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = ScanSpacing.page, vertical = ScanSpacing.small),
                    style = MaterialTheme.typography.bodySmall)
            }
            BoxWithConstraints(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(LocalCanvasTone.current.color)
                    .padding(ScanSpacing.page),
                contentAlignment = Alignment.Center
            ) {
                val preview = renderedBitmap
                val fitWidth = minOf(maxWidth, maxHeight * aspect)
                val fitHeight = if (aspect > 0f) fitWidth / aspect else 0.dp
                if (preview != null && fitWidth > 0.dp && fitHeight > 0.dp) {
                    Box(Modifier.size(fitWidth, fitHeight)) {
                        Image(
                            bitmap = preview.asImageBitmap(),
                            contentDescription = stringResource(R.string.preview),
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit
                        )
                        Canvas(
                            Modifier
                                .fillMaxSize()
                                .testTag("region-canvas")
                                .pointerInput(restoration.id) {
                                    detectTapGestures { pos ->
                                        val nx = (pos.x / size.width).coerceIn(0f, 1f)
                                        val ny = (pos.y / size.height).coerceIn(0f, 1f)
                                        val hit = latestRegions.indexOfLast { it.contains(nx, ny) }
                                        selectedIndex = hit
                                    }
                                }
                                .pointerInput(restoration.id) {
                                    var dragTarget = -1
                                    var dragCorner = -1
                                    var pushedUndo = false
                                    detectDragGestures(
                                        onDragStart = { pos ->
                                            dragTarget = -1
                                            dragCorner = -1
                                            pushedUndo = false
                                            val current = latestRegions
                                            val handleRadius = 36.dp.toPx()
                                            val active = latestSelected
                                            if (active in current.indices) {
                                                val corners = current[active].corners()
                                                var bestCorner = -1
                                                var bestDist = Double.MAX_VALUE
                                                corners.forEachIndexed { idx, (cx, cy) ->
                                                    val d = hypot(
                                                        (pos.x - cx * size.width).toDouble(),
                                                        (pos.y - cy * size.height).toDouble()
                                                    )
                                                    if (d <= handleRadius && d < bestDist) {
                                                        bestDist = d
                                                        bestCorner = idx
                                                    }
                                                }
                                                if (bestCorner >= 0) {
                                                    dragTarget = active
                                                    dragCorner = bestCorner
                                                    return@detectDragGestures
                                                }
                                            }
                                            val nx = (pos.x / size.width).coerceIn(0f, 1f)
                                            val ny = (pos.y / size.height).coerceIn(0f, 1f)
                                            val hit = if (active in current.indices && current[active].contains(nx, ny)) {
                                                active
                                            } else {
                                                current.indexOfLast { it.contains(nx, ny) }
                                            }
                                            if (hit >= 0) {
                                                selectedIndex = hit
                                                dragTarget = hit
                                                dragCorner = -1
                                            }
                                        },
                                        onDragEnd = {
                                            dragTarget = -1
                                            dragCorner = -1
                                            pushedUndo = false
                                        },
                                        onDragCancel = {
                                            dragTarget = -1
                                            dragCorner = -1
                                            pushedUndo = false
                                        }
                                    ) { change, delta ->
                                        val current = latestRegions
                                        if (dragTarget !in current.indices) return@detectDragGestures
                                        change.consume()
                                        if (!pushedUndo) {
                                            pushUndo(current)
                                            pushedUndo = true
                                        }
                                        val rect = current[dragTarget]
                                        val updated = if (dragCorner >= 0) {
                                            val cornerPos = rect.corners()[dragCorner]
                                            val nextX = (cornerPos.first + delta.x / size.width).coerceIn(0f, 1f)
                                            val nextY = (cornerPos.second + delta.y / size.height).coerceIn(0f, 1f)
                                            rect.resizeCorner(dragCorner, nextX, nextY)
                                        } else {
                                            rect.move(delta.x / size.width, delta.y / size.height)
                                        }
                                        if (updated != rect) {
                                            regions = current.toMutableList().apply { set(dragTarget, updated) }
                                        }
                                    }
                                }
                        ) {
                            val dashEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f)
                            regions.forEachIndexed { idx, rect ->
                                val isSelected = idx == selectedIndex
                                val topLeft = Offset(rect.left * size.width, rect.top * size.height)
                                val rectSize = Size(rect.width * size.width, rect.height * size.height)
                                drawRect(
                                    color = primaryColor.copy(alpha = if (isSelected) 0.22f else 0.12f),
                                    topLeft = topLeft,
                                    size = rectSize
                                )
                                drawRect(
                                    color = primaryColor,
                                    topLeft = topLeft,
                                    size = rectSize,
                                    style = Stroke(
                                        width = if (isSelected) 2.5.dp.toPx() else 2.dp.toPx(),
                                        pathEffect = if (isSelected) null else dashEffect
                                    )
                                )
                                if (isSelected) {
                                    val handleRadius = 7.dp.toPx()
                                    val borderWidth = 2.dp.toPx()
                                    rect.corners().forEach { (cx, cy) ->
                                        val center = Offset(cx * size.width, cy * size.height)
                                        drawCircle(onPrimaryColor, handleRadius, center)
                                        drawCircle(primaryColor, handleRadius, center, style = Stroke(borderWidth))
                                    }
                                }
                            }
                        }
                    }
                } else if (renderFailed) {
                    Surface { Text(stringResource(R.string.preview_failed), Modifier.padding(ScanSpacing.small)) }
                } else {
                    CircularProgressIndicator()
                }
                if (rendering && preview != null) {
                    CircularProgressIndicator(
                        Modifier.align(Alignment.TopEnd).size(24.dp),
                        strokeWidth = 2.dp
                    )
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ScanSpacing.page, vertical = ScanSpacing.small),
                verticalArrangement = Arrangement.spacedBy(ScanSpacing.small)
            ) {
                Text(
                    text = if (regions.isEmpty()) {
                        stringResource(R.string.region_restore_empty_hint)
                    } else {
                        stringResource(R.string.region_restore_count, regions.size)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("region-count")
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small)
                ) {
                    ScanTool(
                        icon = ScanIcon.ADD,
                        label = stringResource(R.string.region_restore_add),
                        onClick = ::addRegion,
                        modifier = Modifier.weight(1f).testTag("region-add")
                    )
                    ScanTool(
                        icon = ScanIcon.DELETE,
                        label = stringResource(R.string.delete),
                        onClick = ::deleteSelected,
                        modifier = Modifier.weight(1f).testTag("region-delete"),
                        enabled = selectedIndex in regions.indices
                    )
                    ScanTool(
                        icon = ScanIcon.UNDO,
                        label = stringResource(R.string.action_undo),
                        onClick = ::undoRegionEdit,
                        modifier = Modifier.weight(1f).testTag("region-undo"),
                        enabled = undoStack.isNotEmpty()
                    )
                }
                Button(
                    onClick = { onApply(regions) },
                    modifier = Modifier.fillMaxWidth().testTag("region-apply")
                ) {
                    Text(stringResource(R.string.editor_apply))
                }
            }
        }
    }
}
