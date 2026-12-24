package com.kitsunescan.feature.documents

import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toOffset
import androidx.compose.ui.zIndex
import com.kitsunescan.R
import com.kitsunescan.feature.editor.thumbnailMotion
import com.kitsunescan.core.data.*
import com.kitsunescan.core.designsystem.ScanIcon
import com.kitsunescan.core.designsystem.ScanSpacing
import com.kitsunescan.feature.editor.PageThumbnailRaster
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow

// Optional instrumentation hooks. Normal use installs neither a layout probe nor a flow wrapper.
internal object DetailGridTestHooks {
    @Volatile var onLayout: ((String, LazyGridState, String) -> Unit)? = null
    @Volatile var onThumbnailDrawn: ((String, String) -> Unit)? = null
    @Volatile var pageFlow: ((String, Flow<List<PageRow>>) -> Flow<List<PageRow>>)? = null
}

// The saved viewport contains no page assets or page list.
internal data class DetailGridViewport(
    val documentId: String,
    val anchorId: String?,
    val anchorIndex: Int,
    val offset: Int,
    val columns: Int,
    val firstVisibleSlot: Int,
    val lastVisibleSlot: Int,
    val layoutKey: String,
    val targetPageId: String
) : java.io.Serializable {
    fun initialPosition(pageIds: List<String>, currentLayoutKey: String): Pair<Int, Int> {
        if (pageIds.isEmpty()) return 0 to 0
        val matchedAnchor = anchorId?.let { pageIds.indexOf(it) }?.takeIf { it >= 0 }
        val anchor = matchedAnchor ?: anchorIndex.coerceIn(0, pageIds.lastIndex)
        val target = pageIds.indexOf(targetPageId)
        val sameLayout = layoutKey == currentLayoutKey
        val rowStart = anchor - anchor % columns
        val targetSlot = target - rowStart
        if (target >= 0 && (matchedAnchor == null || !sameLayout ||
                targetSlot !in firstVisibleSlot..lastVisibleSlot)) {
            return target to 0
        }
        return anchor to if (sameLayout && matchedAnchor != null) offset else 0
    }

    companion object {
        fun capture(
            documentId: String, grid: LazyGridState?, pageIds: List<String>, layoutKey: String, pageId: String
        ): DetailGridViewport {
            val layout = grid?.layoutInfo
            val measured = layout?.visibleItemsInfo.orEmpty().filter { it.row >= 0 && it.column >= 0 }
            // A drag preview or stale measured order must not become a committed anchor.
            val matchesOrder = layout != null && layout.totalItemsCount == pageIds.size &&
                measured.isNotEmpty() && measured.all { pageIds.getOrNull(it.index) == it.key }
            val visible = if (matchesOrder && layout != null) measured.filter {
                it.offset.y < layout.viewportEndOffset &&
                    it.offset.y + it.size.height > layout.viewportStartOffset
            } else emptyList()
            val index = grid?.firstVisibleItemIndex ?: 0
            // The first scroll row can own trailing spacing even when its card
            // body no longer intersects the viewport. Keep the two notions separate.
            val anchorId = pageIds.getOrNull(index)?.takeIf { matchesOrder }
            val columns = (layout?.maxSpan ?: 1).coerceAtLeast(1)
            val rowStart = index - index % columns
            return DetailGridViewport(
                documentId, anchorId, index, grid?.firstVisibleItemScrollOffset ?: 0,
                columns, (visible.minOfOrNull { it.index } ?: index) - rowStart,
                (visible.maxOfOrNull { it.index } ?: (index - 1)) - rowStart, layoutKey, pageId
            )
        }
    }
}

private class PageDrag(
    val id: String, val start: Int, val origin: Offset, val down: Offset, val centerOffset: Offset
) {
    var pointer by mutableStateOf(down)
    var target by mutableIntStateOf(start)
    var moving by mutableStateOf(false)
    val topLeft get() = origin + (pointer - down)

    fun preview(pages: List<PageRow>) = if (start == target) pages else
        pages.toMutableList().apply { add(target, removeAt(start)) }
}

// Slot indices stay in document order even while the pages occupying those slots change.
private fun LazyGridState.updateTarget(drag: PageDrag) {
    val center = drag.topLeft + drag.centerOffset
    val nearest = layoutInfo.visibleItemsInfo.minByOrNull {
        val itemCenter = it.offset.toOffset() + Offset(it.size.width / 2f, it.size.height / 2f)
        (itemCenter - center).getDistanceSquared()
    } ?: return
    if (nearest.index == drag.target) return
    // Moving the first visible key must not pull the viewport along with it.
    requestScrollToItem(firstVisibleItemIndex, firstVisibleItemScrollOffset)
    drag.target = nearest.index
}

