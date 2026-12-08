package com.kitsunescan.feature.editor

import android.graphics.Matrix
import com.kitsunescan.core.data.GeometryRow
import com.kitsunescan.engine.renderer.CropFrame
import com.kitsunescan.engine.renderer.Quad
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import java.util.UUID

private const val EPS = .00001f
private const val SOURCE_EPS = .00002f

internal fun sameCropPoints(a: List<Float>, b: List<Float>) =
    a.size == b.size && a.indices.all { abs(a[it] - b[it]) <= .0000001f }

internal fun cropBounds(p: List<Float>) = CropFrame(
    p.filterIndexed { i, _ -> i % 2 == 0 }.min(),
    p.filterIndexed { i, _ -> i % 2 == 1 }.min(),
    p.filterIndexed { i, _ -> i % 2 == 0 }.max(),
    p.filterIndexed { i, _ -> i % 2 == 1 }.max())

internal fun isCropRectangle(p: List<Float>): Boolean {
    val expected = cropBounds(p).points()
    return p.indices.all { abs(p[it] - expected[it]) <= EPS }
}

private val orientations = buildList {
    for (start in 0..3) for (step in listOf(1, 3)) {
        add(Quad.IDENTITY.reorder(*IntArray(4) { (start + step * it) % 4 }))
    }
}

private fun map(matrix: Matrix, points: List<Float>): List<Float> =
    points.toFloatArray().also { matrix.mapPoints(it) }.toList()

private fun nearestOrientation(quad: Quad): Quad = orientations.minBy { orientation ->
    quad.points.indices.sumOf { i ->
        val d = (quad.points[i] - orientation.points[i]).toDouble()
        d * d
    }
}

/**
 * Editor-only affine reference. Arbitrary perspective quads are never sampling grids.
 * The formal quad-v1 points and output size remain the rendering contract.
 */
