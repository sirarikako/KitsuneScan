package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.data.GeometryRow
import com.kitsunescan.core.designsystem.LocalCanvasTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.lang.ref.WeakReference

internal data class CanvasAnchor(val center: Offset = Offset(.5f, .5f), val scale: Float = 0f)

internal class WorkspaceCanvasLayout(
    private val viewport: Size,
    private val pixels: Size,
    margin: Float,
    private val maxZoom: Float = 8f
) {
    private val center = Offset(viewport.width / 2f, viewport.height / 2f)
    private val fitMargin = minOf(margin, viewport.minDimension / 4f)
    private val fit = CanvasDisplay.fit(
        Rect(fitMargin, fitMargin, viewport.width - fitMargin, viewport.height - fitMargin),
        pixels.width,
        pixels.height
    )
    val fitScale = fit.image.width / pixels.width

    fun constrainCropReturn(anchor: CanvasAnchor): CanvasAnchor {
        if (anchor.scale <= 0f || fitScale <= 0f) return anchor
        val scale = anchor.scale.coerceIn(fitScale, fitScale * maxZoom)
        if (scale == fitScale) return CanvasAnchor()
        val limited = anchor.copy(scale = scale)
        return limited.copy(center = display(limited).normalized(center))
    }

    fun display(anchor: CanvasAnchor): CanvasDisplay {
        if (anchor.scale <= 0f || fitScale <= 0f) return fit
        val scale = anchor.scale
        val width = pixels.width * scale
        val height = pixels.height * scale
        val x = (width - viewport.width).coerceAtLeast(0f) / 2f
        val y = (height - viewport.height).coerceAtLeast(0f) / 2f
        val pan = Offset(((.5f - anchor.center.x) * width).coerceIn(-x, x),
            ((.5f - anchor.center.y) * height).coerceIn(-y, y))
        return CanvasDisplay(Rect(center + pan - Offset(width / 2f, height / 2f), Size(width, height)))
    }

    fun transform(anchor: CanvasAnchor, focal: Offset, pan: Offset, zoom: Float): CanvasAnchor {
        val before = display(anchor)
        val currentScale = before.image.width / pixels.width
        val scale = (currentScale * zoom).coerceIn(minOf(fitScale, currentScale), maxOf(fitScale * maxZoom, currentScale))
        if (scale == fitScale) return CanvasAnchor()
        val point = before.normalized(focal)
        val offset = center - focal - pan
        val desired = CanvasAnchor(
            point + Offset(offset.x / (scale * pixels.width), offset.y / (scale * pixels.height)),
            scale
        )
        return desired.copy(center = display(desired).normalized(center))
    }
}

private val CanvasAnchorSaver = listSaver<CanvasAnchor, Float>(
    save = { listOf(it.center.x, it.center.y, it.scale) },
    restore = { CanvasAnchor(Offset(it[0], it[1]), it[2]) }
)

@Composable
internal fun rememberWorkspaceAnchor(page: String, geometry: GeometryRow?): MutableState<CanvasAnchor> =
    rememberSaveable(page, geometry?.width, geometry?.height, geometry?.transformJson, stateSaver = CanvasAnchorSaver) {
        mutableStateOf(CanvasAnchor())
    }

internal const val CROP_PREPARATION_HINT_DELAY_MS = 200L

private data class WorkspaceDetail(val content: PreviewPixels? = null, val bitmap: Bitmap? = null, val failed: Boolean = false)

