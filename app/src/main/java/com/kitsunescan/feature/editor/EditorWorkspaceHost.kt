package com.kitsunescan.feature.editor

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import com.kitsunescan.core.designsystem.LocalCanvasTone
import com.kitsunescan.engine.ai.ComparisonBitmapLease
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt

internal enum class WorkspaceVisualMode { EDITOR, CROP, COMPARE, BRUSH }

internal class WorkspaceSlots(
    val mode: WorkspaceVisualMode,
    val top: @Composable (Boolean) -> Unit,
    val canvas: @Composable BoxScope.(WorkspaceVisit) -> Unit,
    val bottom: @Composable BoxWithConstraintsScope.(Boolean) -> Unit,
    val snackbar: SnackbarHostState? = null,
    val canShowWithoutFrame: Boolean = false,
    val keepSource: Boolean = false,
    val readyToTransition: Boolean = true,
    val identity: PreviewIdentity? = null
)

/** A frozen, already rendered frame. Its rectangles and painter use the same root coordinate space. */
internal class WorkspaceFrame(
    val image: Rect,
    val viewport: Rect,
    val anchor: CanvasAnchor,
    val selection: Rect? = null,
    val leases: List<ComparisonBitmapLease> = emptyList(),
    val paint: DrawScope.(Rect, Float) -> Unit
) {
    val display get() = CanvasDisplay(image)

    fun draw(scope: DrawScope, rect: Rect, alpha: Float, clip: Rect = viewport) = with(scope) {
        if (!rect.isEmpty && alpha > 0f) {
            clipRect(clip.left, clip.top, clip.right, clip.bottom) { paint(rect, alpha) }
        }
    }
}

private class BorrowedWorkspaceFrame(
    var frame: WorkspaceFrame,
    var identity: PreviewIdentity?,
    val borrowed: List<ComparisonBitmapLease>
) {
    fun release() = borrowed.forEach { it.release() }
}

internal class WorkspaceVisit(
    val mode: WorkspaceVisualMode,
    val fromMode: WorkspaceVisualMode?,
    source: WorkspaceFrame?
) {
    var source by mutableStateOf(source)
    val progress = Animatable(if (fromMode == null) 1f else 0f)
    var canvasMeasured by mutableStateOf(false)
    var topMeasured by mutableStateOf(false)
    var bottomMeasured by mutableStateOf(false)
    var imageReady by mutableStateOf(false)
    val interactive get() = progress.value == 1f
    var cropPaintsSource by mutableStateOf(false)
    var targetImage: Rect? = null
    var paintedImage: Rect? = null
    var viewport: Rect? = null
    var identity: PreviewIdentity? = null
    var record: (WorkspaceFrame) -> Unit = {}
    var recordPlaceholder: (WorkspaceFrame) -> Unit = {}
}

private data class Chrome(val slots: WorkspaceSlots, val alpha: Float)

internal data class WorkspaceVisualBounds(
    val mode: WorkspaceVisualMode,
    val progress: Float,
    val image: Rect?,
    val viewport: Rect?,
    val bottomHeight: Int
)

internal val WorkspaceVisualBoundsKey = SemanticsPropertyKey<() -> WorkspaceVisualBounds>("WorkspaceVisualBounds")
internal val LocalWorkspaceLayoutReady = staticCompositionLocalOf<(WorkspaceVisualMode) -> Boolean> { { true } }

private class WorkspaceScene {
    private var front: BorrowedWorkspaceFrame? = null
    private var outgoing: BorrowedWorkspaceFrame? = null
    private var cropSource: BorrowedWorkspaceFrame? = null
    private var current: WorkspaceVisit? = null
    var previousSlots: WorkspaceSlots? = null
    var chrome: List<Chrome> = emptyList()
    var top = 0
    var bottom by mutableIntStateOf(0)

    fun pinCropSource(): CanvasAnchor? {
        clearCropSource()
        val source = front ?: outgoing ?: return null
        cropSource = borrow(source.frame, source.identity)
        return cropSource?.frame?.anchor
    }

    fun clearCropSource() {
        cropSource?.release()
        cropSource = null
    }

