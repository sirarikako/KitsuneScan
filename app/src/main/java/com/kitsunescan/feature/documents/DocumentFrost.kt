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
import kotlin.math.roundToInt

// Keep one small, static blurred layer per viewport. The source is the square home illustration.
private const val LayerSize = 256
private class Viewport {
    var coordinates: LayoutCoordinates? = null
    var size by mutableStateOf(IntSize.Zero)
}

private class Frost(val layer: RenderNode, val viewport: Viewport)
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
        if (style.radius == 0) null else artwork?.let {
            val node = RenderNode("Document artwork")
            node.setPosition(0, 0, LayerSize, LayerSize)
            val radius = style.radius.toFloat()
            node.setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.DECAL))
            val canvas = node.beginRecording()
            try {
                canvas.drawBitmap(it.asAndroidBitmap(), null, Rect(0, 0, LayerSize, LayerSize),
                    Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 89 })
            } finally {
                node.endRecording()
            }
            Frost(node, viewport)
        }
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
        // Mask the sharp artwork before drawing the matching crop underneath the card tint.
        drawRect(surface)
        withTransform({
            translate((viewport.width - side) / 2f - offset.x, (viewport.height - side) / 2f - offset.y)
            scale(side.toFloat() / LayerSize, side.toFloat() / LayerSize, Offset.Zero)
        }) {
            drawIntoCanvas { it.nativeCanvas.drawRenderNode(frost.layer) }
        }
    }
}
