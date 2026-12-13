package com.kitsunescan.feature.documents

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt

/** Computes the exact drawn image rectangle inside [container] under ContentScale.Fit. */
internal fun computeFitImageRect(container: Rect, imageWidth: Int, imageHeight: Int): Rect {
    if (container.isEmpty || imageWidth <= 0 || imageHeight <= 0) return Rect.Zero
    val scale = minOf(container.width / imageWidth.toFloat(), container.height / imageHeight.toFloat())
    val width = imageWidth * scale
    val height = imageHeight * scale
    val left = container.left + (container.width - width) / 2f
    val top = container.top + (container.height - height) / 2f
    return Rect(left, top, left + width, top + height)
}

internal fun lerpRect(start: Rect, end: Rect, fraction: Float): Rect {
    val t = fraction.coerceIn(0f, 1f)
    return Rect(
        left = start.left + (end.left - start.left) * t,
        top = start.top + (end.top - start.top) * t,
        right = start.right + (end.right - start.right) * t,
        bottom = start.bottom + (end.bottom - start.bottom) * t
    )
}

internal data class ThumbnailAnchor(
    val pageId: String,
    val revisionId: String?,
    val bitmap: Bitmap?,
    val containerRect: Rect,
    val imageRect: Rect,
    val visible: Boolean
) {
    fun targetRectForAspect(imageWidth: Int, imageHeight: Int): Rect =
        if (imageWidth > 0 && imageHeight > 0 && !containerRect.isEmpty) {
            computeFitImageRect(containerRect, imageWidth, imageHeight)
        } else {
            imageRect
        }
}

/**
 * Tracks currently visible S04 thumbnail bounds in root coordinates.
 * Entries are removed when items leave composition so off-screen pages degrade to standard navigation.
 */
@Stable
internal class ThumbnailBoundsRegistry {
    private val anchors = LinkedHashMap<String, ThumbnailAnchor>()

    fun update(anchor: ThumbnailAnchor) {
        if (anchor.visible && !anchor.containerRect.isEmpty) {
            anchors[anchor.pageId] = anchor
        } else {
            anchors.remove(anchor.pageId)
        }
    }

    fun remove(pageId: String) {
        anchors.remove(pageId)
    }

    fun retainOnly(visiblePageIds: Set<String>) {
        anchors.keys.retainAll(visiblePageIds)
    }

    fun get(pageId: String): ThumbnailAnchor? =
        anchors[pageId]?.takeIf { it.visible && !it.containerRect.isEmpty }

    fun clear() {
        anchors.clear()
    }
}

internal enum class SharedImageDirection { OPEN, CLOSE }

internal data class SharedImageFlight(
    val pageId: String,
    val direction: SharedImageDirection,
    val bitmap: Bitmap,
    val sourceRect: Rect,
    val targetRect: Rect?
)

@Stable
internal class SharedImageTransitionController {
    var activeFlight by mutableStateOf<SharedImageFlight?>(null)
        private set

    var lastEditorPageId by mutableStateOf<String?>(null)
        private set

    var lastEditorImageRect by mutableStateOf<Rect?>(null)
        private set

    var lastEditorZoomed by mutableStateOf(false)
        private set

    fun beginOpen(pageId: String, bitmap: Bitmap, sourceRect: Rect) {
        if (bitmap.isRecycled || sourceRect.isEmpty) {
            clearFlight()
            return
        }
        activeFlight = SharedImageFlight(
            pageId = pageId,
            direction = SharedImageDirection.OPEN,
            bitmap = bitmap,
            sourceRect = sourceRect,
            targetRect = null
        )
    }

    fun updateOpenTarget(pageId: String, targetRect: Rect, upgradedBitmap: Bitmap? = null) {
        val current = activeFlight ?: return
        if (current.direction != SharedImageDirection.OPEN || current.pageId != pageId || targetRect.isEmpty) return
        val nextBitmap = upgradedBitmap?.takeUnless { it.isRecycled } ?: current.bitmap
        if (current.targetRect != targetRect || current.bitmap !== nextBitmap) {
            activeFlight = current.copy(targetRect = targetRect, bitmap = nextBitmap)
        }
    }

    fun recordEditorCanvas(pageId: String, imageRect: Rect, zoomed: Boolean) {
        if (!imageRect.isEmpty) {
            lastEditorPageId = pageId
            lastEditorImageRect = imageRect
            lastEditorZoomed = zoomed
        }
    }

    fun beginClose(pageId: String, bitmap: Bitmap, sourceRect: Rect, targetRect: Rect) {
        if (bitmap.isRecycled || sourceRect.isEmpty || targetRect.isEmpty) {
            clearFlight()
            return
        }
        activeFlight = SharedImageFlight(
            pageId = pageId,
            direction = SharedImageDirection.CLOSE,
            bitmap = bitmap,
            sourceRect = sourceRect,
            targetRect = targetRect
        )
    }

    fun isHidingPage(pageId: String, transitionKind: PageTransitionKind, progress: Float): Boolean {
        val flight = activeFlight ?: return false
        val isSharedKind = transitionKind == PageTransitionKind.SHARED_IMAGE_OPEN ||
            transitionKind == PageTransitionKind.SHARED_IMAGE_CLOSE
        return isSharedKind && progress < 1f && flight.pageId == pageId
    }

    fun clearFlight() {
        activeFlight = null
    }

    fun clearAll() {
        activeFlight = null
        lastEditorPageId = null
        lastEditorImageRect = null
        lastEditorZoomed = false
    }
}

internal val LocalThumbnailBoundsRegistry = staticCompositionLocalOf<ThumbnailBoundsRegistry?> { null }
internal val LocalSharedImageTransition = staticCompositionLocalOf<SharedImageTransitionController?> { null }
internal val LocalActiveTransitionState = compositionLocalOf<Pair<PageTransitionKind, Float>> {
    PageTransitionKind.NONE to 1f
}

@Composable
internal fun SharedImageOverlay(
    controller: SharedImageTransitionController,
    kind: PageTransitionKind,
    progress: Float,
    modifier: Modifier = Modifier
) {
    val flight = controller.activeFlight ?: return
    val active = (kind == PageTransitionKind.SHARED_IMAGE_OPEN || kind == PageTransitionKind.SHARED_IMAGE_CLOSE) &&
        progress < 1f
    if (!active || flight.bitmap.isRecycled) return

    val image = remember(flight.bitmap) { flight.bitmap.asImageBitmap() }
    Canvas(
        modifier
            .fillMaxSize()
            .zIndex(2f)
            .testTag("shared-image-overlay")
    ) {
        val target = flight.targetRect ?: run {
            // Bounded fallback target before editor viewport finishes its first measure pass.
            val margin = 24f
            val fallbackContainer = Rect(
                left = margin,
                top = size.height * 0.12f,
                right = (size.width - margin).coerceAtLeast(margin + 1f),
                bottom = (size.height * 0.78f).coerceAtLeast(size.height * 0.12f + 1f)
            )
            computeFitImageRect(fallbackContainer, flight.bitmap.width, flight.bitmap.height)
        }
        val currentRect = lerpRect(flight.sourceRect, target, progress)
        if (!currentRect.isEmpty) {
            drawImage(
                image = image,
                dstOffset = IntOffset(currentRect.left.roundToInt(), currentRect.top.roundToInt()),
                dstSize = IntSize(
                    currentRect.width.roundToInt().coerceAtLeast(1),
                    currentRect.height.roundToInt().coerceAtLeast(1)
                ),
                alpha = 1f
            )
        }
    }
}
