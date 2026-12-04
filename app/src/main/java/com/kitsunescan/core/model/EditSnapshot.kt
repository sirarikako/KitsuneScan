package com.kitsunescan.core.model

/** Immutable references; persistence and coordinate transformations are separate concerns. */
data class GeometryRevision(val id: String, val sourceAssetId: String, val width: Int, val height: Int) {
    init { require(id.isNotBlank() && sourceAssetId.isNotBlank()); require(width > 0 && height > 0) }
}

data class RestorationRevision(
    val id: String, val geometryId: String, val assetId: String, val aligned: Boolean
)

data class MaskRevision(val id: String, val geometryId: String)

data class EditSnapshot(
    val geometry: GeometryRevision,
    val restoration: RestorationRevision? = null,
    val mask: MaskRevision? = null,
    val adjustmentId: String? = null
) {
    init {
        require(restoration == null || restoration.geometryId == geometry.id)
        require(mask == null || (mask.geometryId == geometry.id && restoration?.aligned == true))
    }

    /** Old snapshots remain in history. New geometry never inherits incompatible results. */
    fun changeGeometry(next: GeometryRevision): EditSnapshot {
        require(next.sourceAssetId == geometry.sourceAssetId)
        return if (next == geometry) this else copy(geometry = next, restoration = null, mask = null)
    }

    fun applyRestoration(result: RestorationRevision): EditSnapshot {
        require(result.geometryId == geometry.id)
        return copy(restoration = result, mask = null)
    }
}
