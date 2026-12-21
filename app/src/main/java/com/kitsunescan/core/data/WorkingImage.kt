package com.kitsunescan.core.data

import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Input headers and decoded working rasters have separate budgets. */
internal object WorkingImage {
    const val MAX_SOURCE_PIXELS = 64_000_000L
    const val MAX_PIXELS = 12_000_000L

    fun size(width: Int, height: Int, maxEdge: Int? = null, budget: Long = MAX_PIXELS): Pair<Int, Int> {
        require(width > 0 && height > 0 && budget > 0)
        val limit = minOf(MAX_PIXELS, budget)
        val scale = minOf(1.0, sqrt(limit.toDouble() / (width.toLong() * height)),
            maxEdge?.let { it.toDouble() / maxOf(width, height) } ?: 1.0)
        var w = (width * scale).roundToInt().coerceAtLeast(1)
        var h = (height * scale).roundToInt().coerceAtLeast(1)
        // Nearest rounding can exceed the limit. Clamp the long edge, including 1px panoramas.
        if (w.toLong() * h > limit) {
            if (w >= h) w = (limit / h).toInt() else h = (limit / w).toInt()
        }
        return w to h
    }
}

/** Also used when reading pre-cap revisions. Never rewrite their assets or physical mapping. */
internal fun GeometryRow.workingGrid(): GeometryRow {
    if (width.toLong() * height <= WorkingImage.MAX_PIXELS) return this
    val (w, h) = WorkingImage.size(width, height)
    return copy(width = w, height = h)
}
