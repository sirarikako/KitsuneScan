package com.kitsunescan.feature.documents

import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import com.kitsunescan.core.designsystem.LocalCanvasTone
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.zIndex
import com.kitsunescan.core.designsystem.ScanMotion
import com.kitsunescan.feature.settings.SettingsStart
import kotlin.math.roundToInt

internal enum class NavigationTrigger {
    USER_TAP,
    POST_SCAN_HANDOFF,
    RECOVERY,
    NOTIFICATION,
    SETTINGS_RETURN,
    RESTORED
}

internal sealed interface DocumentDestination {
    val identityKey: String

    data object Home : DocumentDestination {
        override val identityKey: String = "home"
    }

    data class Detail(val documentId: String) : DocumentDestination {
        override val identityKey: String = "detail:$documentId"
    }

    data class Editor(
        val pageId: String,
        val sessionId: String,
        val sourceDocumentId: String?,
        val trigger: NavigationTrigger
    ) : DocumentDestination {
        override val identityKey: String = "editor:$sessionId:$pageId"
    }

    data class Batch(
        val jobId: String,
        val sourceDocumentId: String?,
        val trigger: NavigationTrigger
    ) : DocumentDestination {
        override val identityKey: String = "batch:$jobId"
    }

    data class Output(
        val documentId: String,
        val printFirst: Boolean,
        val selectedPages: List<String>,
        val documentIds: List<String>,
        val sourceDocumentId: String?
    ) : DocumentDestination {
        override val identityKey: String = "output:$documentId:$printFirst:${selectedPages.joinToString(",")}:${documentIds.joinToString(",")}"
    }

    data class Settings(
        val start: SettingsStart,
        val returnToEditor: Boolean,
        val returnDocumentId: String?
    ) : DocumentDestination {
        override val identityKey: String = "settings:${start.name}"
    }
}

internal enum class PageTransitionKind {
    NONE,
    HORIZONTAL_FORWARD,
    HORIZONTAL_BACKWARD,
    VERTICAL_EXPAND,
    VERTICAL_COLLAPSE,
    SHARED_IMAGE_OPEN,
    SHARED_IMAGE_CLOSE
}

/**
 * Actual rendered transform/opacity of a navigation layer, used so mid-flight interruptions
 * and reversals continue smoothly from the exact last displayed visual state.
 */
internal data class NavigationLayerVisual(
    val txFraction: Float = 0f,
    val tyFraction: Float = 0f,
    val alpha: Float = 1f
)

internal fun lerpNavigationVisual(
    start: NavigationLayerVisual,
    end: NavigationLayerVisual,
    fraction: Float
): NavigationLayerVisual {
    val t = fraction.coerceIn(0f, 1f)
    return NavigationLayerVisual(
        txFraction = start.txFraction + (end.txFraction - start.txFraction) * t,
        tyFraction = start.tyFraction + (end.tyFraction - start.tyFraction) * t,
        alpha = (start.alpha + (end.alpha - start.alpha) * t).coerceIn(0f, 1f)
    )
}

internal fun defaultLayerEndpoints(
    kind: PageTransitionKind,
    isLeaving: Boolean
): Pair<NavigationLayerVisual, NavigationLayerVisual> {
    val resting = NavigationLayerVisual(0f, 0f, 1f)
    val h = ScanMotion.horizontalShiftFraction
    val v = ScanMotion.verticalShiftFraction
    return if (isLeaving) {
        val end = when (kind) {
            PageTransitionKind.HORIZONTAL_FORWARD -> NavigationLayerVisual(txFraction = -h * 0.4f, alpha = 1f)
            PageTransitionKind.HORIZONTAL_BACKWARD -> NavigationLayerVisual(txFraction = h, alpha = 0f)
            PageTransitionKind.VERTICAL_EXPAND -> NavigationLayerVisual(alpha = 1f)
            PageTransitionKind.VERTICAL_COLLAPSE -> NavigationLayerVisual(tyFraction = v, alpha = 0f)
            PageTransitionKind.SHARED_IMAGE_OPEN -> NavigationLayerVisual(alpha = 1f)
            PageTransitionKind.SHARED_IMAGE_CLOSE -> NavigationLayerVisual(alpha = 0f)
            PageTransitionKind.NONE -> resting
        }
        resting to end
    } else {
        val start = when (kind) {
            PageTransitionKind.HORIZONTAL_FORWARD -> NavigationLayerVisual(txFraction = h, alpha = 0f)
            PageTransitionKind.HORIZONTAL_BACKWARD -> NavigationLayerVisual(txFraction = -h * 0.4f, alpha = 1f)
            PageTransitionKind.VERTICAL_EXPAND -> NavigationLayerVisual(tyFraction = v, alpha = 0f)
            PageTransitionKind.VERTICAL_COLLAPSE -> NavigationLayerVisual(alpha = 1f)
            PageTransitionKind.SHARED_IMAGE_OPEN -> NavigationLayerVisual(alpha = 0f)
            PageTransitionKind.SHARED_IMAGE_CLOSE -> NavigationLayerVisual(alpha = 1f)
            PageTransitionKind.NONE -> resting
        }
        start to resting
    }
}

