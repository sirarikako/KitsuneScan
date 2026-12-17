package com.kitsunescan.feature.idcard

import com.kitsunescan.engine.output.*
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.roundToInt

internal val identityCard = MmSize(85.60, 53.98)
internal const val CARD_GAP_MM = 30.0
internal const val CARD_DPI = 300
internal fun rasterPixels(mm: Double) = (mm * CARD_DPI / 25.4).roundToInt()

internal enum class Side { FRONT, BACK }

internal data class Face(val id: String, val width: Int, val height: Int,
                         val turns: Int = if (height > width) 1 else 0) {
    init { require(width > 0 && height > 0 && turns in 0..3) }

    fun rotate() = copy(turns = (turns + 1) % 4)
    val aspect get() = if (turns % 2 == 0) width.toDouble() / height else height.toDouble() / width
    // The existing strict-print tolerance accounts for rounded raster dimensions.
    val compatible get() = abs(identityCard.aspect / aspect - 1.0) <= 0.005 + 1e-10
}

internal fun initialIds(documentOrder: List<String>, selected: Set<String>?) =
    documentOrder.filter { selected == null || it in selected }.take(2)

internal data class Faces(val front: Face? = null, val back: Face? = null) {
    init { require(front == null || front.id != back?.id) }
    operator fun get(side: Side) = if (side == Side.FRONT) front else back
    fun put(side: Side, face: Face?) = if (side == Side.FRONT) copy(front = face) else copy(back = face)
    fun swap() = Faces(back, front)
    val occupied get() = listOfNotNull(front, back)
}

// Never serialized, logged, or copied to a preference or document.
internal data class Mark(val enabled: Boolean = false, val date: Boolean = true,
                         val restricted: Boolean = false, val purpose: String = "") {
    fun lines(today: LocalDate): List<String> = buildList {
        if (!enabled) return@buildList
        if (date) add(today.toString())
        if (restricted && purpose.isNotBlank()) add("仅限" + purpose.trim() + "使用")
    }
}

/** One physical model for export and printer validation. Empty slots never collapse. */
internal data class CardPlan(val faces: Faces, val paper: MmSize, val lines: List<String>) {
    val slots: Map<Side, MmRect> = buildMap {
        val x = (paper.width - identityCard.width) / 2
        val y = (paper.height - 2 * identityCard.height - CARD_GAP_MM) / 2
        for (side in Side.entries) {
            val top = y + side.ordinal * (identityCard.height + CARD_GAP_MM)
            put(side, MmRect(x, top, x + identityCard.width, top + identityCard.height))
        }
    }

    fun fits(margins: Margins = Margins(0.0, 0.0, 0.0, 0.0)): Boolean = slots.all { (side, r) ->
        faces[side] == null || (r.left >= margins.left && r.top >= margins.top &&
            r.right <= paper.width - margins.right && r.bottom <= paper.height - margins.bottom)
    }

    fun validate() {
        require(faces.occupied.isNotEmpty())
        if (!faces.occupied.all { it.compatible }) throw LayoutException(LayoutProblem.ASPECT_MISMATCH)
        if (!fits()) throw LayoutException(LayoutProblem.TOO_LARGE)
    }
}
