package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.kitsunescan.core.data.GeometryRow
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.engine.renderer.Quad

internal class GeometryEdit(
    val snapshot: RenderSnapshot,
    val preview: Bitmap,
    val session: GeometrySession,
    val entryAnchor: CanvasAnchor
) : EditorTool {
    private val entryViewport = session.preview()
    private val entryMatrix = Matrix(entryViewport.matrix)
    private val formalSelection = axisAlignedSelection(session.points)
        .takeIf { isCropRectangle(entryViewport.sourceBoundary) }

    fun returnMapping(viewport: GeometryViewport, points: List<Float>) = CropFrameMapping(
        snapshot.revision.id,
        formalSelection.takeIf { entryMatrix == viewport.matrix },
        axisAlignedSelection(points).takeIf { isCropRectangle(viewport.sourceBoundary) }
    )
}

/** Rectangles are normalized in the L0 display used by this particular draw. */
internal data class CropFrameMapping(val sourceRevision: String, val formal: Rect?, val proposed: Rect?)

internal enum class CropReturnKind { CANCEL, APPLY }

internal data class CropReturn(
    val sourceRevision: String,
    val revision: String,
    val anchor: CanvasAnchor,
    val kind: CropReturnKind
) {
    fun selection(mapping: CropFrameMapping?): Rect? {
        if (mapping?.sourceRevision != sourceRevision) return null
        return when (kind) {
            CropReturnKind.CANCEL -> mapping.formal
            CropReturnKind.APPLY -> mapping.proposed
        }
    }
}

internal fun axisAlignedSelection(points: List<Float>): Rect? {
    if (points.size != 8 || !points.all { it.isFinite() } || !isCropRectangle(points)) return null
    val area = cropBounds(points)
    return Rect(area.left, area.top, area.right, area.bottom).takeUnless { it.isEmpty }
}

/** Recover the full image rectangle that places the source selection on the rendered L1 page. */
internal fun expandCropBounds(l1: Rect, sourceSelection: Rect): Rect? {
    if (l1.isEmpty || sourceSelection.isEmpty || sourceSelection.width < .001f || sourceSelection.height < .001f) return null
    val scaleWidth = l1.width / sourceSelection.width
    val scaleHeight = l1.height / sourceSelection.height
    return Rect(
        Offset(l1.left - sourceSelection.left * scaleWidth, l1.top - sourceSelection.top * scaleHeight),
        Size(scaleWidth, scaleHeight)
    )
}

internal fun rectBetween(from: Rect, to: Rect, progress: Float): Rect = Rect(
    from.left + (to.left - from.left) * progress,
    from.top + (to.top - from.top) * progress,
    from.right + (to.right - from.right) * progress,
    from.bottom + (to.bottom - from.bottom) * progress
)

/** Retain an active observation only when both revisions map it into a compatible source rectangle. */
internal fun cropReturnAnchor(old: GeometryRow, new: GeometryRow, anchor: CanvasAnchor): CanvasAnchor {
    if (anchor.scale <= 0f) return CanvasAnchor()
    val before = runCatching { axisAlignedSelection(Quad.parse(old.transformJson).points) }.getOrNull()
        ?: return CanvasAnchor()
    val after = runCatching { axisAlignedSelection(Quad.parse(new.transformJson).points) }.getOrNull()
        ?: return CanvasAnchor()
    val point = CanvasDisplay(after).normalized(CanvasDisplay(before).screen(anchor.center))
    if (point.x !in 0f..1f || point.y !in 0f..1f) return CanvasAnchor()
    val scale = anchor.scale * (old.width / before.width) * (after.width / new.width)
    return CanvasAnchor(point, scale)
}