internal fun computeLayerVisual(
    kind: PageTransitionKind,
    isLeaving: Boolean,
    progress: Float,
    startOverride: NavigationLayerVisual? = null
): NavigationLayerVisual {
    if (kind == PageTransitionKind.NONE) return NavigationLayerVisual()
    val (defaultStart, end) = defaultLayerEndpoints(kind, isLeaving)
    return lerpNavigationVisual(startOverride ?: defaultStart, end, progress)
}

/**
 * Read-only visual snapshot of an exiting Editor screen so the outgoing transition
 * never re-mounts a closed EditorScreen or duplicates SaveableStateProvider.
 */
internal class EditorExitVisualSnapshot(val layer: GraphicsLayer) {
    var frozen by mutableStateOf(false)
    var recorded = false
}

internal val LocalEditorExit = staticCompositionLocalOf<EditorExitVisualSnapshot?> { null }

internal data class NavigationLayerEntry(
    val destination: DocumentDestination,
    val isLeaving: Boolean
)

/**
 * Builds the live composable layer list rendered through a single keyed loop.
 * Outgoing Editor destinations are excluded here and rendered by [EditorExitBackdrop] instead.
 */
internal fun buildNavigationLayers(
    active: DocumentDestination,
    leaving: DocumentDestination?,
    animating: Boolean
): List<NavigationLayerEntry> {
    if (!animating || leaving == null || leaving.identityKey == active.identityKey) {
        return listOf(NavigationLayerEntry(active, isLeaving = false))
    }
    if (leaving is DocumentDestination.Editor) {
        return listOf(NavigationLayerEntry(active, isLeaving = false))
    }
    return listOf(
        NavigationLayerEntry(leaving, isLeaving = true),
        NavigationLayerEntry(active, isLeaving = false)
    )
}

internal fun classifyNavigationTransition(
    from: DocumentDestination?,
    to: DocumentDestination,
    sharedImageOpenReady: Boolean = false,
    sharedImageCloseReady: Boolean = false
): PageTransitionKind {
    if (from == null || from.identityKey == to.identityKey) return PageTransitionKind.NONE
    // Restored activity/process state never replays entry animation.
    if ((to as? DocumentDestination.Editor)?.trigger == NavigationTrigger.RESTORED) return PageTransitionKind.NONE
    if ((to as? DocumentDestination.Batch)?.trigger == NavigationTrigger.RESTORED) return PageTransitionKind.NONE

    return when {
        // Editor page-to-page navigation keeps existing in-editor switching without a full page slide.
        from is DocumentDestination.Editor && to is DocumentDestination.Editor -> PageTransitionKind.NONE

        // Settings forward / backward
        to is DocumentDestination.Settings -> PageTransitionKind.HORIZONTAL_FORWARD
        from is DocumentDestination.Settings -> PageTransitionKind.HORIZONTAL_BACKWARD

        // Batch task screen expand / collapse
        to is DocumentDestination.Batch -> PageTransitionKind.VERTICAL_EXPAND
        from is DocumentDestination.Batch -> PageTransitionKind.VERTICAL_COLLAPSE

        // Output (Print / Export) forward / backward
        to is DocumentDestination.Output -> PageTransitionKind.HORIZONTAL_FORWARD
        from is DocumentDestination.Output -> PageTransitionKind.HORIZONTAL_BACKWARD

        // Editor enter / exit
        to is DocumentDestination.Editor -> {
            if (from is DocumentDestination.Detail && to.trigger == NavigationTrigger.USER_TAP && sharedImageOpenReady) {
                PageTransitionKind.SHARED_IMAGE_OPEN
            } else {
                PageTransitionKind.HORIZONTAL_FORWARD
            }
        }
        from is DocumentDestination.Editor -> {
            if (to is DocumentDestination.Detail && sharedImageCloseReady) {
                PageTransitionKind.SHARED_IMAGE_CLOSE
            } else {
                PageTransitionKind.HORIZONTAL_BACKWARD
            }
        }

        // Home <-> Detail
        from is DocumentDestination.Home && to is DocumentDestination.Detail -> PageTransitionKind.HORIZONTAL_FORWARD
        from is DocumentDestination.Detail && to is DocumentDestination.Home -> PageTransitionKind.HORIZONTAL_BACKWARD

        // Detail -> Detail (different document)
        from is DocumentDestination.Detail && to is DocumentDestination.Detail -> PageTransitionKind.HORIZONTAL_FORWARD

        else -> PageTransitionKind.HORIZONTAL_FORWARD
    }
}

