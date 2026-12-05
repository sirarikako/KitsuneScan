package com.kitsunescan.engine.renderer

import com.kitsunescan.core.data.MaskRow
import java.util.Locale
import java.util.UUID

/**
 * Normalized rectangle in L1 geometry coordinates ([0, 1] × [0, 1]) used by L3 region recovery masks.
 *
 * Restored pixels inside each rectangle come from the aligned L1 geometry baseline without re-running AI.
 */
data class MaskRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    init {
        require(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite()) {
            "Mask rectangle coordinates must be finite"
        }
        require(left in 0f..1f && top in 0f..1f && right in 0f..1f && bottom in 0f..1f) {
            "Mask rectangle coordinates must be in [0, 1]"
        }
        require(left < right && top < bottom) {
            "Mask rectangle must have positive width and height"
        }
    }

    val width: Float get() = right - left
    val height: Float get() = bottom - top

    fun contains(x: Float, y: Float): Boolean = x in left..right && y in top..bottom

    /** Corner coordinates in TL, TR, BR, BL order. */
    fun corners(): List<Pair<Float, Float>> = listOf(
        left to top,
        right to top,
        right to bottom,
        left to bottom
    )

    fun move(dx: Float, dy: Float): MaskRect {
        if (!dx.isFinite() || !dy.isFinite()) return this
        val w = width
        val h = height
        val newLeft = (left + dx).coerceIn(0f, (1f - w).coerceAtLeast(0f))
        val newTop = (top + dy).coerceIn(0f, (1f - h).coerceAtLeast(0f))
        return MaskRect(
            left = newLeft,
            top = newTop,
            right = (newLeft + w).coerceAtMost(1f),
            bottom = (newTop + h).coerceAtMost(1f)
        )
    }

    /**
     * Resize a corner in TL(0), TR(1), BR(2), BL(3) order while preserving [MIN_SPAN] bounds.
     */
    fun resizeCorner(corner: Int, x: Float, y: Float, minSpan: Float = MIN_SPAN): MaskRect {
        require(corner in 0..3) { "Invalid corner index: $corner" }
        if (!x.isFinite() || !y.isFinite()) return this
        val span = minSpan.coerceIn(0.01f, 0.5f)
        val west = corner == 0 || corner == 3
        val north = corner == 0 || corner == 1
        val newLeft = if (west) x.coerceIn(0f, (right - span).coerceAtLeast(0f)) else left
        val newRight = if (west) right else x.coerceIn((left + span).coerceAtMost(1f), 1f)
        val newTop = if (north) y.coerceIn(0f, (bottom - span).coerceAtLeast(0f)) else top
        val newBottom = if (north) bottom else y.coerceIn((top + span).coerceAtMost(1f), 1f)
        return MaskRect(newLeft, newTop, newRight, newBottom)
    }

    companion object {
        const val MIN_SPAN: Float = 0.04f
    }
}

/**
 * Pure-Kotlin serializer and parser for [MaskRow.regionsJson] (`[[left,top,right,bottom],...]`),
 * matching the exact JSON array structure consumed by [PageRenderer].
 */
object MaskRegions {
    private const val DEFAULT_WIDTH = 0.36f
    private const val DEFAULT_HEIGHT = 0.24f
    private const val CASCADE_STEP = 0.05f

    /** Creates a new visible rectangle gently offset from existing regions so multiple boxes remain easy to grab. */
    fun defaultNewRegion(existing: List<MaskRect>): MaskRect {
        val offsetIndex = existing.size % 5
        val delta = (offsetIndex - 2) * CASCADE_STEP
        val left = (0.32f + delta).coerceIn(0.05f, 1f - DEFAULT_WIDTH - 0.05f)
        val top = (0.38f + delta).coerceIn(0.05f, 1f - DEFAULT_HEIGHT - 0.05f)
        return MaskRect(left, top, left + DEFAULT_WIDTH, top + DEFAULT_HEIGHT)
    }

    fun toJson(regions: List<MaskRect>): String = buildString {
        append('[')
        regions.forEachIndexed { index, r ->
            if (index > 0) append(',')
            append('[')
            append(formatNumber(r.left)).append(',')
            append(formatNumber(r.top)).append(',')
            append(formatNumber(r.right)).append(',')
            append(formatNumber(r.bottom))
            append(']')
        }
        append(']')
    }

    fun parse(json: String?): List<MaskRect> {
        val raw = json?.trim().orEmpty()
        if (raw.isEmpty() || raw == "[]") return emptyList()
        var pos = 0
        fun skipWs() {
            while (pos < raw.length && raw[pos].isWhitespace()) pos++
        }
        fun expect(ch: Char) {
            skipWs()
            require(pos < raw.length && raw[pos] == ch) {
                "Invalid mask regions JSON at position $pos (expected '$ch')"
            }
            pos++
        }
        fun readNumber(): Float {
            skipWs()
            val start = pos
            while (pos < raw.length && (raw[pos].isDigit() || raw[pos] in "+-.eE")) pos++
            require(pos > start) { "Expected number at position $start" }
            val value = raw.substring(start, pos).toFloatOrNull()
                ?: throw IllegalArgumentException("Invalid number in mask regions JSON")
            return value
        }

        val result = mutableListOf<MaskRect>()
        expect('[')
        skipWs()
        if (pos < raw.length && raw[pos] == ']') {
            pos++
            skipWs()
            require(pos == raw.length) { "Trailing content in mask regions JSON" }
            return emptyList()
        }
        while (true) {
            expect('[')
            val left = readNumber()
            expect(',')
            val top = readNumber()
            expect(',')
            val right = readNumber()
            expect(',')
            val bottom = readNumber()
            expect(']')
            result.add(MaskRect(left, top, right, bottom))
            skipWs()
            if (pos < raw.length && raw[pos] == ',') {
                pos++
            } else {
                break
            }
        }
        expect(']')
        skipWs()
        require(pos == raw.length) { "Trailing content in mask regions JSON" }
        return result
    }

    fun toMaskRowOrNull(
        geometryId: String,
        regions: List<MaskRect>,
        id: String = UUID.randomUUID().toString()
    ): MaskRow? = if (regions.isEmpty()) null else MaskRow(id, geometryId, toJson(regions))

    private fun formatNumber(value: Float): String {
        val clamped = value.coerceIn(0f, 1f)
        return String.format(Locale.US, "%.6f", clamped)
            .trimEnd('0')
            .trimEnd('.')
            .ifEmpty { "0" }
    }
}
