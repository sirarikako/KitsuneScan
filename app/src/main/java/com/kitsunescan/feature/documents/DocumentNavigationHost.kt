package com.kitsunescan.feature.documents

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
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

internal fun isReversePair(previous: PageTransitionKind, next: PageTransitionKind): Boolean =
    (previous == PageTransitionKind.HORIZONTAL_FORWARD && next == PageTransitionKind.HORIZONTAL_BACKWARD) ||
        (previous == PageTransitionKind.HORIZONTAL_BACKWARD && next == PageTransitionKind.HORIZONTAL_FORWARD) ||
        (previous == PageTransitionKind.VERTICAL_EXPAND && next == PageTransitionKind.VERTICAL_COLLAPSE) ||
        (previous == PageTransitionKind.VERTICAL_COLLAPSE && next == PageTransitionKind.VERTICAL_EXPAND) ||
        (previous == PageTransitionKind.SHARED_IMAGE_OPEN && next == PageTransitionKind.SHARED_IMAGE_CLOSE) ||
        (previous == PageTransitionKind.SHARED_IMAGE_CLOSE && next == PageTransitionKind.SHARED_IMAGE_OPEN)

/**
 * Page-level navigation transition host.
 *
 * Responsibilities:
 * - Owns page-level transition progress, interruption/reversal continuity, and opaque layering.
 * - Isolates pointer input, semantics, and back handling so only the active target page is interactive.
 * - Never owns business transactions, ViewModel lifecycles, or editor-internal workspace transitions.
 */
@Composable
internal fun DocumentNavigationHost(
    destination: DocumentDestination,
    modifier: Modifier = Modifier,
    sharedImageOpenReady: Boolean = false,
    sharedImageCloseReady: Boolean = false,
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

    // Synchronously capture destination changes during composition so the first frame after
    // a navigation never flashes the new destination at progress == 1f before animation starts.
    if (destination.identityKey != active.identityKey) {
        val previous = active
        val previousOutgoing = outgoing
        val previousKind = transitionKind
        val currentEffectiveProgress = if (startedNonce == transitionNonce) progress.value else pendingStartProgress
        val nextKind = classifyNavigationTransition(
            from = previous,
            to = destination,
            sharedImageOpenReady = sharedImageOpenReady,
            sharedImageCloseReady = sharedImageCloseReady
        )
        val reversing = previousOutgoing != null &&
            previousOutgoing.identityKey == destination.identityKey &&
            isReversePair(previousKind, nextKind) &&
            currentEffectiveProgress < 1f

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
            return@LaunchedEffect
        }
        val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
        if (scale == 0f) {
            progress.snapTo(1f)
            startedNonce = nonce
            outgoing = null
            transitionKind = PageTransitionKind.NONE
            return@LaunchedEffect
        }
        progress.snapTo(start)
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
            }
        }
    }

    val p = if (startedNonce == transitionNonce) progress.value else pendingStartProgress
    val leaving = outgoing
    val kind = transitionKind
    val animating = leaving != null && p < 1f && kind != PageTransitionKind.NONE

    SideEffect {
        onTransitionStateChanged(leaving, active, kind, p)
    }

    CompositionLocalProvider(LocalActiveTransitionState provides (kind to p)) {
        Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            // Never re-mount EditorScreen in the outgoing slot: closed editors have already
            // cleared their VM session, and Editor->Settings must let SaveableStateProvider
            // save its exact viewport/zoom state once without a second leaving composition overwriting it.
            val canComposeLeaving = animating && leaving != null && leaving !is DocumentDestination.Editor
            val leavingOnTop = kind == PageTransitionKind.HORIZONTAL_BACKWARD ||
                kind == PageTransitionKind.VERTICAL_COLLAPSE ||
                kind == PageTransitionKind.SHARED_IMAGE_CLOSE

            if (canComposeLeaving && leaving != null) {
                key(leaving.identityKey) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .zIndex(if (leavingOnTop) 1f else 0f)
                            .graphicsLayer {
                                when (kind) {
                                    PageTransitionKind.HORIZONTAL_FORWARD -> {
                                        translationX = -size.width * (ScanMotion.horizontalShiftFraction * 0.4f) * p
                                        alpha = 1f
                                    }
                                    PageTransitionKind.HORIZONTAL_BACKWARD -> {
                                        translationX = size.width * ScanMotion.horizontalShiftFraction * p
                                        alpha = (1f - p).coerceIn(0f, 1f)
                                    }
                                    PageTransitionKind.VERTICAL_EXPAND -> {
                                        alpha = 1f
                                    }
                                    PageTransitionKind.VERTICAL_COLLAPSE -> {
                                        translationY = size.height * ScanMotion.verticalShiftFraction * p
                                        alpha = (1f - p).coerceIn(0f, 1f)
                                    }
                                    PageTransitionKind.SHARED_IMAGE_OPEN -> {
                                        alpha = 1f
                                    }
                                    PageTransitionKind.SHARED_IMAGE_CLOSE -> {
                                        alpha = (1f - p).coerceIn(0f, 1f)
                                    }
                                    PageTransitionKind.NONE -> Unit
                                }
                            }
                            .background(MaterialTheme.colorScheme.background)
                            .navigationLayerDisabled()
                    ) {
                        content(leaving, false)
                    }
                }
            }

            // Always keep the active destination in the same structural slot so completing
            // a transition never tears down or recreates the active screen or its saved state.
            key(active.identityKey) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .zIndex(if (animating && leavingOnTop) 0f else 1f)
                        .graphicsLayer {
                            if (animating) {
                                when (kind) {
                                    PageTransitionKind.HORIZONTAL_FORWARD -> {
                                        translationX = size.width * ScanMotion.horizontalShiftFraction * (1f - p)
                                        alpha = p.coerceIn(0f, 1f)
                                    }
                                    PageTransitionKind.HORIZONTAL_BACKWARD -> {
                                        translationX = -size.width * (ScanMotion.horizontalShiftFraction * 0.4f) * (1f - p)
                                        alpha = 1f
                                    }
                                    PageTransitionKind.VERTICAL_EXPAND -> {
                                        translationY = size.height * ScanMotion.verticalShiftFraction * (1f - p)
                                        alpha = p.coerceIn(0f, 1f)
                                    }
                                    PageTransitionKind.VERTICAL_COLLAPSE -> {
                                        alpha = 1f
                                    }
                                    PageTransitionKind.SHARED_IMAGE_OPEN -> {
                                        alpha = p.coerceIn(0f, 1f)
                                    }
                                    PageTransitionKind.SHARED_IMAGE_CLOSE -> {
                                        alpha = 1f
                                    }
                                    PageTransitionKind.NONE -> Unit
                                }
                            } else {
                                translationX = 0f
                                translationY = 0f
                                alpha = 1f
                            }
                        }
                        .background(MaterialTheme.colorScheme.background)
                ) {
                    content(active, true)
                }
            }

            overlay(leaving, active, kind, p)
        }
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
