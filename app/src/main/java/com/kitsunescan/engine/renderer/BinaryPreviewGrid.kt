package com.kitsunescan.engine.renderer

import com.kitsunescan.restoration.BinaryReference

/** Pixel-center footprint reduction preserves KBR1's thin ink and never allocates a full ARGB grid. */
internal object BinaryPreviewGrid {
    private fun boundary(edge: Int, source: Int, target: Int): Int =
        ((2L * edge * source + target - 1) / (2L * target)).toInt()

    fun isBlack(reference: BinaryReference, x: Int, y: Int, width: Int, height: Int): Boolean {
        require(width in 1..reference.width && height in 1..reference.height)
        require(x in 0 until width && y in 0 until height)
        val left = boundary(x, reference.width, width)
        val right = boundary(x + 1, reference.width, width)
        val top = boundary(y, reference.height, height)
        val bottom = boundary(y + 1, reference.height, height)
        for (sy in top until bottom) for (sx in left until right) {
            if (reference.isBlack(sx, sy)) return true
        }
        return false
    }
}
