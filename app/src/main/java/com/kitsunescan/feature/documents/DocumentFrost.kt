package com.kitsunescan.feature.documents

import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.ContentScale
import com.kitsunescan.core.designsystem.CardFrost
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlin.math.roundToInt

// Keep one small, static blurred layer per viewport. The source is the square home illustration.
private const val LayerSize = 256
private class Viewport {
    var coordinates: LayoutCoordinates? = null
    var size by mutableStateOf(IntSize.Zero)
}

internal class FrostLayer(private val artwork: ImageBitmap, radius: Int) {
    private val node = RenderNode("Document artwork").apply {
        setPosition(0, 0, LayerSize, LayerSize)
        setRenderEffect(RenderEffect.createBlurEffect(radius.toFloat(), radius.toFloat(), Shader.TileMode.DECAL))
    }

    // HWUI may discard the display list while the Compose tree stays alive.
    fun recordedNode(): RenderNode {
        if (!node.hasDisplayList()) {
            val canvas = node.beginRecording()
            try {
                canvas.drawBitmap(artwork.asAndroidBitmap(), null, Rect(0, 0, LayerSize, LayerSize),
                    Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 89 })
            } finally {
                node.endRecording()
            }
        }
        return node
    }
}

private class Frost(val layer: FrostLayer, val viewport: Viewport) {
    var resumeCount by mutableIntStateOf(0)
}
private val LocalFrost = staticCompositionLocalOf<Frost?> { null }

internal val LocalDocumentArtwork = compositionLocalOf<ImageBitmap?> { null }
internal val LocalCardOpacity = compositionLocalOf { CardFrost().alpha }

@Composable
internal fun DocumentBackdrop(
    artwork: ImageBitmap?, style: CardFrost, modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val viewport = remember { Viewport() }
    val frost = remember(artwork, style.radius) {
        if (style.radius == 0 || artwork == null) null else Frost(FrostLayer(artwork, style.radius), viewport)
    }
    if (frost != null) {
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { frost.resumeCount++ }
    }
    Box(Modifier.fillMaxSize().onPlaced {
        viewport.coordinates = it
        viewport.size = it.size
    }) {
        if (artwork != null) {
            Image(artwork, contentDescription = null,
                modifier = modifier.align(Alignment.Center).fillMaxWidth(.95f).fillMaxHeight(),
                contentScale = ContentScale.Fit, alpha = .35f)
        }
        CompositionLocalProvider(LocalFrost provides frost, LocalCardOpacity provides style.alpha) { content() }
    }
}

@Composable
internal fun Modifier.frostedDocument(enabled: Boolean): Modifier {
    val frost = LocalFrost.current
    if (!enabled || frost == null) return this
    val surface = MaterialTheme.colorScheme.surface
    // Read only in drawing, so scrolling does not recompose the card or its thumbnail.
    var origin by remember(frost.viewport) { mutableStateOf<Offset?>(null) }
    return onGloballyPositioned { card ->
        origin = frost.viewport.coordinates?.takeIf { it.isAttached }?.localPositionOf(card, Offset.Zero)
    }.clip(MaterialTheme.shapes.medium).drawBehind {
        val offset = origin ?: return@drawBehind
        val viewport = frost.viewport.size
        val side = minOf((viewport.width * .95f).roundToInt(), viewport.height)
        if (side <= 0 || !drawContext.canvas.nativeCanvas.isHardwareAccelerated) return@drawBehind
        // Invalidate retained card draws on resume even when layout and preferences are unchanged.
        frost.resumeCount
        val layer = frost.layer.recordedNode()
        if (!layer.hasDisplayList()) return@drawBehind
        // Mask the sharp artwork before drawing the matching crop underneath the card tint.
        drawRect(surface)
        withTransform({
            translate((viewport.width - side) / 2f - offset.x, (viewport.height - side) / 2f - offset.y)
            scale(side.toFloat() / LayerSize, side.toFloat() / LayerSize, Offset.Zero)
        }) {
            drawIntoCanvas { it.nativeCanvas.drawRenderNode(layer) }
        }
    }
}