@Composable
internal fun WorkspaceCanvas(
    revision: String?,
    content: PreviewPixels?,
    pixels: IntSize,
    anchor: MutableState<CanvasAnchor>,
    preview: Bitmap?,
    busy: Boolean,
    transient: Boolean,
    cropReturn: CropReturn?,
    onCropReturnConsumed: (CropReturn) -> Unit,
    preparingCrop: Boolean,
    modifier: Modifier = Modifier,
    entryPreview: Bitmap? = null,
    showProgress: Boolean = busy,
    showEmptyFailure: Boolean = true,
    onEntryReplaced: () -> Unit = {},
    onEntryDraw: ((EditorEntryDraw) -> Unit)? = null,
    heldPageFrame: WorkspaceFrame? = null,
    pageTurnPending: Boolean = false,
    onPageTurnDraw: () -> Unit = {},
    render: suspend () -> Bitmap
) {
    val tone = LocalCanvasTone.current.color
    val margin = with(LocalDensity.current) { 8.dp.toPx() }
    val description = stringResource(R.string.preview)
    val newestRender by rememberUpdatedState(render)
    val visit = LocalWorkspaceVisit.current
    val cropReturnMotion = remember(visit, revision) { cropReturn?.takeIf { it.revision == revision } }
    var origin by remember { mutableStateOf<Offset?>(null) }
    var showCropHint by remember(preparingCrop) { mutableStateOf(false) }
    LaunchedEffect(preparingCrop) {
        if (preparingCrop) {
            delay(CROP_PREPARATION_HINT_DELAY_MS)
            showCropHint = true
        }
    }
    val interactive by rememberUpdatedState(visit.interactive && !preparingCrop && !pageTurnPending &&
        (entryPreview == null || preview != null && !busy))
    BoxWithConstraints(
        modifier.clipToBounds().background(tone).testTag("editor-canvas"),
        contentAlignment = Alignment.Center
    ) {
        val available = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val layout = remember(available, pixels, margin) {
            WorkspaceCanvasLayout(available, Size(pixels.width.toFloat(), pixels.height.toFloat()), margin)
        }
        val latestLayout by rememberUpdatedState(layout)
        // The viewport changes throughout the transition. Persist the constrained
        // scale only once the editor has its final bounds, never the crop bounds.
        val returning = cropReturn?.takeIf { it == cropReturnMotion }
        val observation = when (returning?.kind) {
            CropReturnKind.APPLY -> layout.constrainCropReturn(returning.anchor)
            CropReturnKind.CANCEL -> returning.anchor
            null -> anchor.value
        }
        if (returning != null && visit.interactive && layout.fitScale > 0f) {
            LaunchedEffect(returning) {
                anchor.value = observation
                onCropReturnConsumed(returning)
            }
        }
        val display = layout.display(observation)
        val source = visit.source
        val handoff = source?.let { outgoing ->
            cropReturnMotion?.selection(outgoing.crop)?.let {
                Rect(outgoing.display.screen(it.topLeft), outgoing.display.screen(it.bottomRight))
            }
        }
        val from = origin?.let { root -> handoff?.translate(-root) }
            ?.let { CanvasDisplay.fit(it, pixels.width.toFloat(), pixels.height.toFloat()).image }
        val drawn = if (from != null && !visit.interactive)
            rectBetween(from, display.image, visit.progress.value) else display.image
        val enlarged = observation.scale > 0f
        val nativeRequested = enlarged && preview != null && !transient && !busy && content != null
        // Keep a matching native layer during loading/committing and prefer the current fast preview while dragging.
        val detail by produceState(WorkspaceDetail(), content, enlarged, nativeRequested) {
            if (!enlarged || this.value.content != content) this.value = WorkspaceDetail()
            if (nativeRequested && this.value.bitmap == null) {
                try {
                    val bitmap = newestRender()
                    if (currentCoroutineContext().isActive) this.value = WorkspaceDetail(content, bitmap)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    this.value = WorkspaceDetail(content, failed = true)
                } catch (_: OutOfMemoryError) {
                    this.value = WorkspaceDetail(content, failed = true)
                }
            }
        }
        val native = detail.bitmap.takeIf { detail.content == content && enlarged && !transient }
        val bitmap = native ?: preview ?: entryPreview
        val temporary = bitmap != null && native == null && preview == null
        val overview = remember(preview) { preview?.let(::WeakReference) }
        Canvas(
            Modifier.fillMaxSize()
                .onGloballyPositioned { origin = it.positionInRoot() }
                .semantics { contentDescription = description }
                .testTag(when {
                    heldPageFrame != null -> "editor-page-turn-preview"
                    native != null -> "editor-native-${native.width}x${native.height}"
                    temporary -> "editor-entry-preview"
                    bitmap != null -> "editor-preview"
                    else -> "editor-preview-empty"
                })
                .pointerInput(anchor) {
                    detectTransformGestures { center, pan, zoom, _ ->
                        if (interactive) anchor.value = latestLayout.transform(anchor.value, center, pan, zoom)
                    }
                }
                .pointerInput(anchor) {
                    detectTapGestures(onDoubleTap = {
                        if (!interactive) return@detectTapGestures
                        val current = latestLayout
                        anchor.value = if (anchor.value.scale > 0f) CanvasAnchor()
                        else CanvasAnchor(scale = current.fitScale * 2.5f)
                    })
                }
        ) {
            visit.clearPaintedFrame()
            val root = origin ?: if (entryPreview != null || pageTurnPending) visit.viewport?.topLeft else null
            if (root == null) {
                // These entry pixels already have a local Fit rectangle on the first layout.
                // Root coordinates are needed for workspace recording, not to paint that rectangle.
                if (entryPreview != null && bitmap != null && !drawn.isEmpty) {
                    drawBrushPage(bitmap, drawn, drawn)
                    onEntryDraw?.invoke(EditorEntryDraw(drawn, bitmap.width, temporary))
                } else {
                    onEntryDraw?.invoke(EditorEntryDraw(null, 0, false))
                }
                visit.onCanvasDraw?.invoke()
                return@Canvas
            }
            val visible = Rect(root, size)
            if (heldPageFrame != null) {
                val destination = heldPageFrame.image.translate(visible.center - heldPageFrame.viewport.center)
                visit.present(this, heldPageFrame.reposition(destination, visible), ready = false, recordForTransition = false)
            } else if (bitmap != null && !drawn.isEmpty) {
                val frame = WorkspaceFrame(drawn.translate(root), visible, observation,
                    content = WorkspaceContent(edited = transient), detail = bitmap.width) { rect, alpha ->
                    drawBrushPage(bitmap, rect, rect, alpha = alpha)
                }
                visit.present(this, frame.copy(rasterId = System.identityHashCode(bitmap)), ready = !temporary, cropReturn = cropReturnMotion,
                    recordForTransition = !temporary)
                if (!transient && !temporary && visit.paintedIdentity == visit.identity) visit.paintedOverview = overview
                onEntryDraw?.invoke(EditorEntryDraw(visit.paintedImage, visit.paintedDetail, temporary))
                if (!temporary && entryPreview != null) onEntryReplaced()
                if (!temporary && pageTurnPending) onPageTurnDraw()
            } else if (source != null && !pageTurnPending) {
                visit.present(this, source.reposition(display.image.translate(root), visible), ready = false)
            } else {
                onEntryDraw?.invoke(EditorEntryDraw(null, 0, false))
            }
            visit.onCanvasDraw?.invoke()
        }
        if (showProgress) CircularProgressIndicator(Modifier.testTag("editor-preview-progress"))
        else if (showEmptyFailure && !busy && bitmap == null) Surface { Text(stringResource(R.string.preview_failed), Modifier.padding(8.dp)) }
        if (showCropHint || !preparingCrop && nativeRequested && native == null && !visit.prefersSourceDetail) {
            Surface(Modifier.align(Alignment.BottomCenter).padding(8.dp)
                .then(if (showCropHint) Modifier.testTag("editor-crop-preparing") else Modifier),
                shape = MaterialTheme.shapes.small) {
                Text(
                    stringResource(when {
                        showCropHint -> R.string.editor_geometry_preview
                        detail.failed -> R.string.editor_hd_unavailable
                        else -> R.string.editor_hd_loading
                    }),
                    Modifier.padding(8.dp),
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }
    }
}