    fun begin(slots: WorkspaceSlots): WorkspaceVisit {
        // The latest foreground draw already reflects the interrupted frame's position.
        if (front != null) {
            if (outgoing != null && current?.progress?.value == 0f) front?.release()
            else {
                outgoing?.release()
                outgoing = front
            }
            front = null
        }
        if (slots.mode == WorkspaceVisualMode.CROP) {
            cropSource?.let { source ->
                outgoing?.release()
                outgoing = source
                cropSource = null
            }
        }
        val stillSamePage = outgoing?.identity?.let { source ->
            slots.identity?.let { source.session == it.session && source.page == it.page } ?: true
        } ?: true
        if (!stillSamePage) settle()
        val visit = WorkspaceVisit(slots.mode, previousSlots?.mode, outgoing?.frame)
        visit.identity = slots.identity
        current = visit
        fun storeFrame(frame: WorkspaceFrame, ready: Boolean) {
            if (current !== visit) return
            visit.paintedImage = frame.image
            val old = front
            if (old != null && old.frame.leases == frame.leases) {
                old.frame = frame
                old.identity = visit.identity
            } else {
                borrow(frame, visit.identity)?.let {
                    front = it
                    old?.release()
                }
            }
            if (ready) visit.imageReady = true
        }
        visit.record = { storeFrame(it, true) }
        visit.recordPlaceholder = { storeFrame(it, false) }
        return visit
    }

    fun settle() {
        outgoing?.release()
        outgoing = null
    }

    fun dispose() {
        clearCropSource()
        settle()
        front?.release()
        front = null
    }

    private fun borrow(frame: WorkspaceFrame, identity: PreviewIdentity?): BorrowedWorkspaceFrame? {
        val acquired = frame.leases.filter { it.acquire() }
        if (acquired.size == frame.leases.size) return BorrowedWorkspaceFrame(frame, identity, acquired)
        acquired.forEach { it.release() }
        return null
    }
}

internal val LocalWorkspaceVisit = staticCompositionLocalOf<WorkspaceVisit> {
    error("Editor canvas must be inside its workspace host")
}

/** The scaffold and the three layout lanes keep their composition as callers change modes. */
internal class EditorWorkspaceHost {
    private val scene = WorkspaceScene()
    private val content = movableContentOf { slots: WorkspaceSlots -> WorkspaceShell(scene, slots) }

    @Composable
    operator fun invoke(slots: WorkspaceSlots) = content(slots)

    fun pinCropSource() = scene.pinCropSource()
    fun clearCropSource() = scene.clearCropSource()
    fun dispose() = scene.dispose()
}

@Composable
internal fun rememberEditorWorkspaceHost(): EditorWorkspaceHost {
    val host = remember { EditorWorkspaceHost() }
    DisposableEffect(host) { onDispose { host.dispose() } }
    return host
}

@Composable
private fun WorkspaceShell(scene: WorkspaceScene, slots: WorkspaceSlots) {
    val visit = remember(slots.mode) { scene.begin(slots) }
    val startTop = remember(visit) { scene.top }
    val startBottom = remember(visit) { scene.bottom }
    val old = remember(visit) { scene.chrome }
    val progress = visit.progress.value
    val layers = if (visit.interactive) listOf(Chrome(slots, 1f)) else
        old.map { it.copy(alpha = it.alpha * (1f - progress)) } + Chrome(slots, progress)
    SideEffect {
        scene.previousSlots = slots
        visit.identity = slots.identity
        // Record the current mixture so retargeting starts from the last visible chrome.
        scene.chrome = layers.filter { it.alpha > 0f }
    }
    val canShowWithoutFrame by rememberUpdatedState(slots.canShowWithoutFrame)
    val readyToTransition by rememberUpdatedState(slots.readyToTransition)
    val layoutReady = LocalWorkspaceLayoutReady.current
    LaunchedEffect(visit) {
        if (!visit.interactive) {
            snapshotFlow {
                visit.topMeasured && visit.bottomMeasured && visit.canvasMeasured && readyToTransition && layoutReady(visit.mode) &&
                    (visit.imageReady || canShowWithoutFrame)
            }.first { it }
            visit.progress.animateTo(1f, tween(260, easing = FastOutSlowInEasing))
        }
    }
    LaunchedEffect(visit, visit.interactive, slots.keepSource) {
        if (visit.interactive && !slots.keepSource) {
            visit.source = null
            scene.settle()
        }
    }
    val canvasTone = LocalCanvasTone.current.color
    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
        topBar = {
            WorkspaceChrome(layers, slots, startTop, progress, Alignment.TopStart,
                onTargetMeasured = { visit.topMeasured = true }, onHeight = { scene.top = it }) { layer, enabled ->
                layer.top(enabled)
            }
        }
    ) { inset ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(inset).consumeWindowInsets(inset)
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))) {
            val area = this
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().background(canvasTone)
                    .testTag("workspace-visual-canvas")
                    .semantics {
                        this[WorkspaceVisualBoundsKey] = {
                            val image = if (visit.progress.value == 0f) visit.source?.image ?: visit.paintedImage
                                else visit.paintedImage
                            WorkspaceVisualBounds(visit.mode, visit.progress.value, image, visit.viewport, scene.bottom)
                        }
                    }
                    .onGloballyPositioned {
                        val origin = it.positionInRoot()
                        visit.viewport = Rect(origin, Size(it.size.width.toFloat(), it.size.height.toFloat()))
                        if (it.size.width > 0 && it.size.height > 0) visit.canvasMeasured = true
                    }) {
                    val canvasScope = this
                    key(visit) {
                        CompositionLocalProvider(LocalWorkspaceVisit provides visit) { slots.canvas(canvasScope, visit) }
                    }
                    val source = visit.source
                    // Only the canvas uses a visual hold. The bars have their own slots in the shared layout.
                    if (source != null && !visit.interactive && !(visit.cropPaintsSource && progress > 0f)) {
                        Canvas(Modifier.matchParentSize().testTag("workspace-source-frame")) {
                            val viewport = visit.viewport ?: return@Canvas
                            val root = viewport.topLeft
                            if (progress == 0f) drawRect(canvasTone)
                            val clip = Rect(
                                minOf(viewport.left, source.viewport.left), minOf(viewport.top, source.viewport.top),
                                maxOf(viewport.right, source.viewport.right), maxOf(viewport.bottom, source.viewport.bottom)
                            )
                            translate(-root.x, -root.y) {
                                val target = visit.targetImage
                                val destination = if (target != null && visit.fromMode == WorkspaceVisualMode.CROP &&
                                    visit.mode == WorkspaceVisualMode.EDITOR) {
                                    val selection = source.selection?.let {
                                        val display = source.display
                                        Rect(display.normalized(it.topLeft), display.normalized(it.bottomRight))
                                    }
                                    val aligned = selection?.let { expandCropBounds(target, it) }
                                    if (aligned == null) source.image else
                                        rectBetween(source.image, CanvasDisplay.fit(aligned, source.image.width, source.image.height).image, progress)
                                } else if (target != null && visit.mode != WorkspaceVisualMode.CROP) {
                                    rectBetween(source.image, target, progress)
                                } else source.image
                                source.draw(this, destination, 1f - progress, clip)
                            }
                        }
                    }
                }
                WorkspaceChrome(layers, slots, startBottom, progress, Alignment.BottomStart,
                    onTargetMeasured = { visit.bottomMeasured = true }, onHeight = { scene.bottom = it },
                    modifier = Modifier.testTag("workspace-bottom")) { layer, enabled ->
                    layer.bottom(area, enabled)
                }
            }
            slots.snackbar?.let {
                SnackbarHost(it, Modifier.align(Alignment.BottomCenter).offset { IntOffset(0, -scene.bottom) }
                    .testTag("workspace-snackbar"))
            }
        }
    }
}