// Until the timeout the grid owns vertical scrolling and the card owns taps.
// After it, consume even an unmoved release so it cannot toggle selection a second time.
private suspend fun AwaitPointerEventScope.heldStill(down: PointerInputChange): Boolean =
    withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        var waiting = true
        while (waiting) {
            val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull()
            waiting = change != null && change.id == down.id && change.pressed && !change.isConsumed &&
                (change.position - down.position).getDistance() <= viewConfiguration.touchSlop
        }
        false
    } ?: true

@Composable
internal fun ColumnScope.PageList(
    data: ScanData, document: DocumentRow, pages: List<PageRow>, info: List<RenderSnapshot?>,
    blocked: Boolean, selecting: Boolean, active: Set<String>, vm: DocumentsViewModel,
    grid: LazyGridState, toggle: (String) -> Unit, edit: (String, PageThumbnailRaster?) -> Unit
) {
    val haptics = LocalHapticFeedback.current
    val ids = remember(pages) { pages.map { it.id } }
    val restored = remember(info) {
        info.filterNotNull().filter { it.restoration?.actualBackend?.let { name -> name != "MOCK" } == true }
            .mapTo(mutableSetOf()) { it.page.id }
    }
    val selectOnHold by rememberUpdatedState<(String) -> Unit> { if (!selecting) toggle(it) }
    var drag by remember(document.id, ids) { mutableStateOf<PageDrag?>(null) }
    // Keep the final layout until Room publishes its new order, or the operation fails.
    var pending by remember(document.id, ids) { mutableStateOf<List<PageRow>?>(null) }
    var rollbackViewport by remember(document.id, ids) { mutableStateOf<Pair<Int, Int>?>(null) }
    fun preserveViewportOnRollback() {
        rollbackViewport = grid.firstVisibleItemIndex to grid.firstVisibleItemScrollOffset
    }
    val held = drag
    val displayed = pending ?: remember(pages, held, held?.target) {
        held?.preview(pages) ?: pages
    }

    // A scroll request made in the gesture callback can be consumed by a final measure
    // of the preview. Apply it with the restored order, before the grid measures it.
    rollbackViewport?.let { (index, offset) ->
        SideEffect {
            grid.requestScrollToItem(index, offset)
            rollbackViewport = null
        }
    }

    LaunchedEffect(held, held?.moving) {
        if (held == null || !held.moving) return@LaunchedEffect
        while (true) {
            delay(16)
            val layout = grid.layoutInfo
            val band = (layout.viewportEndOffset - layout.viewportStartOffset) * .12f
            val y = held.pointer.y
            val edge = when {
                y < layout.viewportStartOffset + band -> y - layout.viewportStartOffset - band
                y > layout.viewportEndOffset - band -> y - layout.viewportEndOffset + band
                else -> 0f
            }
            if (edge != 0f && grid.scrollBy(edge.coerceIn(-band, band) * .16f) != 0f)
                grid.updateTarget(held)
        }
    }

    val probe = DetailGridTestHooks.onLayout?.let { observe ->
        Modifier.layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            Snapshot.withoutReadObservation { observe(document.id, grid, "measure") }
            layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
        }.drawWithContent {
            Snapshot.withoutReadObservation { observe(document.id, grid, "draw") }
            drawContent()
        }
    } ?: Modifier

    LazyVerticalGrid(
        columns = GridCells.Adaptive(144.dp), state = grid,
        contentPadding = PaddingValues(bottom = ScanSpacing.grid),
        horizontalArrangement = Arrangement.spacedBy(ScanSpacing.grid),
        verticalArrangement = Arrangement.spacedBy(ScanSpacing.grid),
        modifier = Modifier.weight(1f).testTag("pages-grid").then(probe).pointerInput(document.id, ids, blocked) {
            if (blocked) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown(pass = PointerEventPass.Initial)
                if (pending != null || grid.isScrollInProgress) return@awaitEachGesture
                val item = grid.layoutInfo.visibleItemsInfo.firstOrNull {
                    val local = down.position - it.offset.toOffset()
                    local.x >= 0 && local.x < it.size.width && local.y >= 0 && local.y < it.size.height
                } ?: return@awaitEachGesture
                if (!heldStill(down)) return@awaitEachGesture
                val id = item.key as String
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                selectOnHold(id)
                val current = PageDrag(id, item.index, item.offset.toOffset(), down.position,
                    Offset(item.size.width / 2f, item.size.height / 2f))
                if (pages.size > 1) drag = current
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.singleOrNull()
                        if (change == null || change.id != down.id || change.isConsumed) {
                            event.changes.forEach { it.consume() }
                            break
                        }
                        change.consume()
                        if (!change.pressed) {
                            if (current.moving && current.target != current.start) {
                                pending = current.preview(pages)
                                vm.reorder(document.id, id, ids[current.target], ids) {
                                    preserveViewportOnRollback()
                                    pending = null
                                }
                            }
                            break
                        }
                        if (pages.size < 2) continue
                        if (!current.moving && (change.position - down.position).getDistance() <= viewConfiguration.touchSlop)
                            continue
                        current.moving = true
                        current.pointer = change.position
                        grid.updateTarget(current)
                    }
                } finally {
                    if (pending == null && current.target != current.start) preserveViewportOnRollback()
                    drag = null
                }
            }
        }
    ) {
        itemsIndexed(displayed, key = { _, page -> page.id }) { index, page ->
            val lifted = held?.takeIf { it.id == page.id }
            val position = if (lifted == null) {
                Modifier.animateItem(fadeInSpec = null, placementSpec = tween(180), fadeOutSpec = null)
            } else Modifier.zIndex(1f).graphicsLayer {
                val slot = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.key == page.id }
                val delta = lifted.topLeft - (slot?.offset?.toOffset() ?: lifted.origin)
                translationX = delta.x
                translationY = delta.y
                scaleX = 1.04f
                scaleY = 1.04f
            }
            val thumbnail = rememberPageThumbnail(data, page)
            val checked = page.id in active
            val up = stringResource(R.string.action_move_up)
            val down = stringResource(R.string.action_move_down)
            val number = stringResource(R.string.page_number, index + 1)
            Card(
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(
                        alpha = if (checked || lifted != null) 1f else LocalCardOpacity.current
                    ),
                    contentColor = MaterialTheme.colorScheme.onSurface
                ),
                border = if (checked) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                elevation = CardDefaults.cardElevation(defaultElevation = if (lifted == null) 0.dp else 8.dp),
                modifier = position.fillMaxWidth().height(160.dp).testTag("page-" + page.id)
                    .frostedDocument(enabled = !checked && lifted == null)
                    .semantics {
                        if (selecting) selected = checked
                        if (!blocked) {
                            if (!selecting) onLongClick { selectOnHold(page.id); true }
                            customActions = buildList {
                                if (index > 0) add(CustomAccessibilityAction(up) { vm.move(document.id, page.id, -1); true })
                                if (index < pages.lastIndex) add(CustomAccessibilityAction(down) { vm.move(document.id, page.id, 1); true })
                            }
                        }
                    }
                    .clickable(enabled = !blocked) {
                        if (selecting) toggle(page.id)
                        else edit(page.id, thumbnail.raster?.takeIf { it.drawn && it.page.documentId == document.id })
                    }
            ) {
                Box(Modifier.fillMaxSize()) {
                    val thumbnailProbe = DetailGridTestHooks.onThumbnailDrawn?.let { observe ->
                        Modifier.drawWithContent {
                            drawContent()
                            thumbnail.raster?.takeIf { it.drawn }?.let {
                                observe(page.id, it.head.revisionId)
                            }
                        }
                    } ?: Modifier
                    // The card supplies the matte. A second opaque fill would hide the artwork.
                    PageThumbnail(thumbnail, Modifier.fillMaxSize().thumbnailMotion(page.id).then(thumbnailProbe),
                        background = Color.Transparent)
                    val badge = Modifier.padding(ScanSpacing.small)
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = .9f), CircleShape)
                    Box(Modifier.align(Alignment.BottomStart).then(badge).defaultMinSize(24.dp, 24.dp),
                        contentAlignment = Alignment.Center) {
                        Text((index + 1).toString(), style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface, maxLines = 1,
                            modifier = Modifier.padding(horizontal = 6.dp).clearAndSetSemantics { contentDescription = number })
                    }
                    if (page.id in restored) {
                        Icon(painterResource(ScanIcon.AI.drawable), stringResource(R.string.restored_page),
                            Modifier.align(Alignment.BottomEnd).then(badge).size(24.dp).padding(3.dp),
                            tint = MaterialTheme.colorScheme.primary)
                    }
                    if (selecting) {
                        Checkbox(checked, onCheckedChange = null, enabled = !blocked,
                            modifier = Modifier.align(Alignment.TopEnd).padding(ScanSpacing.small).size(24.dp))
                    }
                }
            }
        }
    }
}
