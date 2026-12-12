package com.kitsunescan.engine.renderer

import com.kitsunescan.core.data.MaskRow
import java.util.Locale

/** Normalized L1 bounds for legacy recovery regions and S36 stroke clips. */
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
}

/**
 * Pure-Kotlin serializer and parser for [MaskRow.regionsJson] (`[[left,top,right,bottom],...]`),
 * matching the exact JSON array structure consumed by [PageRenderer].
 */
object MaskRegions {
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

    private fun formatNumber(value: Float): String {
        val clamped = value.coerceIn(0f, 1f)
        return String.format(Locale.US, "%.6f", clamped)
            .trimEnd('0')
            .trimEnd('.')
            .ifEmpty { "0" }
    }
}
