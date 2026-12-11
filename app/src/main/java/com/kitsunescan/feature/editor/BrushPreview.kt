package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import android.graphics.Rect as PixelRect
import androidx.compose.runtime.*
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.engine.renderer.Adjustment
import com.kitsunescan.engine.renderer.BrushStroke
import com.kitsunescan.engine.renderer.BrushStrokes
import com.kitsunescan.engine.renderer.PageRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

internal class BrushImages(val preview: PageRenderer.BrushPreview, val original: Bitmap, val result: Bitmap)

private suspend fun loadBrushImages(vm: EditorViewModel, snapshot: RenderSnapshot, maxEdge: Int?): BrushImages {
    val preview = vm.prepareBrushPreview(snapshot, maxEdge)
    var original: Bitmap? = null
    try {
        original = vm.renderBrushOriginal(snapshot, maxEdge)
        val base = preview.base
        val result = if (preview.adjustment == Adjustment()) base else
            vm.renderBrushPatch(preview, emptyList(), PixelRect(0, 0, base.width, base.height))
        return BrushImages(preview, original, result)
    } catch (failure: Throwable) {
        preview.base.recycle()
        original?.recycle()
        throw failure
    }
}

internal data class BrushPatch(val area: PixelRect, val bitmap: Bitmap)
internal data class BrushFrame(val added: List<BrushStroke>, val active: BrushStroke?) {
    val strokes get() = added + listOfNotNull(active)
}

private const val TILE = 128

private fun tileKeys(bounds: PixelRect, width: Int, height: Int): List<Pair<Int, Int>> {
    if (!bounds.intersect(0, 0, width, height)) return emptyList()
    return buildList {
        for (y in bounds.top / TILE..(bounds.bottom - 1) / TILE) {
            for (x in bounds.left / TILE..(bounds.right - 1) / TILE) add(x to y)
        }
    }
}

private fun changedStrokes(previous: BrushFrame, next: BrushFrame): List<BrushStroke> {
    val old = previous.active
    val current = next.active
    if (old != null && current != null && previous.isEarlierPointOn(next)) {
        val updates = current.paths.mapIndexedNotNull { i, path ->
            val oldSize = old.paths.getOrNull(i)?.size ?: 0
            if (oldSize == path.size) null else path.drop((oldSize - 1).coerceAtLeast(0))
        }
        return updates.flatMap { path ->
            if (path.size < 2) listOf(current.copy(paths = listOf(path)))
            else path.zipWithNext { a, b -> current.copy(paths = listOf(listOf(a, b))) }
        }
    }
    val before = previous.strokes
    val after = next.strokes
    val common = before.zip(after).takeWhile { (a, b) -> a == b }.size
    return before.drop(common) + after.drop(common)
}


internal data class BrushPreviewFrame(
    val images: BrushImages,
    val frame: BrushFrame = BrushFrame(emptyList(), null),
    val patches: Map<Pair<Int, Int>, BrushPatch> = emptyMap()
)

internal data class BrushPreviewState(val displayed: BrushPreviewFrame? = null, val failed: Boolean = false) {
    fun publish(
        rendered: BrushPreviewFrame,
        latest: BrushFrame,
        preferred: BrushImages?,
        updating: BrushImages?
    ): BrushPreviewState {
        // A worker updating the visible resolution loses ownership when the resolution changes.
        if (updating != null && displayed?.images !== updating) return this
        if (updating == null && rendered.images !== preferred) return this
        if (rendered.frame.strokes != latest.strokes) {
            // During one continuous stroke, allow completed tiles to follow the finger.
            // Undo, cancellation and resolution switches require an exact match.
            if (updating == null || !rendered.frame.isEarlierPointOn(latest)) return this
        }
        return copy(displayed = rendered, failed = false)
    }
}

/** Only a frame applied by the current screen can authorize a write. */
internal class BrushPresentation(
    val sessionKey: Any,
    private val preview: State<BrushPreviewState>,
    private val active: State<BrushStroke?>
) {
    var displayed by mutableStateOf<BrushPreviewFrame?>(null)

    fun showsCompletedStrokes(added: List<BrushStroke>): Boolean {
        val frame = displayed?.frame ?: return false
        return !preview.value.failed && active.value == null && frame.active == null && frame.added == added
    }
}

private fun BrushFrame.isEarlierPointOn(latest: BrushFrame): Boolean {
    val previous = active ?: return false
    val current = latest.active ?: return false
    return added == latest.added && previous.tool == current.tool && previous.width == current.width &&
        previous.clip == current.clip && previous.paths.size <= current.paths.size &&
        previous.paths.withIndex().all { (index, path) ->
            path.size <= current.paths[index].size && path == current.paths[index].take(path.size)
        }
}