internal data class CropEditBasis(val quad: Quad, val width: Double, val height: Double,
    val orientation: Quad, val perspective: Boolean = false) {
    init {
        require(width.isFinite() && height.isFinite() && width > 0 && height > 0)
        require(orientation in orientations)
        require(!perspective || quad == orientation)
    }

    // Three points suffice for an affine transform; never construct a projective
    // extrapolation of the full L0 image in the editor.
    fun affine(): Matrix = Matrix().also {
        require(it.setPolyToPoly(quad.points.toFloatArray(), 0,
            floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f), 0, 3))
    }

    fun attach(row: GeometryRow): GeometryRow = row.copy(transformJson =
        JSONObject(row.transformJson).put("cropEditBasis", JSONObject()
            .put("version", 1).put("points", JSONArray(quad.points))
            .put("width", width).put("height", height)
            .put("orientation", JSONArray(orientation.points))
            .put("perspective", perspective)).toString())

    fun transformed(action: (GeometryRow) -> GeometryRow, row: GeometryRow): CropEditBasis {
        val transformed = action(row.copy(width = 2, height = 3, transformJson = quad.json()))
        val orientationResult = action(row.copy(width = 2, height = 3, transformJson = orientation.json()))
        val swap = transformed.width == 3
        return CropEditBasis(Quad.parse(transformed.transformJson),
            if (swap) height else width, if (swap) width else height,
            Quad.parse(orientationResult.transformJson), perspective)
    }

    companion object {
        fun full(orientation: Quad, sourceWidth: Int, sourceHeight: Int): CropEditBasis {
            val horizontal = orientation.points[1] == orientation.points[3]
            return CropEditBasis(orientation,
                (if (horizontal) sourceWidth else sourceHeight).toDouble(),
                (if (horizontal) sourceHeight else sourceWidth).toDouble(), orientation)
        }

        private fun rigid(quad: Quad, orientation: Quad, sourceWidth: Int, sourceHeight: Int): CropEditBasis? {
            val p = quad.points
            fun dx(a: Int, b: Int) = (p[2 * b].toDouble() - p[2 * a]) * sourceWidth
            fun dy(a: Int, b: Int) = (p[2 * b + 1].toDouble() - p[2 * a + 1]) * sourceHeight
            val ux = dx(0, 1); val uy = dy(0, 1)
            val vx = dx(0, 3); val vy = dy(0, 3)
            val w = hypot(ux, uy); val h = hypot(vx, vy)
            if (w <= 0 || h <= 0) return null
            // Test in source pixels, not normalized coordinates. Opposite edges must
            // agree and adjacent edges must be orthogonal (float round-off only).
            val epsilon = maxOf(sourceWidth, sourceHeight) * 0.0000005
            if (hypot(dx(3, 2) - ux, dy(3, 2) - uy) > epsilon ||
                hypot(dx(1, 2) - vx, dy(1, 2) - vy) > epsilon ||
                abs(ux * vx + uy * vy) > maxOf(w * h * 0.00002, epsilon * (w + h))) return null
            return CropEditBasis(quad, w, h, orientation)
        }

        fun straighten(row: GeometryRow, orientation: Quad, sourceWidth: Int, sourceHeight: Int,
            degrees: Float): GeometryRow {
            if (degrees == 0f) return row
            require(degrees.isFinite() && abs(degrees) <= 15f)
            val reference = checkNotNull(rigid(Quad.parse(row.transformJson), orientation, sourceWidth, sourceHeight))
            val radians = Math.toRadians(degrees.toDouble())
            val c = cos(radians); val s = sin(radians)
            val w = reference.width; val h = reference.height
            val factor = minOf(1.0, w / (abs(c) * w + abs(s) * h), h / (abs(s) * w + abs(c) * h))
            val corners = listOf(-.5 to -.5, .5 to -.5, .5 to .5, -.5 to .5).flatMap { (x, y) ->
                listOf((.5 + factor * (c * x * w - s * y * h) / w).toFloat().coerceIn(0f, 1f),
                    (.5 + factor * (s * x * w + c * y * h) / h).toFloat().coerceIn(0f, 1f))
            }
            val inverse = Matrix()
            require(reference.affine().invert(inverse))
            val source = map(inverse, corners)
            require(source.all { it.isFinite() && it in -SOURCE_EPS..(1f + SOURCE_EPS) })
            val corrected = Quad(source.map { it.coerceIn(0f, 1f) })
            val correctedBasis = checkNotNull(rigid(corrected, orientation, sourceWidth, sourceHeight))
            return correctedBasis.attach(row.copy(id = UUID.randomUUID().toString(),
                width = (w * factor).roundToInt().coerceAtLeast(1),
                height = (h * factor).roundToInt().coerceAtLeast(1), transformJson = corrected.json(),
                physicalWidthMm = null, physicalHeightMm = null, physicalSource = "UNKNOWN", physicalMappingJson = null))
        }

        fun read(row: GeometryRow, sourceWidth: Int, sourceHeight: Int): CropEditBasis {
            val stored = runCatching {
                val o = JSONObject(row.transformJson).getJSONObject("cropEditBasis")
                require(o.getInt("version") == 1)
                fun quad(key: String) = o.getJSONArray(key).let { a ->
                    Quad((0 until a.length()).map { a.getDouble(it).toFloat() })
                }
                CropEditBasis(quad("points"), o.getDouble("width"), o.getDouble("height"),
                    quad("orientation"), o.optBoolean("perspective", false))
            }.getOrNull()
            val selection = Quad.parse(row.transformJson)
            val orientation = stored?.orientation ?: nearestOrientation(selection)
            val full = full(orientation, sourceWidth, sourceHeight)
            val oriented = map(full.affine(), selection.points)
            val axisAligned = sameCropPoints(oriented, cropBounds(oriented).points())
            if (stored != null) {
                if (stored.quad == orientation) return full.copy(perspective = stored.perspective || !axisAligned)
                val affine = rigid(stored.quad, orientation, sourceWidth, sourceHeight)
                // A legacy projective basis or a nonrectangular selection on an affine
                // basis is opened on the complete oriented source without changing L1.
                if (affine != null && (affine.quad == selection ||
                        isCropRectangle(map(affine.affine(), selection.points)))) return affine
                return full.copy(perspective = true)
            }
            if (axisAligned) return full
            // Legacy rows cannot tell a genuine rigid straighten from an arbitrary
            // perspective. Only a metric rectangle is eligible for affine preview.
            return rigid(selection, orientation, sourceWidth, sourceHeight) ?: full.copy(perspective = true)
        }
    }
}

