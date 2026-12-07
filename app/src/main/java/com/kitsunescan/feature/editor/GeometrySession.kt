package com.kitsunescan.feature.editor

import android.graphics.Matrix
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.kitsunescan.R
import com.kitsunescan.core.data.GeometryRow
import com.kitsunescan.engine.renderer.CropFrame
import com.kitsunescan.engine.renderer.GeometryEdits
import com.kitsunescan.engine.renderer.Quad
import kotlin.math.roundToInt

internal enum class CropRatio(val label: Int, private val value: Float? = null) {
    FREE(R.string.editor_ratio_free),
    PAPER_PORTRAIT(R.string.geometry_ratio_paper_portrait, .70710677f),
    PAPER_LANDSCAPE(R.string.geometry_ratio_paper_landscape, 1.4142135f),
    ORIGINAL(R.string.editor_ratio_original),
    SQUARE(R.string.geometry_ratio_square, 1f),
    THREE_FOUR(R.string.geometry_ratio_three_four, 3f / 4),
    FOUR_THREE(R.string.geometry_ratio_four_three, 4f / 3),
    NINE_SIXTEEN(R.string.geometry_ratio_nine_sixteen, 9f / 16),
    SIXTEEN_NINE(R.string.geometry_ratio_sixteen_nine, 16f / 9);

    fun resolve(aspect: Float) = if (this == ORIGINAL) aspect else value
}

internal fun quantizeStraighten(degrees: Float) =
    degrees.coerceIn(-15f, 15f).times(10).roundToInt() / 10f

@Stable
internal class GeometrySession(private val original: GeometryRow) {
    var base by mutableStateOf(original)
        private set
    var points by mutableStateOf(Quad.IDENTITY.points)
        private set
    var perspective by mutableStateOf(false)
        private set
    var ratio by mutableStateOf(CropRatio.FREE)
        private set
    var angle by mutableFloatStateOf(0f)
        private set

    private val sourceFromPreview = Matrix().also {
        check(Quad.parse(original.transformJson).matrixTo(1f, 1f).invert(it))
    }

    private val baseQuad by derivedStateOf { Quad.parse(base.transformJson) }
    private val previewFromSource by derivedStateOf {
        Matrix(sourceFromPreview).apply { postConcat(baseQuad.matrixTo(1f, 1f)) }
    }
    private val straightenPreviewMatrix = Matrix()
    private var straighteningStarted = false
    private var perspectiveSeed by mutableStateOf(Quad.IDENTITY.points)
    private val hasPerspectiveSelection get() = perspective && points != perspectiveSeed && points != Quad.IDENTITY.points

    val canApply: Boolean
        get() = runCatching { selection() }.isSuccess
    val changed: Boolean
        get() = base != original || angle != 0f || points != Quad.IDENTITY.points

    fun preview(): GeometryViewport {
        val frame = GeometryEdits.straightenFrame(base.width, base.height, angle)
        frame.quad.writeMatrixTo(straightenPreviewMatrix, 1f, 1f)
        val matrix = Matrix(previewFromSource).apply { postConcat(straightenPreviewMatrix) }
        return GeometryViewport(frame.width, frame.height, matrix)
    }

    private fun rectangle() = CropFrame(points[0], points[1], points[2], points[5])

    private fun selection() {
        val quad = Quad(points)
        if (!hasPerspectiveSelection) {
            val bounds = rectangle()
            require(bounds.right - bounds.left >= .04999f && bounds.bottom - bounds.top >= .04999f)
        } else {
            val frame = GeometryEdits.straightenFrame(base.width, base.height, angle)
            GeometryEdits.perspectiveSize(frame.width, frame.height, points)
        }
        if (points != Quad.IDENTITY.points) {
            val straightened = if (angle == 0f) baseQuad else baseQuad.fromOutput(
                GeometryEdits.straightenFrame(base.width, base.height, angle).quad.points)
            straightened.fromOutput(quad.points)
        }
    }

