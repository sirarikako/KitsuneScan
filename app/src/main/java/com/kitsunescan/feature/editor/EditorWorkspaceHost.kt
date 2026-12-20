package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import androidx.compose.animation.core.Animatable
import com.kitsunescan.core.designsystem.ScanMotion
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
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
import androidx.compose.ui.layout.onVisibilityChanged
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
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

internal class EditorSnackbar(override val message: String, val onShown: () -> Unit) : SnackbarVisuals {
    override val actionLabel: String? = null
    override val withDismissAction = true
    override val duration = SnackbarDuration.Short
}

@Composable
internal fun EditorSnackbarHost(state: SnackbarHostState, modifier: Modifier = Modifier) {
    SnackbarHost(state, modifier) { data ->
        Snackbar(data, Modifier.onVisibilityChanged(minFractionVisible = 0.5f) { visible ->
            if (visible) (data.visuals as? EditorSnackbar)?.onShown?.invoke()
        })
    }
}

internal enum class WorkspaceVisualMode { EDITOR, CROP, COMPARE, BRUSH }

internal class WorkspaceSlots(
    val mode: WorkspaceVisualMode,
    val top: @Composable (Boolean) -> Unit,
    val canvas: @Composable BoxScope.(WorkspaceVisit) -> Unit,
    val bottom: @Composable BoxWithConstraintsScope.(Boolean) -> Unit,
    val canShowWithoutFrame: Boolean = false,
    val keepSource: Boolean = false,
    val readyToTransition: Boolean = true,
    val identity: PreviewIdentity? = null,
    val onDraw: ((WorkspaceVisit, Int) -> Unit)? = null
)

/** A borrowed visual can be replayed after its composing screen has gone away. */
internal data class WorkspaceLayer(
    val image: Rect,
    val clip: Rect,
    val alpha: Float,
    val leases: List<ComparisonBitmapLease>,
    val paint: DrawScope.(Rect, Float) -> Unit
)

internal data class WorkspaceContent(
    val split: Float? = null,
    val original: Boolean = false,
    val edited: Boolean = false
)

/** Read-only result raster for recomposing a comparison while its replacement loads. */
internal data class WorkspaceResultRaster(val bitmap: Bitmap, val patches: Collection<BrushPatch>)

internal data class WorkspaceFrame(
    val image: Rect,
    val viewport: Rect,
    val anchor: CanvasAnchor,
    val layers: List<WorkspaceLayer>,
    val identity: PreviewIdentity? = null,
    val content: WorkspaceContent = WorkspaceContent(),
    val detail: Int = 0,
    val crop: CropFrameMapping? = null,
    val result: WorkspaceResultRaster? = null,
    val rasterId: Int? = null
) {
    constructor(
        image: Rect,
        viewport: Rect,
        anchor: CanvasAnchor,
        leases: List<ComparisonBitmapLease> = emptyList(),
        content: WorkspaceContent = WorkspaceContent(),
        detail: Int = 0,
        crop: CropFrameMapping? = null,
        result: WorkspaceResultRaster? = null,
        paint: DrawScope.(Rect, Float) -> Unit
    ) : this(image, viewport, anchor, listOf(WorkspaceLayer(image, viewport, 1f, leases, paint)),
        content = content, detail = detail, crop = crop, result = result)

    val leases get() = layers.flatMap { it.leases }.distinct()
    val display get() = CanvasDisplay(image)

    fun reposition(bounds: Rect, visible: Rect, opacity: Float = 1f): WorkspaceFrame {
        val destination = CanvasDisplay(bounds)
        fun map(rect: Rect) = Rect(destination.screen(display.normalized(rect.topLeft)),
            destination.screen(display.normalized(rect.bottomRight)))
        return copy(image = bounds, viewport = visible, layers = layers.mapNotNull { layer ->
            val alpha = layer.alpha * opacity
            // Drop contributions below one channel step so repeated retargeting retires old layers.
            if (alpha < 1f / 255f) null else layer.copy(
                image = if (layer.image == image) bounds else map(layer.image),
                clip = if (layer.clip == viewport) visible else map(layer.clip).intersect(visible),
                alpha = alpha
            )
        })
    }

    fun draw(scope: DrawScope) = with(scope) {
        for (layer in layers) {
            val clip = layer.clip
            if (!layer.image.isEmpty && !clip.isEmpty) {
                clipRect(clip.left, clip.top, clip.right, clip.bottom) { layer.paint(this, layer.image, layer.alpha) }
            }
        }
    }
}

