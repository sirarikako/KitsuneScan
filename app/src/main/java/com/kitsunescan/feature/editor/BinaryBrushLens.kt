package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.core.graphics.createBitmap
import com.kitsunescan.engine.renderer.BrushReference
import kotlin.math.ceil
import kotlin.math.floor

/** The page and target are in canvas coordinates, before the shared lens transform. */
internal fun binaryLensWindow(
    page: Rect, target: Offset, lens: Size, magnification: Float, grid: IntSize
): IntRect {
    val halfWidth = lens.width / (2 * magnification)
    val halfHeight = lens.height / (2 * magnification)
    fun x(edge: Float) = ((edge - page.left) / page.width * grid.width).coerceIn(0f, grid.width.toFloat())
    fun y(edge: Float) = ((edge - page.top) / page.height * grid.height).coerceIn(0f, grid.height.toFloat())
    return IntRect(
        floor(x(target.x - halfWidth)).toInt(), floor(y(target.y - halfHeight)).toInt(),
        ceil(x(target.x + halfWidth)).toInt(), ceil(y(target.y + halfHeight)).toInt()
    )
}

/** One reusable, UI-thread-only buffer per displayed reference, allocated on the first stroke. */
internal class BinaryBrushLens(private val reference: BrushReference.Packed) {
    private val grid = IntSize(reference.data.width, reference.data.height)
    private var buffer: Bitmap? = null
    private var row = IntArray(0)
    private var previous: IntRect? = null

    internal fun decode(window: IntRect, lens: Size): Bitmap {
        // Allow for fractional edges. Even at a very small canvas scale the source window
        // can cover a whole page, so bound the allocation by the physical lens, not the page.
        val width = minOf(ceil(lens.width).toInt() + 2, grid.width, 1024)
        val height = minOf(ceil(lens.height).toInt() + 2, grid.height, 1024)
        val bitmap = buffer?.takeIf { it.width == width && it.height == height }
            ?: createBitmap(width, height, Bitmap.Config.RGB_565).also {
                buffer = it
                row = IntArray(width)
                previous = null
            }
        if (window == previous) return bitmap
        val w = minOf(width, window.width)
        val h = minOf(height, window.height)
        // Sample pixel centers only when the window exceeds the lens resolution.
        // At native scale and above every source pixel is copied exactly once.
        for (y in 0 until h) {
            val sy = window.top + ((y + .5) * window.height / h).toInt()
            if (w == window.width) {
                for (x in 0 until w) row[x] = reference.nativePixel(window.left + x, sy)
            } else {
                for (x in 0 until w) {
                    val sx = window.left + ((x + .5) * window.width / w).toInt()
                    row[x] = reference.nativePixel(sx, sy)
                }
            }
            bitmap.setPixels(row, 0, w, 0, y, w, 1)
        }
        previous = window
        return bitmap
    }

    fun draw(scope: DrawScope, page: Rect, target: Offset, magnification: Float) = with(scope) {
        if (page.isEmpty || size.isEmpty()) return@with
        val window = binaryLensWindow(page, target, size, magnification, grid)
        if (window.isEmpty) return@with
        val bitmap = decode(window, size)
        // Draw at the clipped window's real origin. Centering the crop would shift edge strokes.
        withTransform({
            translate(page.left, page.top)
            scale(page.width / grid.width, page.height / grid.height, pivot = Offset.Zero)
        }) {
            drawImage(bitmap.asImageBitmap(),
                srcSize = IntSize(minOf(bitmap.width, window.width), minOf(bitmap.height, window.height)),
                dstOffset = window.topLeft, dstSize = window.size, filterQuality = FilterQuality.None)
        }
    }
}