    fun result(): GeometryRow {
        selection()
        val straightened = GeometryEdits.straighten(base, angle)
        if (hasPerspectiveSelection) return GeometryEdits.perspective(straightened, points)
        val bounds = rectangle()
        return GeometryEdits.crop(straightened, bounds.left, bounds.top, bounds.right, bounds.bottom)
    }

    fun drag(corner: Int, x: Float, y: Float, aspect: Float) {
        val next = if (perspective) points.toMutableList().apply {
            this[corner * 2] = x.coerceIn(0f, 1f)
            this[corner * 2 + 1] = y.coerceIn(0f, 1f)
        } else rectangle().drag(corner, x, y, aspect, ratio.resolve(aspect)).points()
        updatePoints(next)
    }

    fun straighten(degrees: Float) {
        if (!degrees.isFinite()) return
        val next = quantizeStraighten(degrees)
        if (next == angle || !canApply) return
        // An existing selection is applied before the first correction. Subsequent corner
        // edits use the corrected viewport and can coexist with the angle control.
        if (!straighteningStarted && points != Quad.IDENTITY.points && !stage()) return
        val frame = runCatching {
            val correction = GeometryEdits.straightenFrame(base.width, base.height, next)
            val corrected = if (next == 0f) baseQuad else baseQuad.fromOutput(correction.quad.points)
            if (points != Quad.IDENTITY.points) corrected.fromOutput(points)
            correction
        }.getOrNull() ?: return
        val newAspect = frame.width.toFloat() / frame.height
        if (ratio != CropRatio.FREE && ratio != CropRatio.ORIGINAL && points != Quad.IDENTITY.points) {
            val adjusted = ratioFrame(ratio, newAspect) ?: return
            points = adjusted.points()
        }
        angle = next
        straighteningStarted = angle != 0f || points != Quad.IDENTITY.points
    }

    fun togglePerspective() {
        // A rectangle can seed four independent corners. To return to rectangle
        // editing, bake an existing valid quadrilateral into the in-memory base.
        if (hasPerspectiveSelection && !stage()) return
        perspective = !perspective
        perspectiveSeed = points
        ratio = CropRatio.FREE
    }

    fun ratioFrame(option: CropRatio, aspect: Float): CropFrame? {
        if (!canApply) return null
        if (option == CropRatio.FREE) return CropFrame()
        return runCatching {
            if (hasPerspectiveSelection) {
                val current = GeometryEdits.straightenFrame(base.width, base.height, angle)
                val (width, height) = GeometryEdits.perspectiveSize(current.width, current.height, points)
                val correctedAspect = width.toFloat() / height
                CropFrame().withRatio(correctedAspect, checkNotNull(option.resolve(correctedAspect)))
            } else rectangle().withRatio(aspect, checkNotNull(option.resolve(aspect)))
        }.getOrNull()
    }

    fun chooseRatio(option: CropRatio, aspect: Float) {
        if (option == CropRatio.FREE) {
            // In perspective mode this chip explicitly resumes rectangular editing.
            if (perspective) togglePerspective()
            ratio = CropRatio.FREE
            return
        }
        val frame = ratioFrame(option, aspect) ?: return
        if (hasPerspectiveSelection && !stage()) return
        perspective = false
        ratio = option
        updatePoints(frame.points())
    }

    private fun updatePoints(next: List<Float>) {
        points = next
        if (angle == 0f && next == Quad.IDENTITY.points) straighteningStarted = false
    }

    fun transform(action: (GeometryRow) -> GeometryRow) {
        val next = runCatching { action(result()) }.getOrNull() ?: return
        base = next
        clearSelection()
        ratio = CropRatio.FREE
    }

    fun reset() {
        base = original
        clearSelection()
        perspective = false
        ratio = CropRatio.FREE
    }

    private fun stage(): Boolean {
        base = runCatching { result() }.getOrNull() ?: return false
        clearSelection()
        return true
    }

    private fun clearSelection() {
        points = Quad.IDENTITY.points
        perspectiveSeed = points
        angle = 0f
        straighteningStarted = false
    }
}

internal data class GeometryViewport(val width: Int, val height: Int, val matrix: Matrix) {
    val aspect = width.toFloat() / height
}