private class BorrowedWorkspaceFrame(
    var frame: WorkspaceFrame,
    val borrowed: List<ComparisonBitmapLease>
)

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
    private var sourceUse by mutableStateOf(SourceUse.WAITING)
    val prefersSourceDetail get() = sourceUse == SourceUse.DETAIL
    val canReleaseSource get() = sourceUse == SourceUse.FINISHED
    var navigation by mutableStateOf<EditorImageMotion?>(null)
    var paintedImage: Rect? = null
    var paintedIdentity: PreviewIdentity? = null
    var paintedRasterId: Int? = null
    // The native raster may differ from the overview that authorized this draw.
    var paintedOverview: WeakReference<Bitmap>? = null
    var paintedDetail = 0
    var paintedLayers = 0
    var viewport: Rect? = null
    var identity: PreviewIdentity? = null
    var recordVisible: (WorkspaceFrame) -> Unit = {}
    var onCanvasDraw: (() -> Unit)? = null

    fun detach() {
        source = null
        recordVisible = {}
        onCanvasDraw = null
    }

    fun clearPaintedFrame() {
        paintedImage = null
        paintedIdentity = null
        paintedRasterId = null
        paintedOverview = null
        paintedDetail = 0
        paintedLayers = 0
    }

    private fun handoff(outgoing: WorkspaceFrame, target: WorkspaceFrame): CanvasHandoff {
        if (mode == WorkspaceVisualMode.CROP || fromMode == WorkspaceVisualMode.CROP ||
            !outgoing.identity.sharesGridWith(target.identity)) return CanvasHandoff.GEOMETRY
        return if (outgoing.identity == target.identity && outgoing.content == target.content)
            CanvasHandoff.CONTINUOUS else CanvasHandoff.REPLACE
    }

    /** Draw and record the same layer list. Only geometry handoffs can present two pages. */
    fun present(scope: DrawScope, frame: WorkspaceFrame, ready: Boolean = true,
        cropReturn: CropReturn? = null, entrySelection: Rect? = null, guides: WorkspaceFrame? = null,
        recordForTransition: Boolean = true) {
        if (frame.image.isEmpty || frame.viewport.isEmpty) return
        val target = if (ready) frame.copy(identity = identity) else frame
        val outgoing = source
        val strategy = outgoing?.let { handoff(it, target) }
        val progress = progress.value
        val preserveDetail = ready && outgoing != null && strategy == CanvasHandoff.CONTINUOUS && !target.content.edited &&
            target.anchor.scale > 0f && outgoing.detail > target.detail
        val visible = when {
            outgoing != null && progress == 0f -> outgoing
            outgoing != null && preserveDetail ->
                outgoing.reposition(target.image, target.viewport).copy(anchor = target.anchor)
            ready && outgoing != null && strategy == CanvasHandoff.GEOMETRY && progress < 1f -> {
                val mappedCrop = cropReturn?.selection(outgoing.crop)?.let { expandCropBounds(target.image, it) }
                val bounds = entrySelection ?: mappedCrop?.let {
                    CanvasDisplay.fit(it, outgoing.image.width, outgoing.image.height).image
                } ?: outgoing.image
                val leaving = outgoing.reposition(bounds, target.viewport, 1f - progress)
                target.copy(layers = target.layers + leaving.layers + guides?.layers.orEmpty())
            }
            guides != null -> target.copy(layers = target.layers + guides.layers)
            else -> target
        }
        val motion = navigation
        if (recordForTransition || motion?.entering == true) motion?.capture(visible)
        if (motion?.moving != true) with(scope) {
            translate(-frame.viewport.left, -frame.viewport.top) { visible.draw(this) }
        }
        paintedIdentity = visible.identity
        paintedRasterId = visible.rasterId
        paintedImage = visible.image
        paintedDetail = visible.detail
        paintedLayers = visible.layers.size
        if (recordForTransition) recordVisible(visible)
        sourceUse = when {
            preserveDetail -> SourceUse.DETAIL
            ready && progress == 1f -> SourceUse.FINISHED
            else -> SourceUse.WAITING
        }
        if (ready) imageReady = true
    }
}

private enum class CanvasHandoff { CONTINUOUS, REPLACE, GEOMETRY }
private enum class SourceUse { WAITING, DETAIL, FINISHED }

private fun PreviewIdentity?.sharesGridWith(other: PreviewIdentity?) =
    this != null && other != null && session == other.session && page == other.page && geometry == other.geometry

