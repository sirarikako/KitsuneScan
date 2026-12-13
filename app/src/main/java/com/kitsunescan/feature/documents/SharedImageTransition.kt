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
        if (anchor.visible && !anchor.containerRect.isEmpty) {
            anchors[anchor.pageId] = anchor.copy(layoutEpoch = currentEpoch)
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
    val phase: SharedImagePhase = SharedImagePhase.WAITING_FOR_TARGET_LAYOUT,
    val targetReady: Boolean = false,
    val targetFailed: Boolean = false,
    val minAnchorEpoch: Long = 0L
)

@Stable
internal class SharedImageTransitionController {
    private var nextNonce = 1L

    var activeFlight by mutableStateOf<SharedImageFlight?>(null)
        private set

    var lastDrawnRect: Rect? = null
        private set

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
        if (bitmap.isRecycled || sourceRect.isEmpty) {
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
        previewFailed: Boolean = false
    ) {
        val current = activeFlight ?: return
        if (current.direction != SharedImageDirection.OPEN || current.pageId != pageId) return
        if (current.editorSessionId != null && editorSessionId != null && current.editorSessionId != editorSessionId) return
        if (!current.phase.isOverlayVisible) return

        if (previewFailed) {
            activeFlight = current.copy(targetFailed = true, phase = SharedImagePhase.DEGRADED)
            return
        }
        if (targetRect.isEmpty) return

        // Only upgrade 512px -> 1440px in-place when revision identity (if known) and aspect ratio match.
        val revisionMatches = current.sourceRevisionId == null || revisionId == null || current.sourceRevisionId == revisionId
        val validUpgrade = upgradedBitmap?.takeUnless { it.isRecycled }?.takeIf { bmp ->
            revisionMatches && aspectRatiosCompatible(current.sourceWidth, current.sourceHeight, bmp.width, bmp.height)
        }
        // If a restored draft has a different revision or geometry, degrade cleanly instead of
        // pretending the old thumbnail is a resolution upgrade of the draft.
        val geometryMismatch = upgradedBitmap != null && !upgradedBitmap.isRecycled &&
            !aspectRatiosCompatible(current.sourceWidth, current.sourceHeight, upgradedBitmap.width, upgradedBitmap.height)
        if (geometryMismatch) {
            activeFlight = current.copy(targetFailed = true, phase = SharedImagePhase.DEGRADED)
            return
        }

        val nextBitmap = validUpgrade ?: current.bitmap
        val targetChanged = current.targetRect != null && current.targetRect != targetRect
        val nextStart = if (targetChanged) (lastDrawnRect ?: current.segmentStartRect) else current.segmentStartRect
        val nextTargetVersion = if (targetChanged) current.targetVersion + 1 else current.targetVersion
        val nextPhase = when (current.phase) {
            SharedImagePhase.WAITING_FOR_TARGET_LAYOUT -> SharedImagePhase.FLYING
            else -> current.phase
        }
        val nextReady = current.targetReady || (previewReady && upgradedBitmap != null && !upgradedBitmap.isRecycled)

        if (current.targetRect != targetRect || current.bitmap !== nextBitmap ||
            current.phase != nextPhase || current.targetReady != nextReady
        ) {
            activeFlight = current.copy(
                segmentStartRect = nextStart,
                targetRect = targetRect,
                targetVersion = nextTargetVersion,
                bitmap = nextBitmap,
                phase = nextPhase,
                targetReady = nextReady
            )
        }
    }

