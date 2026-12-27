package com.kitsunescan.feature.idcard

import com.kitsunescan.engine.output.*
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val CARD_DPI = 300
internal fun rasterPixels(mm: Double) = (mm * CARD_DPI / 25.4).roundToInt()

internal enum class Side { FRONT, BACK }

internal data class Face(val id: String, val width: Int, val height: Int,
                         val turns: Int = if (height > width) 1 else 0,
                         val lightingEnabled: Boolean = true) {
    init { require(width > 0 && height > 0 && turns in 0..3) }

    fun rotate() = copy(turns = (turns + 1) % 4)
    val aspect get() = if (turns % 2 == 0) width.toDouble() / height else height.toDouble() / width
    // Relative to the template, after rotation. Equality at either boundary is silent.
    fun showSizeHint(size: CardSize) = abs(aspect / size.aspect - 1.0) > .05 + 1e-12
}

internal fun initialIds(documentOrder: List<String>, selected: Set<String>?) =
    documentOrder.filter { selected == null || it in selected }.take(2)

internal data class Faces(val front: Face? = null, val back: Face? = null) {
    init { require(front == null || front.id != back?.id) }
    operator fun get(side: Side) = if (side == Side.FRONT) front else back
    fun put(side: Side, face: Face?) = if (side == Side.FRONT) copy(front = face) else copy(back = face)
    fun swap() = Faces(back, front)
    fun assign(side: Side, face: Face, spec: CardSpec): Faces =
        if (!spec.doubleSided && side == Side.FRONT && back?.id == face.id) Faces(face)
        else put(side, face)
    val occupied get() = listOfNotNull(front, back)
}

// Never serialized, logged, or copied to a preference or document.
internal data class Mark(val date: Boolean = false,
                         val restricted: Boolean = false, val purpose: String = "") {
    fun edited(value: String): Mark {
        // Count Unicode code points so the limit never splits a surrogate pair.
        val end = value.offsetByCodePoints(0, minOf(30, value.codePointCount(0, value.length)))
        return copy(purpose = value.take(end).replace('\n', ' ').replace('\r', ' '))
    }

    fun lines(today: LocalDate): List<String> = buildList {
        if (date) add(today.toString())
        if (restricted && purpose.isNotBlank()) add("仅限" + purpose.trim() + "使用")
    }
}

/** One physical model for export and printer validation. Empty slots never collapse. */
internal data class CardPlan(val faces: Faces, val paper: MmSize, val lines: List<String>,
                            val spec: CardSpec = CardType.ID.resolve(),
                            val lighting: Map<String, CardLighting> = emptyMap()) {
    val activeFaces = spec.active(faces)
    private val slotSize = spec.size
    private val occupiedHeight = if (spec.doubleSided) slotSize.height * 2 + CARD_GAP_MM else slotSize.height
    val slots: Map<Side, MmRect> = buildMap {
        val x = (paper.width - slotSize.width) / 2
        val y = (paper.height - occupiedHeight) / 2
        fun rect(top: Double) = MmRect(x, top, x + slotSize.width, top + slotSize.height)
        put(Side.FRONT, rect(y))
        if (spec.doubleSided) put(Side.BACK, rect(y + slotSize.height + CARD_GAP_MM))
    }

    fun fits(margins: Margins = Margins(0.0, 0.0, 0.0, 0.0)): Boolean =
        slotSize.width <= paper.width && occupiedHeight <= paper.height && slots.all { (side, r) ->
            activeFaces[side] == null || (r.left >= margins.left && r.top >= margins.top &&
                r.right <= paper.width - margins.right && r.bottom <= paper.height - margins.bottom)
        }

    // Physical slot needs at most 300 DPI along its longer edge. Never resolve a raster
    // budget for an invalid sheet; scale oversized square-ish sources below 16 MP.
    fun detailEdge(face: Face): Int {
        validate()
        val requested = rasterPixels(maxOf(slotSize.width, slotSize.height)).coerceAtLeast(1)
        val ratio = minOf(face.width, face.height).toDouble() / maxOf(face.width, face.height)
        val budget = kotlin.math.sqrt(16_000_000.0 / ratio).toInt().coerceAtLeast(1)
        val edge = minOf(requested, budget)
        return if (edge.toLong() * (edge * ratio).roundToInt() > 16_000_000) edge - 1 else edge
    }

    fun validate() {
        require(activeFaces.occupied.isNotEmpty())
        if (!fits()) throw LayoutException(LayoutProblem.TOO_LARGE)
    }
}