private data class Chrome(val slots: WorkspaceSlots, val alpha: Float)

internal data class WorkspaceVisualBounds(
    val mode: WorkspaceVisualMode,
    val progress: Float,
    val image: Rect?,
    val viewport: Rect?,
    val bottomHeight: Int,
    val detail: Int,
    val layers: Int,
    val hasOutgoingChrome: Boolean,
    val hasOutgoingFrame: Boolean
)

internal val WorkspaceVisualBoundsKey = SemanticsPropertyKey<() -> WorkspaceVisualBounds>("WorkspaceVisualBounds")
internal val LocalWorkspaceLayoutReady = staticCompositionLocalOf<(WorkspaceVisualMode) -> Boolean> { { true } }

private class WorkspaceScene {
    private var front: BorrowedWorkspaceFrame? = null
    private var outgoing: BorrowedWorkspaceFrame? = null
    private var cropSource: BorrowedWorkspaceFrame? = null
    private var current: WorkspaceVisit? = null
    // Several recorded frames can refer to a lease after its producer retired it.
    // Share the already acquired reader until the last recorded reference is gone.
    private val readers = mutableMapOf<ComparisonBitmapLease, Int>()
    var previousMode: WorkspaceVisualMode? = null
    var chrome: List<Chrome> = emptyList()
    var top = 0
    var bottom by mutableIntStateOf(0)

    fun pageFrame(identity: PreviewIdentity, overview: Bitmap): WorkspaceFrame? {
        val visit = current ?: return null
        if (visit.mode != WorkspaceVisualMode.EDITOR || !visit.interactive ||
            visit.paintedIdentity != identity || visit.paintedOverview?.get() !== overview) return null
        return front?.frame?.takeIf {
            it.identity == identity && it.leases.isEmpty()
        }
    }

    fun forgetPageFrame(session: String) {
        if (front?.frame?.identity?.session == session) {
            release(front)
            front = null
        }
        if (outgoing?.frame?.identity?.session == session) settle()
    }

    fun pinCropSource(): CanvasAnchor? {
        clearCropSource()
        val source = front ?: outgoing ?: return null
        cropSource = borrow(source.frame)
        return cropSource?.frame?.anchor
    }

    fun clearCropSource() {
        release(cropSource)
        cropSource = null
    }

    fun begin(slots: WorkspaceSlots): WorkspaceVisit {
        if (front != null) {
            release(outgoing)
            outgoing = front
            front = null
        }
        if (slots.mode == WorkspaceVisualMode.CROP) {
            cropSource?.let { source ->
                release(outgoing)
                outgoing = source
                cropSource = null
            }
        }
        val stillSamePage = outgoing?.frame?.identity?.let { source ->
            slots.identity?.let { source.session == it.session && source.page == it.page } ?: true
        } ?: true
        if (!stillSamePage) settle()
        val visit = WorkspaceVisit(slots.mode, previousMode, outgoing?.frame)
        visit.identity = slots.identity
        current = visit
        visit.recordVisible = record@ { frame ->
            if (current !== visit) return@record
            val old = front
            if (old != null && old.borrowed == frame.leases) {
                old.frame = frame
            } else {
                borrow(frame)?.let {
                    front = it
                    release(old)
                }
            }
        }
        return visit
    }

    fun settle(visit: WorkspaceVisit? = current) {
        if (current !== visit) return
        visit?.source = null
        release(outgoing)
        outgoing = null
    }

    fun dispose() {
        clearCropSource()
        settle()
        release(front)
        front = null
        current?.detach()
        current = null
        previousMode = null
        chrome = emptyList()
    }

    private fun borrow(frame: WorkspaceFrame): BorrowedWorkspaceFrame? {
        val borrowed = mutableListOf<ComparisonBitmapLease>()
        for (lease in frame.leases) {
            val count = readers[lease]
            if (count == null && !lease.acquire()) {
                borrowed.forEach(::releaseReader)
                return null
            }
            readers[lease] = (count ?: 0) + 1
            borrowed += lease
        }
        return BorrowedWorkspaceFrame(frame, borrowed)
    }

    private fun release(frame: BorrowedWorkspaceFrame?) {
        frame?.borrowed?.forEach(::releaseReader)
    }

    private fun releaseReader(lease: ComparisonBitmapLease) {
        val count = readers.getValue(lease)
        if (count == 1) {
            readers.remove(lease)
            lease.release()
        } else readers[lease] = count - 1
    }
}