internal suspend fun renderBrushFrame(
    previous: BrushPreviewFrame,
    frame: BrushFrame,
    renderPatch: suspend (PageRenderer.BrushPreview, List<BrushStroke>, PixelRect) -> Bitmap
): BrushPreviewFrame = withContext(Dispatchers.Default) {
    val prepared = previous.images.preview
    val width = prepared.base.width
    val height = prepared.base.height
    fun bounds(stroke: BrushStroke) = BrushStrokes.bounds(stroke, width, height).apply { inset(-1, -1) }
    val dirty = changedStrokes(previous.frame, frame).flatMap { tileKeys(bounds(it), width, height) }.toSet()
    if (dirty.isEmpty()) return@withContext previous.copy(frame = frame)
    val strokes = frame.strokes
    val strokeBounds = strokes.map(::bounds)
    val patches = previous.patches.toMutableMap()
    for ((x, y) in dirty) {
        ensureActive()
        val area = PixelRect(x * TILE, y * TILE, minOf(width, (x + 1) * TILE), minOf(height, (y + 1) * TILE))
        if (strokeBounds.any { PixelRect.intersects(it, area) }) {
            patches[x to y] = BrushPatch(area, renderPatch(prepared, strokes, area))
        } else {
            patches.remove(x to y)
        }
    }
    previous.copy(frame = frame, patches = patches)
}

@Composable
internal fun rememberBrushPreview(
    session: BrushSession,
    vm: EditorViewModel,
    active: State<BrushStroke?>,
    zoomed: Boolean,
    retry: Int
): State<BrushPreviewState> {
    val snapshot = session.snapshot
    val key = session.key
    val previewState = remember(key) { mutableStateOf(BrushPreviewState()) }
    var state by previewState
    var low by remember(key) { mutableStateOf<BrushImages?>(null) }
    var high by remember(key) { mutableStateOf<BrushImages?>(null) }
    val displayed = state.displayed?.images
    val wantsHigh by rememberUpdatedState(zoomed)
    val latestAdded by rememberUpdatedState(session.added)
    fun frame(): BrushFrame {
        // Observe Compose state for undo/redo, and read through to the VM on lift so
        // clearing the in-flight stroke cannot momentarily remove the committed stroke.
        val observed = latestAdded
        return BrushFrame(vm.state.value.brushSession?.takeIf { it.key === key }?.added ?: observed, active.value)
    }
    fun preferred() = if (wantsHigh) high ?: low else low
    suspend fun updateFrame(previous: BrushPreviewFrame, next: BrushFrame): BrushPreviewFrame {
        if (previous.frame != next) vm.beforePreview(EditorPreviewStage.BRUSH_PATCH)
        return renderBrushFrame(previous, next, vm::renderBrushPatch)
    }

    LaunchedEffect(key, retry) {
        if (low != null) return@LaunchedEffect
        try {
            low = loadBrushImages(vm, snapshot, 1440)
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            state = state.copy(failed = true)
        } catch (_: OutOfMemoryError) {
            state = state.copy(failed = true)
        }
    }
    LaunchedEffect(key, zoomed, low) {
        if (!zoomed || high != null) return@LaunchedEffect
        val base = low?.preview?.base ?: return@LaunchedEffect
        if (base.width == snapshot.geometry.width && base.height == snapshot.geometry.height) return@LaunchedEffect
        try {
            high = loadBrushImages(vm, snapshot, null)
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            high = null
        } catch (_: OutOfMemoryError) {
            high = null
        }
    }

    LaunchedEffect(key, zoomed, displayed) {
        // Keep HD until low has replaced it so a quick zoom-in can reuse it.
        if (!zoomed && displayed === low) high = null
    }
    fun handlePatchFailure(images: BrushImages) {
        if (images === high) {
            high = null
        } else if (state.displayed == null || state.displayed?.images === images) {
            state = state.copy(failed = true)
        }
    }

    LaunchedEffect(key, displayed, retry) {
        val images = displayed ?: return@LaunchedEffect
        var rendered = state.displayed?.takeIf { it.images === images } ?: return@LaunchedEffect
        try {
            snapshotFlow { frame() }.conflate().collect { next ->
                rendered = updateFrame(rendered, next)
                state = state.publish(rendered, frame(), preferred(), updating = images)
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            if (state.displayed?.images === images) handlePatchFailure(images)
        } catch (_: OutOfMemoryError) {
            if (state.displayed?.images === images) handlePatchFailure(images)
        }
    }

    val requested = preferred()
    LaunchedEffect(key, requested, displayed, retry) {
        val images = requested ?: return@LaunchedEffect
        if (images === displayed) return@LaunchedEffect
        var rendered = BrushPreviewFrame(images)
        try {
            snapshotFlow { frame() }.conflate().collect { next ->
                // Let the visible renderer follow the ongoing stroke. Rebuild the
                // other resolution when there is a stable set of committed strokes.
                if (next.active == null) {
                    rendered = updateFrame(rendered, next)
                    val latest = frame()
                    if (latest.active == null) state = state.publish(rendered, latest, preferred(), updating = null)
                }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            handlePatchFailure(images)
        } catch (_: OutOfMemoryError) {
            handlePatchFailure(images)
        }
    }
    return previewState
}
