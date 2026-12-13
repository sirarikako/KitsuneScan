package com.kitsunescan.feature.editor

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.ScanGlyph
import com.kitsunescan.core.designsystem.ScanIcon
import com.kitsunescan.core.designsystem.ScanSpacing
import kotlin.math.roundToInt

internal class OriginalPreviewState {
    var held by mutableStateOf(false)
    var pinned by mutableStateOf(false)

    fun isShowing(enabled: Boolean): Boolean = enabled && (held || pinned)
}

@Composable
internal fun ComparisonActions(
    sliding: Boolean,
    onToggleSlide: (Boolean) -> Unit,
    slideEnabled: Boolean,
    originalPreview: OriginalPreviewState,
    originalEnabled: Boolean,
    tagPrefix: String
) {
    val colors = MaterialTheme.colorScheme
    val showingOriginal = originalPreview.isShowing(originalEnabled)
    LaunchedEffect(originalEnabled) {
        if (!originalEnabled) originalPreview.pinned = false
    }
    IconToggleButton(
        checked = sliding,
        onCheckedChange = onToggleSlide,
        enabled = slideEnabled && !showingOriginal,
        colors = IconButtonDefaults.iconToggleButtonColors(
            checkedContainerColor = colors.primaryContainer,
            checkedContentColor = colors.onPrimaryContainer
        ),
        modifier = Modifier.size(ScanSpacing.touch).testTag("$tagPrefix-slide-toggle")
    ) {
        ScanGlyph(ScanIcon.COMPARE, stringResource(R.string.compare_slide))
    }

    val interactions = remember { MutableInteractionSource() }
    val description = stringResource(
        if (showingOriginal) R.string.compare_original_preview_on else R.string.compare_original_preview_off
    )
    IconButton(
        onClick = { originalPreview.pinned = !originalPreview.pinned },
        enabled = originalEnabled,
        interactionSource = interactions,
        colors = if (showingOriginal) {
            IconButtonDefaults.iconButtonColors(
                containerColor = colors.primaryContainer,
                contentColor = colors.onPrimaryContainer
            )
        } else {
            IconButtonDefaults.iconButtonColors()
        },
        modifier = Modifier.size(ScanSpacing.touch)
            .testTag("$tagPrefix-hold-original")
            .semantics { stateDescription = description }
            .pointerInput(originalEnabled, originalPreview) {
                if (!originalEnabled) return@pointerInput
                awaitEachGesture {
                    // Claim touch before IconButton can turn the release into an accessibility click.
                    val down = awaitFirstDown(pass = PointerEventPass.Initial)
                    down.consume()
                    val press = PressInteraction.Press(down.position)
                    interactions.tryEmit(press)
                    originalPreview.held = true
                    var released = false
                    try {
                        val up = waitForUpOrCancellation(PointerEventPass.Initial)
                        up?.consume()
                        released = up != null
                    } finally {
                        originalPreview.held = false
                        interactions.tryEmit(if (released) PressInteraction.Release(press) else PressInteraction.Cancel(press))
                    }
                }
            }
    ) {
        ScanGlyph(ScanIcon.PREVIEW_ORIGINAL, stringResource(R.string.compare_hold_original))
    }
}

@Composable
internal fun ComparisonPanel(
    maxHeight: Dp,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        Modifier.fillMaxWidth().heightIn(max = maxHeight),
        shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState())
                .padding(horizontal = ScanSpacing.grid, vertical = ScanSpacing.small),
            verticalArrangement = Arrangement.spacedBy(ScanSpacing.small),
            content = content
        )
    }
}

internal data class BrushViewport(
    val split: Float = .5f,
    val handleY: Float = .75f,
    val anchor: CanvasAnchor = CanvasAnchor()
)

internal val BrushViewportSaver = listSaver<BrushViewport, Float>(
    save = { listOf(1f, it.split, it.handleY, it.anchor.center.x, it.anchor.center.y, it.anchor.scale) },
    restore = {
        if (it.size == 6) BrushViewport(it[1], it[2], CanvasAnchor(Offset(it[3], it[4]), it[5]))
        else BrushViewport(split = it[0], handleY = it[1])
    }
)