internal fun transitionDurationMillis(kind: PageTransitionKind): Int = when (kind) {
    PageTransitionKind.NONE -> 0
    PageTransitionKind.HORIZONTAL_FORWARD, PageTransitionKind.HORIZONTAL_BACKWARD -> ScanMotion.pageMillis
    PageTransitionKind.VERTICAL_EXPAND, PageTransitionKind.VERTICAL_COLLAPSE -> ScanMotion.batchMillis
    PageTransitionKind.SHARED_IMAGE_OPEN, PageTransitionKind.SHARED_IMAGE_CLOSE -> ScanMotion.sharedImageMillis
}

internal val PageTransitionKind.leavingOnTop: Boolean
    get() = this == PageTransitionKind.HORIZONTAL_BACKWARD ||
        this == PageTransitionKind.VERTICAL_COLLAPSE || this == PageTransitionKind.SHARED_IMAGE_CLOSE

internal fun isReversePair(previous: PageTransitionKind, next: PageTransitionKind): Boolean =
    (previous == PageTransitionKind.HORIZONTAL_FORWARD && next == PageTransitionKind.HORIZONTAL_BACKWARD) ||
        (previous == PageTransitionKind.HORIZONTAL_BACKWARD && next == PageTransitionKind.HORIZONTAL_FORWARD) ||
        (previous == PageTransitionKind.VERTICAL_EXPAND && next == PageTransitionKind.VERTICAL_COLLAPSE) ||
        (previous == PageTransitionKind.VERTICAL_COLLAPSE && next == PageTransitionKind.VERTICAL_EXPAND) ||
        (previous == PageTransitionKind.SHARED_IMAGE_OPEN && next == PageTransitionKind.SHARED_IMAGE_CLOSE) ||
        (previous == PageTransitionKind.SHARED_IMAGE_CLOSE && next == PageTransitionKind.SHARED_IMAGE_OPEN)

/**
 * Signals to the active destination that a cross-page shared image handoff is still in flight,
 * allowing safe cancellation/back while temporarily gating canvas-mutating tools and gestures.
 */
internal val LocalNavigationHandoffActive = compositionLocalOf { false }

/**
 * Page-level navigation transition host.
 *
 * Responsibilities:
 * - Owns page-level transition progress, interruption/reversal continuity, and opaque layering.
 * - Preserves live Composition identity across active -> outgoing transitions via a single keyed slot loop.
 * - Renders read-only [EditorExitBackdrop] for exiting editors without re-mounting closed sessions.
 * - Isolates pointer input, semantics, and back handling so only the active target page is interactive.
 * - Never owns business transactions, ViewModel lifecycles, or editor-internal workspace transitions.
 */
