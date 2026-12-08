package com.kitsunescan.feature.editor

import android.graphics.Matrix
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.kitsunescan.R
import com.kitsunescan.core.data.GeometryRow
import com.kitsunescan.core.data.hasEquivalentCropGeometry
import com.kitsunescan.engine.renderer.CropFrame
import com.kitsunescan.engine.renderer.Quad
import kotlin.math.roundToInt
import java.util.UUID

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
internal class GeometrySession(
    private val original: GeometryRow,
    private val sourceWidth: Int = original.width,
    private val sourceHeight: Int = original.height,
    private val sourceGeometry: GeometryRow? = null
) {
    var base by mutableStateOf(original)
        private set
    var angle by mutableFloatStateOf(0f)
        private set
    var ratio by mutableStateOf(CropRatio.FREE)
        private set

    private fun basis(row: GeometryRow) = CropEditBasis.read(row, sourceWidth, sourceHeight)
    private fun domain(row: GeometryRow) = CropEditDomain.create(row, sourceWidth, sourceHeight)

    private val workingRow by derivedStateOf {
        if (angle == 0f) base else CropEditBasis.straighten(base, basis(base).orientation, sourceWidth, sourceHeight, angle)
    }
    private val domain by derivedStateOf { domain(workingRow) }

    var points by mutableStateOf(domain.seed)
        private set
    var perspective by mutableStateOf(domain.isPerspective)
        private set
    private var straighteningStarted = false
    var viewportReset by mutableStateOf(0)
        private set

    // Only lightweight geometry parameters are stored, never bitmaps or persistent revisions.
    private data class Checkpoint(
        val base: GeometryRow, val angle: Float, val ratio: CropRatio, val points: List<Float>,
        val perspective: Boolean, val straighteningStarted: Boolean
    )
    private data class GestureEdit(val token: Long, val before: Checkpoint)
    private val undoHistory = mutableStateListOf<Checkpoint>()
    private val redoHistory = mutableStateListOf<Checkpoint>()
    private var pendingGesture by mutableStateOf<GestureEdit?>(null)
    private var gestureSequence = 0L
    private var editDepth = 0

    val isEditingGesture get() = pendingGesture != null
    val canUndo get() = !isEditingGesture && undoHistory.isNotEmpty()
    val canRedo get() = !isEditingGesture && redoHistory.isNotEmpty()

    private fun checkpoint() = Checkpoint(base, angle, ratio, points.toList(), perspective,
        straighteningStarted)

    private fun rememberChange(before: Checkpoint) {
        val after = checkpoint()
        if (before == after) return
        undoHistory.add(before)
        redoHistory.clear()
    }

    /** One pointer gesture (corner or ruler) is one history entry, not one entry per frame. */
    fun beginEditGesture(): Long {
        pendingGesture?.let { endEditGesture(it.token) }
        val token = ++gestureSequence
        pendingGesture = GestureEdit(token, checkpoint())
        return token
    }

    fun endEditGesture(token: Long) {
        val pending = pendingGesture?.takeIf { it.token == token } ?: return
        pendingGesture = null
        rememberChange(pending.before)
    }

    private inline fun recordEdit(continuous: Boolean = false, action: () -> Unit) {
        if (editDepth == 0 && !continuous) pendingGesture?.let { endEditGesture(it.token) }
        val before = if (editDepth == 0 && pendingGesture == null) checkpoint() else null
        editDepth++
        try { action() } finally {
            editDepth--
            if (before != null) rememberChange(before)
        }
    }

    private fun restoreCheckpoint(state: Checkpoint) {
        val resetViewport = base != state.base
        base = state.base
        angle = state.angle
        ratio = state.ratio
        points = state.points
        perspective = state.perspective
        straighteningStarted = state.straighteningStarted
        if (resetViewport) viewportReset++
    }

    fun undo() {
        if (!canUndo) return
        redoHistory.add(checkpoint())
        restoreCheckpoint(undoHistory.removeAt(undoHistory.lastIndex))
    }

    fun redo() {
        if (!canRedo) return
        undoHistory.add(checkpoint())
        restoreCheckpoint(redoHistory.removeAt(redoHistory.lastIndex))
    }

    val restoreNeedsConfirmation get() = !domain.hasRectangularSourceBoundary || !isCropRectangle(points)

    val canApply: Boolean
        get() = runCatching {
            if (!sameCropPoints(points, domain.seed)) {
                domain.sourceQuad(points)
                domain.outputSize(points)
            }
        }.isSuccess

    fun preview() = GeometryViewport(domain.pixelWidth.roundToInt().coerceAtLeast(1),
        domain.pixelHeight.roundToInt().coerceAtLeast(1), domain.matrix, domain.aspect, domain.sourceBoundary)

    private fun rectangle() = cropBounds(points)

    // A rigid straighten bounding box is not the discrete original aspect.
    private fun targetRatio(option: CropRatio, d: CropEditDomain): Float? {
        val full = CropEditBasis.full(d.basis.orientation, sourceWidth, sourceHeight)
        return option.resolve((full.width / full.height).toFloat())
    }

    /** Keep the exact saved row for an untouched selection; never regenerate it from preview pixels. */
    fun result(): GeometryRow {
        val working = workingRow
        val d = domain
        if (sameCropPoints(points, d.seed)) return working
        val quad = d.sourceQuad(points)
        val (width, height) = d.outputSize(points)
        val correction = perspective || !isCropRectangle(d.seed)
        val bounds = cropBounds(points)
        val seed = cropBounds(d.seed)
        val next = working.copy(
            id = UUID.randomUUID().toString(),
            width = width, height = height, transformJson = quad.json(),
            physicalWidthMm = if (correction) null else working.physicalWidthMm?.times(
                ((bounds.right - bounds.left) / (seed.right - seed.left)).toDouble()),
            physicalHeightMm = if (correction) null else working.physicalHeightMm?.times(
                ((bounds.bottom - bounds.top) / (seed.bottom - seed.top)).toDouble()),
            physicalSource = if (correction) "UNKNOWN" else working.physicalSource,
            physicalMappingJson = null
        )
        val nextBasis = if (perspective) {
            CropEditBasis.full(d.basis.orientation, sourceWidth, sourceHeight).copy(perspective = true)
        } else d.basis.copy(perspective = false)
        val result = nextBasis.attach(next)
        return if (result.hasEquivalentCropGeometry(original)) original else result
    }

    fun drag(corner: Int, x: Float, y: Float, aspect: Float) = recordEdit(continuous = true) { dragInternal(corner, x, y, aspect) }

    private fun dragInternal(corner: Int, x: Float, y: Float, aspect: Float) {
        if (!x.isFinite() || !y.isFinite()) return
        val d = domain
        // In perspective mode constrain the selected corner to L0 only. Convexity is
        // checked by canApply, so invalid selections remain visible and recoverable.
        if (perspective) {
            points = d.constrainCorner(points, corner, x, y)
        } else {
            val next = rectangle().drag(corner, x, y, aspect, targetRatio(ratio, d),
                d.minWidth, d.minHeight).points()
            points = d.constrain(points, next)
        }
    }

    fun straighten(degrees: Float) = recordEdit(continuous = true) { straightenInternal(degrees) }

    private fun straightenInternal(degrees: Float) {
        if (!degrees.isFinite()) return
        val next = quantizeStraighten(degrees)
        if (next == angle || !canApply) return
        // A ruler starts from a metric rectangle, never from a perspective-warped
        // output. Opening its panel alone does not change the four points.
        val beforeEdit = checkpoint()
        if (perspective) {
            if (!chooseRatioInternal(CropRatio.FREE, domain.aspect)) return
        }
        // Preserve the current rectangle before beginning a new ruler adjustment.
        if (!straighteningStarted && (!sameCropPoints(points, domain.seed) || domain.isPerspective) && !stage()) {
            restoreCheckpoint(beforeEdit)
            return
        }
        val old = domain
        val oldPoints = points
        val oldAngle = angle
        val oldRatio = ratio
        val untouched = sameCropPoints(oldPoints, old.seed)
        angle = next
        val new = runCatching { domain }.getOrNull()
        if (new == null || new.isPerspective) {
            angle = oldAngle
            restoreCheckpoint(beforeEdit)
            return
        }
        val before = cropBounds(old.seed)
        val after = cropBounds(new.seed)
        fun remap(p: List<Float>) = p.mapIndexed { i, v ->
            if (i % 2 == 0) after.left + (v - before.left) / (before.right - before.left) * (after.right - after.left)
            else after.top + (v - before.top) / (before.bottom - before.top) * (after.bottom - after.top)
        }
        val proposed = if (untouched) new.seed else remap(oldPoints)
        val selection = if (oldRatio != CropRatio.FREE) {
            val target = checkNotNull(targetRatio(oldRatio, new))
            new.fitRatio(cropBounds(proposed), target)?.points()
                ?: new.fitRatio(after, target)?.points()
        } else if (untouched) new.seed else new.constrain(new.seed, proposed)
        if (selection == null || !new.valid(selection)) {
            angle = oldAngle
            restoreCheckpoint(beforeEdit)
            return
        }
        points = selection
        perspective = false
        straighteningStarted = angle != 0f || !sameCropPoints(points, new.seed)
    }

    fun togglePerspective() = recordEdit() { togglePerspectiveInternal() }

    private fun togglePerspectiveInternal() {
        if (!canApply) return
        if (perspective) {
            chooseRatioInternal(CropRatio.FREE, domain.aspect)
            return
        }
        // A straighten preview is affine but still rotated. Switch back to the
        // complete discrete L0 orientation and preserve the exact selected quad.
        val full = CropEditBasis.full(domain.basis.orientation, sourceWidth, sourceHeight)
        if (domain.basis.quad != full.quad || angle != 0f) {
            val selected = result()
            adoptBase(full.copy(perspective = true).attach(selected))
            viewportReset++
        }
        perspective = true
        ratio = CropRatio.FREE
    }

    @Suppress("UNUSED_PARAMETER")
    fun ratioFrame(option: CropRatio, aspect: Float): CropFrame? {
        if (!canApply) return null
        val frame = rectangle()
        if (option == CropRatio.FREE) return frame.takeIf { domain.valid(it.points()) }
        val target = targetRatio(option, domain) ?: return null
        return domain.fitRatio(frame, target)
    }

    fun chooseRatio(option: CropRatio, aspect: Float) = recordEdit() { chooseRatioInternal(option, aspect) }

    private fun chooseRatioInternal(option: CropRatio, aspect: Float): Boolean {
        val frame = ratioFrame(option, aspect) ?: return false
        // In perspective the bounds are already in the complete oriented L0,
        // not in a rectified output. Never stage the old perspective selection.
        val leavingPerspective = perspective
        perspective = false
        ratio = option
        points = frame.points()
        if (leavingPerspective) straighteningStarted = false
        return true
    }

    /** Rotate/flip the sampling grid and the selected output together, not just the crop bitmap. */
    fun transform(action: (GeometryRow) -> GeometryRow) = recordEdit() { transformInternal(action) }

    private fun transformInternal(action: (GeometryRow) -> GeometryRow) {
        val next = runCatching {
            val selected = result()
            val transformed = action(selected)
            domain.basis.copy(perspective = perspective).transformed(action, selected).attach(transformed)
        }.getOrNull() ?: return
        adoptBase(next)
        viewportReset++
    }

    fun reset() = recordEdit() { resetInternal() }

    private fun resetInternal() {
        adoptBase(original)
        viewportReset++
    }

    /** Full source bounds, preserving discrete orientation. Active correction requires consent. */
    fun restoreOriginalRange(allowDroppingCorrection: Boolean = false) = recordEdit() { restoreOriginalRangeInternal(allowDroppingCorrection) }

    private fun restoreOriginalRangeInternal(allowDroppingCorrection: Boolean) {
        if (restoreNeedsConfirmation && !allowDroppingCorrection) return
        // The seed matters only for the fast path: result() scales physical sizes
        // relative to that saved rectangle. A perspective seed requires rebuilding
        // the full basis from sourceGeometry, even after switching to a rectangle.
        if (domain.hasRectangularSourceBoundary && isCropRectangle(domain.seed) && (sourceGeometry == null ||
                (workingRow.physicalWidthMm != null && workingRow.physicalHeightMm != null))) {
            points = Quad.IDENTITY.points
            perspective = false
            ratio = CropRatio.FREE
            straighteningStarted = false
            viewportReset++
            return
        }
        val full = CropEditBasis.full(basis(workingRow).orientation, sourceWidth, sourceHeight)
        val source = sourceGeometry
        val swapped = full.orientation.points[1] != full.orientation.points[3]
        val mmWidth = if (swapped) source?.physicalHeightMm else source?.physicalWidthMm
        val mmHeight = if (swapped) source?.physicalWidthMm else source?.physicalHeightMm
        adoptBase(full.attach(workingRow.copy(id = UUID.randomUUID().toString(),
            width = full.width.roundToInt(), height = full.height.roundToInt(),
            transformJson = full.quad.json(), physicalWidthMm = mmWidth, physicalHeightMm = mmHeight,
            physicalSource = if (mmWidth != null && mmHeight != null) checkNotNull(source).physicalSource else "UNKNOWN", physicalMappingJson = null)))
        viewportReset++
    }

    private fun stage(): Boolean {
        val previousRatio = ratio
        val previousPerspective = perspective
        val next = runCatching { domain.basis.copy(perspective = perspective).attach(result()) }.getOrNull() ?: return false
        adoptBase(next)
        ratio = previousRatio
        perspective = previousPerspective
        return true
    }

    private fun adoptBase(row: GeometryRow) {
        base = row
        angle = 0f
        points = domain.seed
        perspective = domain.isPerspective
        ratio = CropRatio.FREE
        straighteningStarted = false
    }
}

internal data class GeometryViewport(val width: Int, val height: Int, val matrix: Matrix,
    val aspect: Float = width.toFloat() / height,
    val sourceBoundary: List<Float> = Quad.IDENTITY.points)
