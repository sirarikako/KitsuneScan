package com.kitsunescan.core.data

/** Immutable input shared by editor, document thumbnails and future print/export. */
data class RenderSnapshot(
    val page: PageRow,
    val revision: EditRevisionRow,
    val geometry: GeometryRow,
    val restoration: RestorationRow?,
    val mask: MaskRow?,
    val adjustment: AdjustmentRow?,
    val sourceWidth: Int = geometry.width,
    val sourceHeight: Int = geometry.height,
    val sourceGeometry: GeometryRow? = null
)