/** A visual-only copy of the last draw, remapped to a newly laid out viewport. */
internal fun WorkspaceFrame.reposition(image: Rect, viewport: Rect) =
    WorkspaceFrame(image, viewport, anchor, leases = leases, paint = paint)

@Composable
private fun WorkspaceChrome(
    layers: List<Chrome>,
    active: WorkspaceSlots,
    from: Int,
    progress: Float,
    alignment: Alignment,
    onTargetMeasured: () -> Unit,
    onHeight: (Int) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (WorkspaceSlots, Boolean) -> Unit
) {
    // Keep one instance of a mode when an interrupted animation reverses toward it.
    val grouped = layers.groupBy { it.slots.mode }
    val modes = grouped.keys.toList()
    Layout(
        modifier = modifier.fillMaxWidth().clipToBounds().background(MaterialTheme.colorScheme.surface)
            .onSizeChanged { onHeight(it.height) },
        content = {
            modes.forEach { mode ->
                val entries = grouped.getValue(mode)
                val isTarget = mode == active.mode
                val enabled = isTarget && progress == 1f
                val alpha = entries.sumOf { it.alpha.toDouble() }.toFloat().coerceIn(0f, 1f)
                key(mode) {
                    Box(Modifier.fillMaxWidth().workspaceChromeInteraction(enabled)
                        .workspaceChromeAlpha(alpha)) {
                        content(if (isTarget) active else entries.last().slots, enabled)
                    }
                }
            }
        }
    ) { children, constraints ->
        val measured = children.map { it.measure(constraints.copy(minHeight = 0)) }
        val goal = measured[modes.indexOf(active.mode)].height
        if (constraints.maxWidth > 0) onTargetMeasured()
        val height = if (progress == 1f) goal else
            (from + (goal - from) * progress).roundToInt().coerceIn(0, constraints.maxHeight)
        layout(constraints.maxWidth, height) {
            measured.forEach {
                val y = if (alignment == Alignment.BottomStart) height - it.height else 0
                it.placeRelative(0, y)
            }
        }
    }
}

private fun Modifier.workspaceChromeInteraction(enabled: Boolean): Modifier = if (enabled) this else
    semantics { hideFromAccessibility() }.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }

private fun Modifier.workspaceChromeAlpha(alpha: Float): Modifier =
    this.then(Modifier.graphicsLayer { this.alpha = alpha })