@Composable
internal fun DocumentNavigationHost(
    destination: DocumentDestination,
    modifier: Modifier = Modifier,
    sharedImageOpenReady: Boolean = false,
    sharedImageCloseReady: Boolean = false,
    sharedHandoffActive: Boolean = false,
    onTransitionStateChanged: (from: DocumentDestination?, to: DocumentDestination, kind: PageTransitionKind, progress: Float) -> Unit = { _, _, _, _ -> },
    overlay: @Composable BoxScope.(from: DocumentDestination?, to: DocumentDestination, kind: PageTransitionKind, progress: Float) -> Unit = { _, _, _, _ -> },
    content: @Composable (destination: DocumentDestination, interactionEnabled: Boolean) -> Unit
) {
    var active by remember { mutableStateOf(destination) }
    var outgoing by remember { mutableStateOf<DocumentDestination?>(null) }
    var transitionKind by remember { mutableStateOf(PageTransitionKind.NONE) }
    val progress = remember { Animatable(1f) }
    var transitionNonce by remember { mutableIntStateOf(0) }
    var startedNonce by remember { mutableIntStateOf(0) }
    var pendingStartProgress by remember { mutableFloatStateOf(1f) }
    var activeStartVisual by remember { mutableStateOf<NavigationLayerVisual?>(null) }
    var leavingStartVisual by remember { mutableStateOf<NavigationLayerVisual?>(null) }

    // Synchronously capture destination changes during composition so the first frame after
    // a navigation never flashes the new destination at progress == 1f before animation starts.
    val instant = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor == 0f
    if (destination.identityKey != active.identityKey) {
        val previous = active
        val previousOutgoing = outgoing
        val previousKind = transitionKind
        val currentEffectiveProgress = when {
            startedNonce == transitionNonce -> progress.value
            activeStartVisual != null || leavingStartVisual != null -> 0f
            else -> pendingStartProgress
        }
        val nextKind = if (instant) PageTransitionKind.NONE else classifyNavigationTransition(
            from = previous,
            to = destination,
            sharedImageOpenReady = sharedImageOpenReady,
            sharedImageCloseReady = sharedImageCloseReady
        )
        val reversing = previousOutgoing != null &&
            previousOutgoing.identityKey == destination.identityKey &&
            nextKind != PageTransitionKind.NONE &&
            previousKind.leavingOnTop != nextKind.leavingOnTop &&
            currentEffectiveProgress < 1f

        if (reversing) {
            // Capture the exact last displayed visual state of each layer before swapping roles
            // so asymmetric parallax/alpha curves continue with zero visual discontinuity.
            val prevActiveVisual = computeLayerVisual(previousKind, isLeaving = false, progress = currentEffectiveProgress, startOverride = activeStartVisual)
            val prevLeavingVisual = computeLayerVisual(previousKind, isLeaving = true, progress = currentEffectiveProgress, startOverride = leavingStartVisual)
            leavingStartVisual = prevActiveVisual
            activeStartVisual = prevLeavingVisual
        } else {
            leavingStartVisual = null
            activeStartVisual = null
        }

        val startProgress = when {
            nextKind == PageTransitionKind.NONE -> 1f
            reversing -> (1f - currentEffectiveProgress).coerceIn(0f, 1f)
            else -> 0f
        }
        active = destination
        if (nextKind == PageTransitionKind.NONE) {
            outgoing = null
            transitionKind = PageTransitionKind.NONE
        } else {
            outgoing = previous
            transitionKind = nextKind
        }
        pendingStartProgress = startProgress
        transitionNonce++
    }

    // Keep latest active fields in sync when same identityKey updates non-key fields.
    if (destination.identityKey == active.identityKey && destination != active) {
        active = destination
    }

    LaunchedEffect(transitionNonce) {
        val nonce = transitionNonce
        val kind = transitionKind
        val start = pendingStartProgress
        if (kind == PageTransitionKind.NONE || outgoing == null) {
            progress.snapTo(1f)
            startedNonce = nonce
            outgoing = null
            transitionKind = PageTransitionKind.NONE
            activeStartVisual = null
            leavingStartVisual = null
            return@LaunchedEffect
        }
        val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
        if (scale == 0f) {
            progress.snapTo(1f)
            startedNonce = nonce
            outgoing = null
            transitionKind = PageTransitionKind.NONE
            activeStartVisual = null
            leavingStartVisual = null
            return@LaunchedEffect
        }
        // When reversing from captured visual overrides, animate over [0f -> 1f] for the remaining
        // duration so lerpNavigationVisual smoothly finishes from the exact captured state.
        val hasVisualOverrides = activeStartVisual != null || leavingStartVisual != null
        val animStart = if (hasVisualOverrides) 0f else start
        progress.snapTo(animStart)
        startedNonce = nonce
        val fullDuration = transitionDurationMillis(kind)
        val remainingDuration = (fullDuration * (1f - start)).roundToInt().coerceAtLeast(1)
        val spec = when (kind) {
            PageTransitionKind.VERTICAL_EXPAND, PageTransitionKind.VERTICAL_COLLAPSE -> ScanMotion.batchTween<Float>(remainingDuration)
            PageTransitionKind.SHARED_IMAGE_OPEN, PageTransitionKind.SHARED_IMAGE_CLOSE -> ScanMotion.sharedImageTween<Float>(remainingDuration)
            else -> ScanMotion.pageTween<Float>(remainingDuration)
        }
        try {
            progress.animateTo(1f, spec)
        } finally {
            if (transitionNonce == nonce && progress.value >= 0.999f) {
                outgoing = null
                transitionKind = PageTransitionKind.NONE
                activeStartVisual = null
                leavingStartVisual = null
            }
        }
    }

    val hasVisualOverrides = activeStartVisual != null || leavingStartVisual != null
    val p = if (startedNonce == transitionNonce) progress.value else if (hasVisualOverrides) 0f else pendingStartProgress
    val leaving = outgoing
    val kind = transitionKind
    val animating = leaving != null && p < 1f && kind != PageTransitionKind.NONE

    SideEffect {
        onTransitionStateChanged(leaving, active, kind, p)
    }

    val leavingOnTop = kind.leavingOnTop

    // The recording belongs to the host, so disposal of the editor cannot dispose it.
    val editor = active as? DocumentDestination.Editor
        ?: (leaving as? DocumentDestination.Editor)?.takeIf { animating }
    val editorExitSnapshot = editor?.let {
        key(it.identityKey) {
            val recording = rememberGraphicsLayer()
            remember(recording) { EditorExitVisualSnapshot(recording) }
        }
    }
    val layers = buildNavigationLayers(active, leaving, animating)

    CompositionLocalProvider(
        LocalActiveTransitionState provides (kind to p),
        LocalNavigationHandoffActive provides sharedHandoffActive
    ) {
        Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            // Render both outgoing and active destinations inside a single keyed loop so moving a
            // page from active -> outgoing preserves its Composition, remember states, and loaded covers.
            for (layer in layers) {
                key(layer.destination.identityKey) {
                    val layerVisual = if (animating) {
                        computeLayerVisual(
                            kind = kind,
                            isLeaving = layer.isLeaving,
                            progress = p,
                            startOverride = if (layer.isLeaving) leavingStartVisual else activeStartVisual
                        )
                    } else {
                        NavigationLayerVisual()
                    }
                    val z = when {
                        !animating -> 1f
                        layer.isLeaving -> if (leavingOnTop) 1f else 0f
                        else -> if (leavingOnTop) 0f else 1f
                    }
                    Box(
                        Modifier
                            .fillMaxSize()
                            .zIndex(z)
                            .graphicsLayer {
                                translationX = size.width * layerVisual.txFraction
                                translationY = size.height * layerVisual.tyFraction
                                alpha = layerVisual.alpha
                            }
                            .background(MaterialTheme.colorScheme.background)
                            .then(if (layer.isLeaving) Modifier.navigationLayerDisabled() else Modifier)
                    ) {
                        if (layer.destination is DocumentDestination.Editor && editorExitSnapshot != null) {
                            CompositionLocalProvider(LocalEditorExit provides editorExitSnapshot) {
                                Box(Modifier.fillMaxSize().drawWithContent {
                                    if (!editorExitSnapshot.frozen || !editorExitSnapshot.recorded) {
                                        editorExitSnapshot.layer.record { this@drawWithContent.drawContent() }
                                        editorExitSnapshot.recorded = true
                                    }
                                    drawLayer(editorExitSnapshot.layer)
                                }) { content(layer.destination, true) }
                            }
                        } else {
                            content(layer.destination, !layer.isLeaving)
                        }
                    }
                }
            }

            // Read-only visual backdrop for an exiting Editor so closed sessions are never re-mounted
            // while still preserving opaque editor chrome + canvas continuity during exit.
            if (animating && leaving is DocumentDestination.Editor && editorExitSnapshot != null) {
                val leavingVisual = computeLayerVisual(
                    kind = kind,
                    isLeaving = true,
                    progress = p,
                    startOverride = leavingStartVisual
                )
                EditorExitBackdrop(
                    snapshot = editorExitSnapshot,
                    mask = if (kind == PageTransitionKind.SHARED_IMAGE_CLOSE)
                        LocalSharedImageTransition.current?.lastEditorImageRect else null,
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(if (leavingOnTop) 1f else 0f)
                        .graphicsLayer {
                            translationX = size.width * leavingVisual.txFraction
                            translationY = size.height * leavingVisual.tyFraction
                            alpha = leavingVisual.alpha
                        }
                        .navigationLayerDisabled()
                )
            }

            overlay(leaving, active, kind, p)
        }
    }
}

@Composable
internal fun EditorExitBackdrop(
    snapshot: EditorExitVisualSnapshot,
    mask: Rect?,
    modifier: Modifier = Modifier
) {
    val tone = LocalCanvasTone.current.color
    Canvas(modifier.testTag("editor-exit-backdrop")) {
        if (snapshot.recorded) drawLayer(snapshot.layer)
        // Only the complete, unzoomed formal page may leave the recorded canvas.
        if (mask != null) drawRect(tone, mask.topLeft, mask.size)
    }
}

private fun Modifier.navigationLayerDisabled(): Modifier =
    semantics { hideFromAccessibility() }.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }
    }