/** Full-source canvas, normalized to its finite bounding rectangle. */
internal class CropEditDomain private constructor(
    val basis: CropEditBasis,
    val matrix: Matrix,
    private val inverse: Matrix,
    val pixelWidth: Double,
    val pixelHeight: Double,
    val sourceBoundary: List<Float>,
    val seed: List<Float>
) {
    val aspect = (pixelWidth / pixelHeight).toFloat()
    private val seedBounds = cropBounds(seed)
    // A saved small crop can still be expanded. Its size is never multiplied by 5% again.
    // Two output pixels are an absolute floor for a new rectangular selection.
    val minWidth = maxOf((2.0 / pixelWidth).toFloat().coerceAtMost(1f),
        minOf(.05f, seedBounds.right - seedBounds.left))
    val minHeight = maxOf((2.0 / pixelHeight).toFloat().coerceAtMost(1f),
        minOf(.05f, seedBounds.bottom - seedBounds.top))
    val isPerspective = basis.perspective || !isCropRectangle(seed)
    // Only the canvas geometry: the live selection is checked by GeometrySession.
    val hasRectangularSourceBoundary = isCropRectangle(
        // Boundary order may be reflected/rotated; compare its four corners as a set.
        cropBounds(sourceBoundary).points().let { corners ->
            corners.chunked(2).flatMap { corner ->
                sourceBoundary.chunked(2).minBy { p ->
                    abs(p[0] - corner[0]) + abs(p[1] - corner[1])
                }
            }
        })

    fun sourceQuad(points: List<Float>): Quad {
        Quad(points)
        val source = map(inverse, points)
        require(source.all { it.isFinite() && it in -SOURCE_EPS..(1f + SOURCE_EPS) })
        return Quad(source.map { it.coerceIn(0f, 1f) })
    }

    fun valid(points: List<Float>) = runCatching { sourceQuad(points) }.isSuccess

    fun dimensions(points: List<Float>): Pair<Double, Double> {
        fun edge(a: Int, b: Int) = hypot(
            (points[a * 2] - points[b * 2]) * pixelWidth,
            (points[a * 2 + 1] - points[b * 2 + 1]) * pixelHeight)
        return maxOf(edge(0, 1), edge(3, 2)) to maxOf(edge(0, 3), edge(1, 2))
    }

    fun outputSize(points: List<Float>): Pair<Int, Int> {
        val (w, h) = dimensions(points)
        require(w.isFinite() && h.isFinite() && w > 0 && h > 0)
        require(w <= 40_000_000 && h <= 40_000_000)
        val width = w.roundToInt().coerceAtLeast(1)
        val height = h.roundToInt().coerceAtLeast(1)
        require(width.toLong() * height <= 40_000_000)
        return width to height
    }

    /** Constrain only the moving point, independently of the other three corners.
     * A concave/crossed quad can be displayed as invalid and dragged back to a valid one. */
    fun constrainCorner(from: List<Float>, corner: Int, x: Float, y: Float): List<Float> {
        val index = corner * 2
        val targetX = x.coerceIn(0f, 1f)
        val targetY = y.coerceIn(0f, 1f)
        fun inside(px: Float, py: Float): Boolean =
            map(inverse, listOf(px, py)).all { it.isFinite() && it in -SOURCE_EPS..(1f + SOURCE_EPS) }
        val startX = from[index]
        val startY = from[index + 1]
        var resultX = startX
        var resultY = startY
        if (inside(targetX, targetY)) {
            resultX = targetX
            resultY = targetY
        } else if (inside(startX, startY)) {
            var low = 0f
            var high = 1f
            repeat(20) {
                val t = (low + high) / 2
                val px = startX + (targetX - startX) * t
                val py = startY + (targetY - startY) * t
                if (inside(px, py)) { low = t; resultX = px; resultY = py } else high = t
            }
        }
        return from.toMutableList().apply {
            this[index] = resultX
            this[index + 1] = resultY
        }
    }

    private fun meetsMinimum(frame: CropFrame) =
        frame.right - frame.left >= minWidth - EPS && frame.bottom - frame.top >= minHeight - EPS

    /** Keep a rectangular selection inside the projected source; no synthetic pixels. */
    fun constrain(from: List<Float>, to: List<Float>): List<Float> {
        if (valid(to)) return to
        if (!valid(from)) return from
        var low = 0f
        var high = 1f
        var best = from
        repeat(20) {
            val t = (low + high) / 2
            val next = from.indices.map { from[it] + (to[it] - from[it]) * t }
            if (valid(next)) { low = t; best = next } else high = t
        }
        return best
    }

    fun fitRatio(frame: CropFrame, target: Float): CropFrame? = runCatching {
        val requested = frame.withRatio(aspect, target, minWidth, minHeight)
        if (valid(requested.points()) && meetsMinimum(requested)) return@runCatching requested
        val cx = (frame.left + frame.right) / 2
        val cy = (frame.top + frame.bottom) / 2
        val halfW = (requested.right - requested.left) / 2
        val halfH = (requested.bottom - requested.top) / 2
        var low = 0f
        var high = 1f
        var best: CropFrame? = null
        repeat(24) {
            val t = (low + high) / 2
            val candidate = CropFrame(cx - halfW * t, cy - halfH * t, cx + halfW * t, cy + halfH * t)
            if (valid(candidate.points())) { low = t; best = candidate } else high = t
        }
        checkNotNull(best).also { require(meetsMinimum(it)) }
    }.getOrNull()

    companion object {
        fun create(row: GeometryRow, sourceWidth: Int, sourceHeight: Int): CropEditDomain {
            val basis = CropEditBasis.read(row, sourceWidth, sourceHeight)
            val projection = basis.affine()
            val projected = map(projection, Quad.IDENTITY.points)
            val bounds = cropBounds(projected)
            val w = bounds.right - bounds.left
            val h = bounds.bottom - bounds.top
            val pixelWidth = basis.width * w
            val pixelHeight = basis.height * h
            require(w > 0 && h > 0 && pixelWidth.isFinite() && pixelHeight.isFinite())
            val normalized = Matrix(projection).apply {
                postTranslate(-bounds.left, -bounds.top)
                postScale(1f / w, 1f / h)
            }
            val inverse = Matrix()
            require(normalized.invert(inverse))
            fun bounded(p: List<Float>): List<Float> {
                require(p.all { it.isFinite() && it in -EPS..(1f + EPS) })
                return p.map { it.coerceIn(0f, 1f) }
            }
            val boundary = bounded(map(normalized, Quad.IDENTITY.points))
            val selection = bounded(map(normalized, Quad.parse(row.transformJson).points))
            val seed = if (!basis.perspective && isCropRectangle(selection)) cropBounds(selection).points() else selection
            return CropEditDomain(basis, normalized, inverse, pixelWidth, pixelHeight, boundary, seed)
                .also { require(it.valid(seed)) }
        }
    }
}
