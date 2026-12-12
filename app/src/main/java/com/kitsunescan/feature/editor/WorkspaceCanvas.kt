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
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.data.GeometryRow
import com.kitsunescan.core.designsystem.LocalCanvasTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlin.math.roundToInt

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

    fun display(anchor: CanvasAnchor): CanvasDisplay {
        if (anchor.scale <= fitScale || fitScale <= 0f) return fit
        val scale = anchor.scale.coerceAtMost(fitScale * maxZoom)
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
        val scale = (before.image.width / pixels.width * zoom).coerceIn(fitScale, fitScale * maxZoom)
        if (scale <= fitScale) return CanvasAnchor()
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

private data class WorkspaceDetail(val revision: String? = null, val bitmap: Bitmap? = null, val failed: Boolean = false)

@Composable
internal fun WorkspaceCanvas(
    revision: String,
    pixels: IntSize,
    anchor: MutableState<CanvasAnchor>,
    preview: Bitmap?,
    busy: Boolean,
    transient: Boolean,
    cropReturn: CropReturn?,
    onCropReturnConsumed: (CropReturn) -> Unit,
    preparingCrop: Boolean,
    modifier: Modifier = Modifier,
    render: suspend () -> Bitmap
) {
    val tone = LocalCanvasTone.current.color
    val margin = with(LocalDensity.current) { 8.dp.toPx() }
    val description = stringResource(R.string.preview)
    val newestRender by rememberUpdatedState(render)
    val visit = LocalWorkspaceVisit.current
    val cropReturnMotion = remember(visit, revision) { cropReturn?.takeIf { it.revision == revision } }
    var origin by remember { mutableStateOf<Offset?>(null) }
    LaunchedEffect(cropReturnMotion) {
        if (cropReturnMotion != null) {
            anchor.value = cropReturnMotion.anchor
            onCropReturnConsumed(cropReturnMotion)
        }
    }
    val interactive by rememberUpdatedState(visit.interactive && !preparingCrop)
    BoxWithConstraints(
        modifier.clipToBounds().background(tone).testTag("editor-canvas"),
        contentAlignment = Alignment.Center
    ) {
        val available = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val layout = remember(available, pixels, margin) {
            WorkspaceCanvasLayout(available, Size(pixels.width.toFloat(), pixels.height.toFloat()), margin)
        }
        val latestLayout by rememberUpdatedState(layout)
        val display = layout.display(anchor.value)
        val handoff = if (visit.fromMode == WorkspaceVisualMode.CROP)
            cropReturnMotion?.from ?: visit.source?.selection else null
        val from = origin?.let { root -> handoff?.translate(-root) }
            ?.let { CanvasDisplay.fit(it, pixels.width.toFloat(), pixels.height.toFloat()).image }
        val drawn = if (from != null && !visit.interactive)
            rectBetween(from, display.image, visit.progress.value) else display.image
        val enlarged = display.image.width / pixels.width > layout.fitScale
        val nativeRequested = enlarged && preview != null && !transient && !busy
        // Keep a matching native layer during loading/committing and prefer the current fast preview while dragging.
        val detail by produceState(WorkspaceDetail(), revision, enlarged, nativeRequested) {
            if (!enlarged || this.value.revision != revision) this.value = WorkspaceDetail()
            if (nativeRequested && this.value.bitmap == null) {
                try {
                    val bitmap = newestRender()
                    if (currentCoroutineContext().isActive) this.value = WorkspaceDetail(revision, bitmap)
                    else bitmap.recycle()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    this.value = WorkspaceDetail(revision, failed = true)
                }
            }
        }
        val native = detail.bitmap.takeIf { detail.revision == revision && enlarged && !transient }
        val bitmap = native ?: preview
        val image = remember(bitmap) { bitmap?.asImageBitmap() }
        Canvas(
            Modifier.fillMaxSize()
                .onGloballyPositioned { origin = it.positionInRoot() }
                .semantics { contentDescription = description }
                .testTag(when {
                    native != null -> "editor-native-${native.width}x${native.height}"
                    image != null -> "editor-preview"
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
                        anchor.value = if (anchor.value.scale > current.fitScale) CanvasAnchor()
                        else CanvasAnchor(scale = current.fitScale * 2.5f)
                    })
                }
        ) {
            val bounds = drawn
            if (image != null && !bounds.isEmpty) {
                drawImage(
                    image,
                    dstOffset = IntOffset(bounds.left.roundToInt(), bounds.top.roundToInt()),
                    dstSize = IntSize(bounds.width.roundToInt().coerceAtLeast(1), bounds.height.roundToInt().coerceAtLeast(1)),
                    filterQuality = FilterQuality.Medium
                )
                val root = origin
                if (root != null && bitmap != null) {
                    val actual = Rect(
                        Offset(bounds.left.roundToInt().toFloat(), bounds.top.roundToInt().toFloat()),
                        Size(bounds.width.roundToInt().coerceAtLeast(1).toFloat(),
                            bounds.height.roundToInt().coerceAtLeast(1).toFloat())
                    )
                    visit.targetImage = display.image.translate(root)
                    visit.record(WorkspaceFrame(actual.translate(root), Rect(root, size), anchor.value) { rect, alpha ->
                        drawBrushPage(bitmap, rect, rect, alpha = alpha)
                    })
                }
            }
        }
        if (busy || preparingCrop) CircularProgressIndicator()
        else if (image == null) Surface { Text(stringResource(R.string.preview_failed), Modifier.padding(8.dp)) }
        if (preparingCrop || nativeRequested && native == null) {
            Surface(Modifier.align(Alignment.BottomCenter).padding(8.dp), shape = MaterialTheme.shapes.small) {
                Text(
                    stringResource(when {
                        preparingCrop -> R.string.editor_geometry_preview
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
