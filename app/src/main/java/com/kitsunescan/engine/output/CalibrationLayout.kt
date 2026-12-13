package com.kitsunescan.engine.output

/** Physical bounds shared by the preview, PDF renderer and Android print adapter. */
internal class CalibrationLayout(
    val rules: LayoutRules,
    private val systemMargins: Margins = Margins(0.0, 0.0, 0.0, 0.0)
) {
    private val paper = rules.paper
    val safe = safeArea(rules.margins)
    val canDraw = safe.fitsArtwork()
    val paperTooSmall = paper.width < MIN_MM || paper.height < MIN_MM

    // Prefer the usual 5 mm. A smaller custom sheet may fit only without app padding.
    val recoveryMarginMm: Int?
        get() = when {
            canDraw || paperTooSmall -> null
            safeArea(uniform(5)).fitsArtwork() -> 5
            safeArea(uniform(0)).fitsArtwork() -> 0
            else -> null
        }

    private fun safeArea(requested: Margins): MmRect {
        val m = requested.atLeast(systemMargins)
        return MmRect(m.left, m.top, paper.width - m.right, paper.height - m.bottom)
    }

    private fun MmRect.fitsArtwork() = width >= MIN_MM && height >= MIN_MM

    companion object {
        private const val MIN_MM = 115
        fun uniform(mm: Int): Margins = mm.toDouble().let { Margins(it, it, it, it) }
    }
}