internal val LocalWorkspaceVisit = staticCompositionLocalOf<WorkspaceVisit> {
    error("Editor canvas must be inside its workspace host")
}

/** The scaffold and the three layout lanes keep their composition as callers change modes. */
internal class EditorWorkspaceHost(snackbar: SnackbarHostState) {
    private val scene = WorkspaceScene()
    private val content = movableContentOf { slots: WorkspaceSlots -> WorkspaceShell(scene, slots, snackbar) }

    @Composable
    operator fun invoke(slots: WorkspaceSlots) = content(slots)

    fun pageFrame(identity: PreviewIdentity, overview: Bitmap) = scene.pageFrame(identity, overview)
    fun forgetPageFrame(session: String) = scene.forgetPageFrame(session)
    fun pinCropSource() = scene.pinCropSource()
    fun clearCropSource() = scene.clearCropSource()
    fun dispose() = scene.dispose()
}

@Composable
internal fun rememberEditorWorkspaceHost(snackbar: SnackbarHostState): EditorWorkspaceHost {
    val host = remember(snackbar) { EditorWorkspaceHost(snackbar) }
    DisposableEffect(host) { onDispose { host.dispose() } }
    return host
}

@Composable
private fun WorkspaceShell(scene: WorkspaceScene, slots: WorkspaceSlots, snackbar: SnackbarHostState) {
    val visit = remember(slots.mode) { scene.begin(slots) }
    DisposableEffect(visit) { onDispose { visit.detach() } }
    val startTop = remember(visit) { scene.top }
    val startBottom = remember(visit) { scene.bottom }
    var outgoingChrome by remember(visit) { mutableStateOf(scene.chrome) }
    val progress = visit.progress.value
    val slideBottomTools = when (visit.fromMode) {
        WorkspaceVisualMode.EDITOR -> slots.mode == WorkspaceVisualMode.CROP || slots.mode == WorkspaceVisualMode.BRUSH
        WorkspaceVisualMode.CROP, WorkspaceVisualMode.BRUSH -> slots.mode == WorkspaceVisualMode.EDITOR
        else -> false
    }
    val layers = if (visit.interactive) listOf(Chrome(slots, 1f)) else
        outgoingChrome.map { it.copy(alpha = it.alpha * (1f - progress)) } + Chrome(slots, progress)
    val motion = LocalEditorMotion.current
    SideEffect {
        visit.navigation = motion.takeIf { visit.mode == WorkspaceVisualMode.EDITOR }
        scene.previousMode = slots.mode
        if (visit.interactive && outgoingChrome.isNotEmpty()) outgoingChrome = emptyList()
        visit.identity = slots.identity
        visit.onCanvasDraw = slots.onDraw?.let { observe -> { observe(visit, scene.bottom) } }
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
            visit.progress.animateTo(1f, tween(ScanMotion.workspaceMillis, easing = ScanMotion.workspaceEasing))
        }
    }
    LaunchedEffect(visit, visit.canReleaseSource, slots.keepSource) {
        if (visit.canReleaseSource && !slots.keepSource) {
            scene.settle(visit)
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
                            WorkspaceVisualBounds(visit.mode, visit.progress.value, visit.paintedImage, visit.viewport,
                                scene.bottom, visit.paintedDetail, visit.paintedLayers,
                                outgoingChrome.isNotEmpty(), visit.source != null)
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

                }
                WorkspaceChrome(layers, slots, startBottom, progress, Alignment.BottomStart,
                    slideTools = slideBottomTools,
                    onTargetMeasured = { visit.bottomMeasured = true }, onHeight = { scene.bottom = it },
                    modifier = Modifier.testTag("workspace-bottom")) { layer, enabled ->
                    layer.bottom(area, enabled)
                }
            }
            EditorSnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).offset { IntOffset(0, -scene.bottom) }
                .testTag("workspace-snackbar"))
        }
    }
}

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
    slideTools: Boolean = false,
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
                val layerAlpha = entries.sumOf { it.alpha.toDouble() }.toFloat().coerceIn(0f, 1f)
                key(mode) {
                    Box(Modifier.fillMaxWidth().workspaceChromeInteraction(enabled)
                        .graphicsLayer {
                            alpha = layerAlpha
                            // The grouped opacity already includes the visible mix on reversal.
                            // Move only the painted tools, never the measured bar or the canvas.
                            translationY = if (slideTools) ScanMotion.workspaceToolTravel.toPx() * (1f - layerAlpha) else 0f
                        }) {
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