@Composable
internal fun BoxScope.ComparisonHandle(
    canvas: Rect,
    page: Rect,
    viewport: MutableState<BrushViewport>,
    tag: String,
    enabled: Boolean = true,
    canStartDrag: () -> Boolean = { true }
) {
    val visible = page.intersect(canvas)
    if (visible.isEmpty) return
    val radius = with(LocalDensity.current) { (ScanSpacing.touch / 2).toPx() }
    val layout = ComparisonHandleLayout(canvas, page, visible, radius)
    val currentLayout by rememberUpdatedState(layout)
    val mayStart by rememberUpdatedState(canStartDrag)
    val description = stringResource(R.string.editor_compare_handle)
    Box(
        Modifier.align(Alignment.TopStart)
            .absoluteOffset { currentLayout.position(viewport.value) }
            .size(ScanSpacing.touch)
            .testTag(tag)
            .semantics {
                contentDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(viewport.value.split, 0f..1f)
                if (enabled) {
                    setProgress { value ->
                        viewport.value = viewport.value.copy(split = value.coerceIn(0f, 1f))
                        true
                    }
                } else {
                    disabled()
                }
            }
            .pointerInput(viewport, enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    if (!mayStart()) return@awaitEachGesture
                    // Consume the first down so the parent canvas cannot start a stroke or transform.
                    down.consume()
                    do {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (change.isConsumed) break
                        val delta = change.position - change.previousPosition
                        if (delta != Offset.Zero) viewport.value = currentLayout.drag(viewport.value, delta)
                        change.consume()
                    } while (change.pressed)
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer) {
            Row(Modifier.padding(2.dp)) {
                ScanGlyph(ScanIcon.PREVIOUS)
                ScanGlyph(ScanIcon.NEXT)
            }
        }
    }
}

private class ComparisonHandleLayout(
    private val canvas: Rect,
    private val page: Rect,
    private val visible: Rect,
    radius: Float
) {
    private val halfWidth = minOf(radius, canvas.width / 2)
    private val halfHeight = minOf(radius, canvas.height / 2)
    private val imageInset = minOf(halfHeight, visible.height / 2)
    private val top = (visible.top + imageInset).coerceIn(canvas.top + halfHeight, canvas.bottom - halfHeight)
    private val bottom = (visible.bottom - imageInset).coerceIn(top, canvas.bottom - halfHeight)

    private fun divider(split: Float) = page.left + page.width * split
    private fun centerY(fraction: Float) = (visible.top + visible.height * fraction).coerceIn(top, bottom)

    fun position(viewport: BrushViewport): IntOffset {
        val x = divider(viewport.split).coerceIn(canvas.left + halfWidth, canvas.right - halfWidth)
        return IntOffset((x - halfWidth).roundToInt(), (centerY(viewport.handleY) - halfHeight).roundToInt())
    }

    fun drag(viewport: BrushViewport, delta: Offset): BrushViewport {
        val split = if (delta.x == 0f) viewport.split else {
            // Start at the visible edge when the divider has been panned off-screen.
            val start = divider(viewport.split).coerceIn(visible.left, visible.right)
            ((start + delta.x - page.left) / page.width).coerceIn(0f, 1f)
        }
        val handleY = if (delta.y == 0f || bottom <= top) viewport.handleY else {
            val y = (centerY(viewport.handleY) + delta.y).coerceIn(top, bottom)
            ((y - visible.top) / visible.height).coerceIn(0f, 1f)
        }
        return viewport.copy(split = split, handleY = handleY)
    }
}

@Composable
internal fun ComparisonActionLabel(icon: ScanIcon, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ScanSpacing.small, Alignment.CenterHorizontally)) {
        ScanGlyph(icon)
        Text(text, textAlign = TextAlign.Center)
    }
}

internal fun workspaceComparisonFrame(
    layout: BrushLayout,
    origin: Offset,
    canvasSize: androidx.compose.ui.geometry.Size,
    anchor: CanvasAnchor,
    before: android.graphics.Bitmap,
    after: android.graphics.Bitmap?,
    split: Boolean,
    original: Boolean,
    patches: Collection<BrushPatch> = emptyList(),
    leases: List<com.kitsunescan.engine.ai.ComparisonBitmapLease> = emptyList(),
    edited: Boolean = false,
    resultPixels: PreviewPixels? = null
): WorkspaceFrame {
    val page = layout.resultPage
    val fraction = layout.splitFraction
    val content = WorkspaceContent(split = fraction.takeIf { split }, original = original, edited = edited)
    val detail = when {
        original -> before.width
        split -> minOf(before.width, after?.width ?: 0)
        else -> after?.width ?: 0
    }
    return WorkspaceFrame(page.translate(origin), Rect(origin, canvasSize), anchor,
        leases = leases, content = content, detail = detail,
        result = after?.let { WorkspaceResultRaster(it, patches) },
        resultPixels = resultPixels) { rect, alpha ->
        val x = rect.left + fraction * rect.width
        if (original || split) {
            val area = if (original) rect else Rect(rect.left, rect.top, x, rect.bottom)
            drawBrushPage(before, rect, area, alpha = alpha)
        }
        if (!original && after != null) {
            val area = if (split) Rect(x, rect.top, rect.right, rect.bottom) else rect
            drawBrushPage(after, rect, area, patches, alpha)
        }
        if (split) drawLine(Color.White.copy(alpha = alpha), Offset(x, rect.top), Offset(x, rect.bottom), 2.dp.toPx())
    }
}
