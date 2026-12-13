package com.kitsunescan.feature.documents

import android.graphics.Bitmap
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.zIndex
import com.kitsunescan.core.designsystem.ScanMotion
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val SHARED_IMAGE_LAYOUT_WAIT_MS = 350L
internal const val SHARED_IMAGE_CLOSE_LAYOUT_WAIT_MS = 220L
internal const val SHARED_IMAGE_READY_WAIT_MS = 1200L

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

internal fun aspectRatiosCompatible(w1: Int, h1: Int, w2: Int, h2: Int, tolerance: Float = 0.025f): Boolean {
    if (w1 <= 0 || h1 <= 0 || w2 <= 0 || h2 <= 0) return false
    val r1 = w1.toFloat() / h1.toFloat()
    val r2 = w2.toFloat() / h2.toFloat()
    return abs(r1 - r2) / maxOf(r1, r2) <= tolerance
}

internal data class ThumbnailAnchor(
    val pageId: String,
    val revisionId: String?,
    val bitmap: Bitmap?,
    val containerRect: Rect,
    val imageRect: Rect,
    val visible: Boolean,
    val confirmed: Boolean = false,
    val layoutEpoch: Long = 0L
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
 * Entries are tagged with [layoutEpoch] so returning from Editor re-verifies post-return geometry.
 */
@Stable
internal class ThumbnailBoundsRegistry {
    private val anchors = LinkedHashMap<String, ThumbnailAnchor>()
    var currentEpoch by mutableLongStateOf(0L)
        private set

    fun advanceEpoch(): Long {
        currentEpoch += 1L
        return currentEpoch
    }

    fun update(anchor: ThumbnailAnchor) {
        if (anchor.layoutEpoch != currentEpoch) return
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

    fun getFresh(pageId: String, minEpoch: Long): ThumbnailAnchor? =
        get(pageId)?.takeIf { it.layoutEpoch >= minEpoch }

    fun clear() {
        anchors.clear()
    }
}

internal enum class SharedImageDirection { OPEN, CLOSE }

internal enum class SharedImagePhase {
    WAITING_FOR_TARGET_LAYOUT,
    FLYING,
    WAITING_FOR_TARGET_READY,
    HANDED_OFF,
    DEGRADED;

    val isOverlayVisible: Boolean
        get() = this == WAITING_FOR_TARGET_LAYOUT ||
            this == FLYING ||
            this == WAITING_FOR_TARGET_READY
}

internal data class SharedImageFlight(
    val nonce: Long,
    val documentId: String?,
    val pageId: String,
    val editorSessionId: String?,
    val direction: SharedImageDirection,
    val sourceRevisionId: String?,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val bitmap: Bitmap,
    val sourceRect: Rect,
    val segmentStartRect: Rect,
    val targetRect: Rect?,
    val targetVersion: Int = 0,
    val progress: Animatable<Float, androidx.compose.animation.core.AnimationVector1D> = Animatable(0f),
    val duration: Int = ScanMotion.sharedImageMillis,
    val phase: SharedImagePhase = SharedImagePhase.WAITING_FOR_TARGET_LAYOUT,
    val targetBitmap: Bitmap? = null,
    val minAnchorEpoch: Long = 0L
) {
    val targetReady get() = targetRect != null && targetBitmap?.isRecycled == false
}

@Stable
internal class SharedImageTransitionController(private val motionScale: MotionDurationScale? = null) {
    private var nextNonce = 1L

    var activeFlight by mutableStateOf<SharedImageFlight?>(null)
        private set

    var lastDrawnRect: Rect? = null
        private set

    var lastEditorSessionId: String? = null
        private set
    private var lastCanvasBitmap = java.lang.ref.WeakReference<Bitmap>(null)

    fun matchesCanvas(session: String, page: String, bitmap: Bitmap) =
        session == lastEditorSessionId && page == lastEditorPageId && lastCanvasBitmap.get() === bitmap

    var lastEditorPageId by mutableStateOf<String?>(null)
        private set

    var lastEditorImageRect by mutableStateOf<Rect?>(null)
        private set

    var lastEditorZoomed by mutableStateOf(false)
        private set

    val isHandoffActive: Boolean
        get() = activeFlight?.phase?.isOverlayVisible == true

    fun beginOpen(
        pageId: String,
        bitmap: Bitmap,
        sourceRect: Rect,
        documentId: String? = null,
        editorSessionId: String? = null,
        sourceRevisionId: String? = null
    ) {
        if (motionScale?.scaleFactor == 0f || sourceRevisionId == null || documentId == null || editorSessionId == null || bitmap.isRecycled || sourceRect.isEmpty) {
            clearFlight()
            return
        }
        lastDrawnRect = sourceRect
        activeFlight = SharedImageFlight(
            nonce = nextNonce++,
            documentId = documentId,
            pageId = pageId,
            editorSessionId = editorSessionId,
            direction = SharedImageDirection.OPEN,
            sourceRevisionId = sourceRevisionId,
            sourceWidth = bitmap.width,
            sourceHeight = bitmap.height,
            bitmap = bitmap,
            sourceRect = sourceRect,
            segmentStartRect = sourceRect,
            targetRect = null,
            phase = SharedImagePhase.WAITING_FOR_TARGET_LAYOUT
        )
    }

    fun updateOpenTarget(
        pageId: String,
        targetRect: Rect,
        editorSessionId: String? = null,
        revisionId: String? = null,
        upgradedBitmap: Bitmap? = null,
        previewReady: Boolean = upgradedBitmap != null,
        previewFailed: Boolean = false,
        documentId: String,
        observed: SharedImageFlight
    ) {
        val current = activeFlight ?: return
        if (current.direction != SharedImageDirection.OPEN || current.pageId != pageId) return
        if (observed !== current || current.documentId != documentId || current.editorSessionId != editorSessionId) return
        if (previewFailed || targetRect.isEmpty) return markDegraded(current.nonce)
        val ready = upgradedBitmap?.takeIf { previewReady && !it.isRecycled }
        if (ready != null && (revisionId == null || revisionId != current.sourceRevisionId ||
                !aspectRatiosCompatible(current.sourceWidth, current.sourceHeight, ready.width, ready.height))) {
            return markDegraded(current.nonce)
        }
        retarget(current, targetRect, ready, ready ?: current.bitmap)
    }

    private fun retarget(current: SharedImageFlight, rect: Rect, ready: Bitmap?, bitmap: Bitmap) {
        val old = current.targetRect
        val moved = old == null || maxOf(
            abs(old.left - rect.left), abs(old.top - rect.top),
            abs(old.right - rect.right), abs(old.bottom - rect.bottom)
        ) > 0.5f
        // Publish endpoints and a fresh zero-valued clock in the same snapshot write.
        activeFlight = if (moved) current.copy(
            targetVersion = current.targetVersion + 1,
            segmentStartRect = lastDrawnRect ?: current.sourceRect,
            targetRect = rect,
            progress = Animatable(0f),
            duration = (ScanMotion.sharedImageMillis * (1f - current.progress.value).coerceIn(0.25f, 1f))
                .roundToInt().coerceAtLeast(1),
            phase = SharedImagePhase.FLYING,
            bitmap = bitmap,
            targetBitmap = ready
        ) else current.copy(bitmap = bitmap, targetBitmap = ready)
    }

    fun recordEditorCanvas(session: String, pageId: String, imageRect: Rect, zoomed: Boolean, bitmap: Bitmap?) {
        if (!imageRect.isEmpty) {
            lastEditorSessionId = session
            lastCanvasBitmap = java.lang.ref.WeakReference<Bitmap>(bitmap)
            lastEditorPageId = pageId
            lastEditorImageRect = imageRect
            lastEditorZoomed = zoomed
        }
    }

    fun beginClose(
        pageId: String,
        bitmap: Bitmap,
        sourceRect: Rect,
        documentId: String? = null,
        committedRevisionId: String? = null,
        minAnchorEpoch: Long = 0L,
        editorSessionId: String
    ) {
        if (motionScale?.scaleFactor == 0f || committedRevisionId == null || documentId == null || bitmap.isRecycled || sourceRect.isEmpty) {
            clearFlight()
            return
        }
        lastDrawnRect = sourceRect
        activeFlight = SharedImageFlight(
            nonce = nextNonce++,
            documentId = documentId,
            pageId = pageId,
            editorSessionId = editorSessionId,
            direction = SharedImageDirection.CLOSE,
            sourceRevisionId = committedRevisionId,
            sourceWidth = bitmap.width,
            sourceHeight = bitmap.height,
            bitmap = bitmap,
            sourceRect = sourceRect,
            segmentStartRect = sourceRect,
            targetRect = null,
            minAnchorEpoch = minAnchorEpoch
        )
    }

    fun updateCloseTarget(
        pageId: String,
        targetRect: Rect,
        anchorEpoch: Long,
        documentId: String,
        observed: SharedImageFlight,
        headRevision: String?,
        visual: com.kitsunescan.core.imaging.ThumbnailVisual?,
        failed: Boolean
    ) {
        val current = activeFlight ?: return
        if (current !== observed || current.direction != SharedImageDirection.CLOSE ||
            current.documentId != documentId || current.pageId != pageId || anchorEpoch < current.minAnchorEpoch) return
        if (failed || targetRect.isEmpty || anchorEpoch != current.minAnchorEpoch ||
            (headRevision != null && headRevision != current.sourceRevisionId)) return markDegraded(current.nonce)
        val ready = visual?.takeIf {
            it.pageId == pageId && it.confirmed && it.revisionId == current.sourceRevisionId &&
                headRevision == it.revisionId && !it.bitmap.isRecycled &&
                aspectRatiosCompatible(current.sourceWidth, current.sourceHeight, it.bitmap.width, it.bitmap.height)
        }?.bitmap
        retarget(current, targetRect, ready, current.bitmap)
    }

    fun recordDrawnRect(segment: SharedImageFlight, rect: Rect) {
        if (activeFlight?.progress === segment.progress && !rect.isEmpty) lastDrawnRect = rect
    }

    fun markWaitingForReady(segment: SharedImageFlight) {
        val current = activeFlight ?: return
        if (current.progress !== segment.progress || current.phase != SharedImagePhase.FLYING) return
        activeFlight = current.copy(phase = SharedImagePhase.WAITING_FOR_TARGET_READY)
    }

    // Invoked only by the placed target's draw pass. The current frame still
    // belongs to the overlay. The next composition reveals the target and
    // removes the overlay in one change.
    fun markHandedOff(segment: SharedImageFlight, drawnBitmap: Bitmap?) {
        val current = activeFlight ?: return
        if (current !== segment || current.phase != SharedImagePhase.WAITING_FOR_TARGET_READY ||
            !current.targetReady || current.targetBitmap !== drawnBitmap || current.bitmap.isRecycled) return
        clearFlight()
    }

    fun markDegraded(nonce: Long) {
        val current = activeFlight ?: return
        if (current.nonce != nonce) return
        activeFlight = null
        lastDrawnRect = null
    }

    fun isHidingPage(pageId: String): Boolean {
        val flight = activeFlight ?: return false
        return flight.phase.isOverlayVisible && flight.pageId == pageId
    }

    fun clearFlight() {
        activeFlight = null
        lastDrawnRect = null
    }

    fun clearAll() {
        activeFlight = null
        lastDrawnRect = null
        lastCanvasBitmap.clear()
        lastEditorSessionId = null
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

/**
 * Draws the shared image in flight, driven by its own measured-target + target-ready state machine
 * rather than being cut off prematurely by DocumentNavigationHost's fixed timer.
 */
@Composable
internal fun SharedImageOverlay(
    controller: SharedImageTransitionController,
    modifier: Modifier = Modifier
) {
    val flight = controller.activeFlight ?: return
    val scale = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor
    if (scale == 0f || flight.bitmap.isRecycled) {
        SideEffect { controller.markDegraded(flight.nonce) }
        return
    }

    // Retargeting must never renew the transaction deadline.
    LaunchedEffect(flight.nonce) {
        kotlinx.coroutines.delay(SHARED_IMAGE_READY_WAIT_MS + ScanMotion.sharedImageMillis +
            if (flight.direction == SharedImageDirection.OPEN) SHARED_IMAGE_LAYOUT_WAIT_MS else SHARED_IMAGE_CLOSE_LAYOUT_WAIT_MS)
        controller.markDegraded(flight.nonce)
    }

    // Phase 1: Bounded wait for real measured target rect (no screen-percentage guessing).
    LaunchedEffect(flight.nonce) {
        val nonce = flight.nonce
        val layoutTimeout = if (flight.direction == SharedImageDirection.CLOSE) {
            SHARED_IMAGE_CLOSE_LAYOUT_WAIT_MS
        } else {
            SHARED_IMAGE_LAYOUT_WAIT_MS
        }
        val settled = withTimeoutOrNull(layoutTimeout) {
            snapshotFlow { controller.activeFlight }.first { latest ->
                latest == null || latest.nonce != nonce ||
                    latest.phase == SharedImagePhase.DEGRADED ||
                    latest.targetRect != null
            }
        }
        if (settled == null || settled.nonce != nonce || settled.targetRect == null || settled.phase == SharedImagePhase.DEGRADED) {
            controller.markDegraded(nonce)
        }
    }

    LaunchedEffect(flight.progress) {
        if (flight.phase == SharedImagePhase.FLYING) {
            flight.progress.animateTo(1f, ScanMotion.sharedImageTween(flight.duration))
            controller.markWaitingForReady(flight)
        }
    }

    Canvas(
        modifier
            .fillMaxSize()
            .zIndex(2f)
            .testTag("shared-image-overlay")
    ) {
        // Keep the composed owner through the draw until the same recomposition
        // both removes this Canvas and unhides the target.
        val flight = controller.activeFlight?.takeIf { it.nonce == flight.nonce } ?: flight
        if (flight.bitmap.isRecycled) return@Canvas
        val currentRect = when (flight.phase) {
            SharedImagePhase.WAITING_FOR_TARGET_LAYOUT -> flight.sourceRect
            SharedImagePhase.FLYING -> {
                val target = flight.targetRect ?: flight.sourceRect
                lerpRect(flight.segmentStartRect, target, flight.progress.value)
            }
            SharedImagePhase.WAITING_FOR_TARGET_READY -> flight.targetRect ?: flight.sourceRect
            SharedImagePhase.HANDED_OFF, SharedImagePhase.DEGRADED -> Rect.Zero
        }
        if (!currentRect.isEmpty) {
            controller.recordDrawnRect(flight, currentRect)
            drawImage(
                image = flight.bitmap.asImageBitmap(),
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

