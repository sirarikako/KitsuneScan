package com.kitsunescan.feature.documents

import android.graphics.BlendMode
import android.graphics.BlendModeColorFilter
import android.graphics.ColorMatrixColorFilter
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.Shader
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.kitsunescan.core.designsystem.CardFrost
import kotlin.math.roundToInt

private const val ArtworkAlpha = .35f
private const val RadiusReference = 256f
// Reserve one alpha step for the silhouette at 0% and subtract it from the final foreground.
private const val MaskFloor = 1f / 255f

// Placement belongs to the backdrop, even before artwork arrives or while frost is disabled.
private class FrostViewport {
    var coordinates: LayoutCoordinates? = null
}

private class Frost(val artwork: ImageBitmap, val style: CardFrost, val viewport: FrostViewport) {
    var generation by mutableIntStateOf(0)
}

private val LocalFrost = staticCompositionLocalOf<Frost?> { null }
internal val LocalDocumentArtwork = compositionLocalOf<ImageBitmap?> { null }
internal val LocalCardOpacity = compositionLocalOf { CardFrost().alpha }

@Composable
internal fun DocumentBackdrop(
    artwork: ImageBitmap?, style: CardFrost, modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val viewport = remember { FrostViewport() }
    val frost = remember(artwork, style, viewport) {
        if (artwork == null || style.radius == 0 || style.opacity == 100) null else Frost(artwork, style, viewport)
    }
    if (frost != null) {
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { frost.generation++ }
    }
    Box(Modifier.fillMaxSize().onPlaced { viewport.coordinates = it }) {
        if (artwork != null) {
            Image(artwork, contentDescription = null,
                modifier = modifier.align(Alignment.Center).fillMaxWidth(.95f).fillMaxHeight(),
                contentScale = ContentScale.Fit, alpha = ArtworkAlpha)
        }
        val alpha = if (frost == null) style.alpha else style.alpha.coerceAtLeast(MaskFloor)
        CompositionLocalProvider(LocalFrost provides frost, LocalCardOpacity provides alpha) { content() }
    }
}

private fun alphaFilter(scale: Float, bias: Float = 0f) = ColorMatrixColorFilter(floatArrayOf(
    1f, 0f, 0f, 0f, 0f,
    0f, 1f, 0f, 0f, 0f,
    0f, 0f, 1f, 0f, 0f,
    0f, 0f, 0f, scale, bias
))

// The list is the only dynamic input. Its pixels already include platform stretch and item
// animations. The bitmap input uses viewport coordinates and never inherits those transforms.
private fun Frost.maskedEffect(bounds: Rect, surface: Int): RenderEffect {
    val image = RenderEffect.createBitmapEffect(artwork.asAndroidBitmap(), null, bounds)
    val radius = style.radius * bounds.width() / RadiusReference
    val blurred = RenderEffect.createBlurEffect(radius, radius, image, Shader.TileMode.DECAL)
    val faded = RenderEffect.createColorFilterEffect(alphaFilter(ArtworkAlpha), blurred)
    val background = RenderEffect.createColorFilterEffect(
        BlendModeColorFilter(surface, BlendMode.DST_OVER), faded
    )
    // A normal card has at least its tint alpha. Opaque thumbnails and selected cards cover
    // the backdrop, while fully transparent gaps leave the original sharp illustration visible.
    val mask = RenderEffect.createColorFilterEffect(alphaFilter(1f / style.alpha.coerceAtLeast(MaskFloor)))
    val masked = RenderEffect.createBlendModeEffect(mask, background, BlendMode.SRC_IN)
    val foreground = if (style.opacity == 0) {
        val gain = 1f / (1f - MaskFloor)
        RenderEffect.createColorFilterEffect(alphaFilter(gain, -gain))
    } else RenderEffect.createOffsetEffect(0f, 0f)
    return RenderEffect.createBlendModeEffect(masked, foreground, BlendMode.SRC_OVER)
}

@Composable
internal fun Modifier.frostMask(): Modifier {
    val frost = LocalFrost.current ?: return this
    val surface = MaterialTheme.colorScheme.surface.toArgb()
    var bounds by remember { mutableStateOf<Rect?>(null) }
    val effect = remember(frost, bounds, surface, frost.generation) {
        bounds?.let { frost.maskedEffect(it, surface).asComposeRenderEffect() }
    }
    // Attach outside the lazy container's overscroll node. Only viewport/layout changes
    // update the fixed image rect, never individual item positions or scroll offsets.
    return onGloballyPositioned { list ->
        val viewport = frost.viewport.coordinates?.takeIf { it.isAttached } ?: return@onGloballyPositioned
        val origin = list.localPositionOf(viewport, Offset.Zero)
        val size = viewport.size
        val side = minOf((size.width * .95f).roundToInt(), size.height)
        if (side <= 0) {
            bounds = null
        } else {
            val left = (origin.x + (size.width - side) / 2f).roundToInt()
            val top = (origin.y + (size.height - side) / 2f).roundToInt()
            bounds = Rect(left, top, left + side, top + side)
        }
    }.graphicsLayer { renderEffect = effect }
}