    fun recordEditorCanvas(pageId: String, imageRect: Rect, zoomed: Boolean) {
        if (!imageRect.isEmpty) {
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
        verifiedTargetRect: Rect? = null,
        targetReady: Boolean = false
    ) {
        if (bitmap.isRecycled || sourceRect.isEmpty) {
            clearFlight()
            return
        }
        lastDrawnRect = sourceRect
        val hasMeasuredTarget = verifiedTargetRect != null && !verifiedTargetRect.isEmpty
        activeFlight = SharedImageFlight(
            nonce = nextNonce++,
            documentId = documentId,
            pageId = pageId,
            editorSessionId = null,
            direction = SharedImageDirection.CLOSE,
            sourceRevisionId = committedRevisionId,
            sourceWidth = bitmap.width,
            sourceHeight = bitmap.height,
            bitmap = bitmap,
            sourceRect = sourceRect,
            segmentStartRect = sourceRect,
            targetRect = verifiedTargetRect?.takeUnless { it.isEmpty },
            phase = if (hasMeasuredTarget) SharedImagePhase.FLYING else SharedImagePhase.WAITING_FOR_TARGET_LAYOUT,
            targetReady = targetReady,
            minAnchorEpoch = minAnchorEpoch
        )
    }

    fun updateCloseTarget(
        pageId: String,
        targetRect: Rect,
        anchorEpoch: Long,
        targetThumbnailReady: Boolean
    ) {
        val current = activeFlight ?: return
        if (current.direction != SharedImageDirection.CLOSE || current.pageId != pageId) return
        if (!current.phase.isOverlayVisible || targetRect.isEmpty) return
        if (anchorEpoch < current.minAnchorEpoch) return

        val targetChanged = current.targetRect != null && current.targetRect != targetRect
        val nextStart = if (targetChanged) (lastDrawnRect ?: current.segmentStartRect) else current.segmentStartRect
        val nextTargetVersion = if (targetChanged) current.targetVersion + 1 else current.targetVersion
        val nextPhase = when (current.phase) {
            SharedImagePhase.WAITING_FOR_TARGET_LAYOUT -> SharedImagePhase.FLYING
            else -> current.phase
        }
        val nextReady = current.targetReady || targetThumbnailReady

        if (current.targetRect != targetRect || current.phase != nextPhase || current.targetReady != nextReady) {
            activeFlight = current.copy(
                segmentStartRect = nextStart,
                targetRect = targetRect,
                targetVersion = nextTargetVersion,
                phase = nextPhase,
                targetReady = nextReady
            )
        }
    }

    fun recordDrawnRect(rect: Rect) {
        if (!rect.isEmpty) {
            lastDrawnRect = rect
        }
    }

    fun markWaitingForReady(nonce: Long) {
        val current = activeFlight ?: return
        if (current.nonce != nonce || current.phase != SharedImagePhase.FLYING) return
        activeFlight = current.copy(phase = SharedImagePhase.WAITING_FOR_TARGET_READY)
    }

    fun markHandedOff(nonce: Long) {
        val current = activeFlight ?: return
        if (current.nonce != nonce) return
        activeFlight = null
        lastDrawnRect = null
    }

    fun markDegraded(nonce: Long? = null) {
        val current = activeFlight ?: return
        if (nonce != null && current.nonce != nonce) return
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
    if (!flight.phase.isOverlayVisible || flight.bitmap.isRecycled) return

    val flightProgress = remember(flight.nonce) { Animatable(0f) }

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

    // Phase 2: Animate from segmentStartRect -> measured targetRect; retarget cleanly if targetVersion changes.
    LaunchedEffect(flight.nonce, flight.targetRect != null, flight.targetVersion) {
        val current = controller.activeFlight ?: return@LaunchedEffect
        if (current.nonce != flight.nonce || current.targetRect == null) return@LaunchedEffect
        if (current.phase != SharedImagePhase.FLYING) return@LaunchedEffect

        val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
        if (scale == 0f) {
            flightProgress.snapTo(1f)
            controller.markWaitingForReady(current.nonce)
            return@LaunchedEffect
        }
        val remainingFraction = if (current.targetVersion > 0) (1f - flightProgress.value).coerceIn(0.25f, 1f) else 1f
        flightProgress.snapTo(0f)
        val duration = (ScanMotion.sharedImageMillis * remainingFraction).roundToInt().coerceAtLeast(1)
        flightProgress.animateTo(1f, ScanMotion.sharedImageTween(duration))
        controller.markWaitingForReady(current.nonce)
    }

    // Phase 3: Hold at targetRect until target preview/thumbnail is genuinely ready (bounded).
    LaunchedEffect(flight.nonce, flight.phase) {
        val current = controller.activeFlight ?: return@LaunchedEffect
        if (current.nonce != flight.nonce || current.phase != SharedImagePhase.WAITING_FOR_TARGET_READY) return@LaunchedEffect
        if (current.targetReady) {
            controller.markHandedOff(current.nonce)
            return@LaunchedEffect
        }
        val settled = withTimeoutOrNull(SHARED_IMAGE_READY_WAIT_MS) {
            snapshotFlow { controller.activeFlight }.first { latest ->
                latest == null || latest.nonce != current.nonce ||
                    latest.targetReady || latest.targetFailed ||
                    latest.phase == SharedImagePhase.DEGRADED
            }
        }
        if (settled != null && settled.nonce == current.nonce && settled.targetReady && !settled.targetFailed) {
            controller.markHandedOff(current.nonce)
        } else {
            // Bounded fallback: release overlay so normal loading/error UI is never permanently hidden.
            controller.markDegraded(current.nonce)
        }
    }

    val image = remember(flight.bitmap) { flight.bitmap.asImageBitmap() }
    Canvas(
        modifier
            .fillMaxSize()
            .zIndex(2f)
            .testTag("shared-image-overlay")
    ) {
        val currentRect = when (flight.phase) {
            SharedImagePhase.WAITING_FOR_TARGET_LAYOUT -> flight.sourceRect
            SharedImagePhase.FLYING -> {
                val target = flight.targetRect ?: flight.sourceRect
                lerpRect(flight.segmentStartRect, target, flightProgress.value)
            }
            SharedImagePhase.WAITING_FOR_TARGET_READY -> flight.targetRect ?: flight.sourceRect
            SharedImagePhase.HANDED_OFF, SharedImagePhase.DEGRADED -> Rect.Zero
        }
        if (!currentRect.isEmpty) {
            controller.recordDrawnRect(currentRect)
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

