package com.kitsunescan.feature.editor

import android.graphics.Matrix
import com.kitsunescan.core.data.GeometryRow
import com.kitsunescan.engine.renderer.CropFrame
import com.kitsunescan.engine.renderer.Quad
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.atan2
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
    val orientation: Quad, val perspective: Boolean = false,
    val straightenDegrees: Float = 0f, val zeroQuad: Quad? = null) {
    init {
        require(width.isFinite() && height.isFinite() && width > 0 && height > 0)
        require(orientation in orientations)
        require(straightenDegrees.isFinite() && abs(straightenDegrees) <= 15f)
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
            .put("perspective", perspective)
            .put("straightenDegrees", straightenDegrees.toDouble())
            .apply { zeroQuad?.let { put("zeroPoints", JSONArray(it.points)) } }).toString())

    fun transformed(action: (GeometryRow) -> GeometryRow, row: GeometryRow): CropEditBasis {
        val transformed = action(row.copy(width = 2, height = 3, transformJson = quad.json()))
        val orientationResult = action(row.copy(width = 2, height = 3, transformJson = orientation.json()))
        val swap = transformed.width == 3
        val zero = zeroQuad?.let { Quad.parse(action(row.copy(width = 2, height = 3,
            transformJson = it.json())).transformJson) }
        return CropEditBasis(Quad.parse(transformed.transformJson),
            if (swap) height else width, if (swap) width else height,
            Quad.parse(orientationResult.transformJson), perspective,
            if (swap) straightenDegrees else -straightenDegrees, zero)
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

        private fun factor(w: Double, h: Double, degrees: Float): Double {
            val radians = Math.toRadians(degrees.toDouble())
            val c = abs(cos(radians)); val s = abs(sin(radians))
            return minOf(1.0, w / (c * w + s * h), h / (s * w + c * h))
        }

        /** Recover the legacy absolute angle in oriented source pixels. The old
         * encoding did not store the zero reference; reconstruct the inscribed
         * rectangle's predecessor conservatively inside L0. */
        private fun withReference(metric: CropEditBasis, full: CropEditBasis,
            stored: CropEditBasis?): CropEditBasis? = runCatching {
            val p = map(full.affine(), metric.quad.points)
            val degrees = quantizeStraighten(Math.toDegrees(atan2(
                (p[3] - p[1]) * full.height, (p[2] - p[0]) * full.width)).toFloat())
            val actual = Math.toDegrees(atan2((p[3] - p[1]) * full.height,
                (p[2] - p[0]) * full.width))
            require(abs(actual) <= 15.05 && degrees != 0f)
            val zero = stored?.let { saved -> saved.zeroQuad?.takeIf {
                isCropRectangle(map(full.affine(), it.points)) &&
                    abs(saved.straightenDegrees - degrees) <= .11f
            } } ?: run {
                val cx = (p[0] + p[4]) / 2
                val cy = (p[1] + p[5]) / 2
                val f = factor(metric.width, metric.height, degrees)
                val halfW = metric.width / f / full.width / 2
                val halfH = metric.height / f / full.height / 2
                val scale = minOf(1.0, minOf(cx, 1f - cx) / halfW,
                    minOf(cy, 1f - cy) / halfH)
                val frame = CropFrame((cx - halfW * scale).toFloat().coerceIn(0f, 1f),
                    (cy - halfH * scale).toFloat().coerceIn(0f, 1f),
                    (cx + halfW * scale).toFloat().coerceIn(0f, 1f),
                    (cy + halfH * scale).toFloat().coerceIn(0f, 1f))
                val inverse = Matrix()
                require(full.affine().invert(inverse))
                Quad(map(inverse, frame.points()).map { it.coerceIn(0f, 1f) })
            }
            metric.copy(perspective = stored?.perspective ?: false,
                straightenDegrees = stored?.straightenDegrees?.takeIf { stored.zeroQuad != null && abs(it - degrees) <= .0001f }
                    ?: degrees, zeroQuad = zero)
        }.getOrNull()

        /**
         * Derive a zero-degree reference around the current selection's real L0
         * center, not the center of a previous crop. Undo the old inscribed scale
         * once, then fit the reference inside the oriented source. Used when an
         * edited selection extends outside the old rigid basis or moves off center.
         */
        private fun rebaseZeroReference(old: CropEditBasis, local: CropFrame,
            sourceWidth: Int, sourceHeight: Int): CropEditBasis {
            val full = full(old.orientation, sourceWidth, sourceHeight)
            val inverse = Matrix()
            require(old.affine().invert(inverse))
            val center = map(full.affine(), map(inverse, listOf(
                (local.left + local.right) / 2, (local.top + local.bottom) / 2)))
            val cx = center[0].toDouble().coerceIn(0.0, 1.0)
            val cy = center[1].toDouble().coerceIn(0.0, 1.0)
            val w = old.width * (local.right - local.left)
            val h = old.height * (local.bottom - local.top)
            val previousFactor = factor(w, h, old.straightenDegrees)
            val halfW = w / previousFactor / full.width / 2
            val halfH = h / previousFactor / full.height / 2
            // Only reduce size if the zero-degree rectangle would leave L0.
            val scale = minOf(1.0, minOf(cx, 1.0 - cx) / halfW,
                minOf(cy, 1.0 - cy) / halfH)
            val frame = CropFrame(
                (cx - halfW * scale).toFloat().coerceIn(0f, 1f),
                (cy - halfH * scale).toFloat().coerceIn(0f, 1f),
                (cx + halfW * scale).toFloat().coerceIn(0f, 1f),
                (cy + halfH * scale).toFloat().coerceIn(0f, 1f))
            require(full.affine().invert(inverse))
            val quad = Quad(map(inverse, frame.points()).map { it.coerceIn(0f, 1f) })
            return checkNotNull(rigid(quad, old.orientation, sourceWidth, sourceHeight))
        }

        /** Absolute ruler update, derived from a stable zero-degree rectangle.
         * A reselected, displaced selection establishes its own reference; a
         * continuous ruler gesture never inscribes an already inscribed frame. */
        fun straighten(row: GeometryRow, orientation: Quad, sourceWidth: Int, sourceHeight: Int,
            degrees: Float, sourceGeometry: GeometryRow? = null): GeometryRow {
            require(degrees.isFinite() && abs(degrees) <= 15f)
            val old = read(row, sourceWidth, sourceHeight)
            if (degrees == old.straightenDegrees) return row
            val selection = Quad.parse(row.transformJson)
            val full = full(orientation, sourceWidth, sourceHeight)
            // The zero-degree reference is a rigid rectangle, not the selection's
            // projective sampling grid. At zero, use the oriented selection bounds.
            val oriented = map(full.affine(), selection.points)
            var reference = old.zeroQuad?.let { rigid(it, orientation, sourceWidth, sourceHeight) }
                ?: runCatching {
                    val inverse = Matrix()
                    require(full.affine().invert(inverse))
                    val frame = cropBounds(oriented.map { it.coerceIn(0f, 1f) })
                    val q = Quad(map(inverse, frame.points()).map { it.coerceIn(0f, 1f) })
                    checkNotNull(rigid(q, orientation, sourceWidth, sourceHeight))
                }.getOrElse { full }

            fun targetFor(reference: CropEditBasis, degrees: Float): CropEditBasis {
                if (degrees == 0f) return reference
                val w = reference.width; val h = reference.height
                val radians = Math.toRadians(degrees.toDouble())
                val c = cos(radians); val sine = sin(radians)
                val f = factor(w, h, degrees)
                val corners = listOf(-.5 to -.5, .5 to -.5, .5 to .5, -.5 to .5).flatMap { (x, y) ->
                    listOf((.5 + f * (c * x * w - sine * y * h) / w).toFloat().coerceIn(0f, 1f),
                        (.5 + f * (sine * x * w + c * y * h) / h).toFloat().coerceIn(0f, 1f))
                }
                val inverse = Matrix()
                require(reference.affine().invert(inverse))
                val q = Quad(map(inverse, corners).map { it.coerceIn(0f, 1f) })
                return checkNotNull(rigid(q, orientation, sourceWidth, sourceHeight))
            }

            val previous = if (old.straightenDegrees == 0f) reference else old
            var localPoints = map(previous.affine(), selection.points)
            var local = cropBounds(localPoints)
            val rectangular = isCropRectangle(localPoints)
            if (old.straightenDegrees != 0f) {
                val outside = local.left < -EPS || local.top < -EPS ||
                    local.right > 1f + EPS || local.bottom > 1f + EPS
                val moved = abs((local.left + local.right) / 2 - .5f) > EPS ||
                    abs((local.top + local.bottom) / 2 - .5f) > EPS
                if (outside || moved) {
                    reference = rebaseZeroReference(old, local, sourceWidth, sourceHeight)
                    if (rectangular) {
                        local = CropFrame()
                        localPoints = local.points()
                    } else {
                        // Express the original L0 quad in the rebased rigid frame at
                        // the OLD angle before applying the new absolute angle.
                        localPoints = map(targetFor(reference, old.straightenDegrees).affine(), selection.points)
                        local = cropBounds(localPoints)
                    }
                }
            }
            val target = targetFor(reference, degrees)
            val back = Matrix()
            require(target.affine().invert(back))
            fun inside(source: List<Float>, tolerance: Float) =
                source.all { it.isFinite() && it in -tolerance..(1f + tolerance) }
            fun candidate(points: List<Float>): Quad? = runCatching {
                val source = map(back, points)
                require(inside(source, SOURCE_EPS))
                Quad(source.map { it.coerceIn(0f, 1f) })
            }.getOrNull()

            val requested = if (rectangular) local.points() else localPoints
            var fitted = requested
            var quad = candidate(fitted)
            if (quad == null) {
                // Keep every corner relative to the same anchor. Search the
                // monotone L0 boundary constraint separately from Quad's minimum
                // convexity threshold (very small scales may be degenerate).
                val center = listOf(requested.filterIndexed { i, _ -> i % 2 == 0 }.average().toFloat(),
                    requested.filterIndexed { i, _ -> i % 2 == 1 }.average().toFloat())
                val sourceCenter = map(back, center)
                val xy = map(target.affine(), sourceCenter.map { it.coerceIn(.0001f, .9999f) })
                fun scaled(t: Float) = requested.mapIndexed { i, v ->
                    xy[i % 2] + (v - center[i % 2]) * t
                }
                var low = 0f; var high = 1f
                repeat(24) {
                    val t = (low + high) / 2
                    if (inside(map(back, scaled(t)), 0f)) low = t else high = t
                }
                fitted = scaled(low)
                quad = candidate(fitted)
            }
            val corrected = checkNotNull(quad)
            val storedBasis = (if (degrees == 0f) full else target.copy(
                straightenDegrees = degrees, zeroQuad = reference.quad)).copy(
                perspective = old.perspective || !rectangular)
            val fittedBounds = cropBounds(fitted)
            fun edge(a: Int, b: Int) = hypot(
                (corrected.points[2 * a].toDouble() - corrected.points[2 * b]) * sourceWidth,
                (corrected.points[2 * a + 1].toDouble() - corrected.points[2 * b + 1]) * sourceHeight)
            val w = if (rectangular) target.width * (fittedBounds.right - fittedBounds.left)
                else maxOf(edge(0, 1), edge(3, 2))
            val h = if (rectangular) target.height * (fittedBounds.bottom - fittedBounds.top)
                else maxOf(edge(0, 3), edge(1, 2))
            require(w.isFinite() && h.isFinite() && w > 0 && h > 0 && w <= 40_000_000 && h <= 40_000_000)
            val width = w.roundToInt().coerceAtLeast(1)
            val height = h.roundToInt().coerceAtLeast(1)
            require(width.toLong() * height <= 40_000_000)
            val swapped = orientation.points[1] != orientation.points[3]
            val sourceMmWidth = if (swapped) sourceGeometry?.physicalHeightMm else sourceGeometry?.physicalWidthMm
            val sourceMmHeight = if (swapped) sourceGeometry?.physicalWidthMm else sourceGeometry?.physicalHeightMm
            val fullPoints = map(full.affine(), corrected.points)
            val bounds = cropBounds(fullPoints)
            val physicalKnown = degrees == 0f && isCropRectangle(fullPoints)
            val mmWidth = if (physicalKnown) sourceMmWidth?.times((bounds.right - bounds.left).toDouble()) else null
            val mmHeight = if (physicalKnown) sourceMmHeight?.times((bounds.bottom - bounds.top).toDouble()) else null
            return storedBasis.attach(row.copy(id = UUID.randomUUID().toString(),
                width = width, height = height, transformJson = corrected.json(),
                physicalWidthMm = mmWidth, physicalHeightMm = mmHeight,
                physicalSource = if (mmWidth != null && mmHeight != null) checkNotNull(sourceGeometry).physicalSource else "UNKNOWN",
                physicalMappingJson = null))
        }

        fun read(row: GeometryRow, sourceWidth: Int, sourceHeight: Int): CropEditBasis {
            val stored = runCatching {
                val o = JSONObject(row.transformJson).getJSONObject("cropEditBasis")
                require(o.getInt("version") == 1)
                fun quad(key: String) = o.getJSONArray(key).let { a ->
                    Quad((0 until a.length()).map { a.getDouble(it).toFloat() })
                }
                CropEditBasis(quad("points"), o.getDouble("width"), o.getDouble("height"),
                    quad("orientation"), o.optBoolean("perspective", false),
                    o.optDouble("straightenDegrees", 0.0).toFloat(),
                    if (o.has("zeroPoints")) quad("zeroPoints") else null)
            }.getOrNull()
            val selection = Quad.parse(row.transformJson)
            val orientation = stored?.orientation ?: nearestOrientation(selection)
            val full = full(orientation, sourceWidth, sourceHeight)
            val oriented = map(full.affine(), selection.points)
            val axisAligned = sameCropPoints(oriented, cropBounds(oriented).points())
            if (stored != null) {
                if (stored.quad == orientation) return full.copy(perspective = stored.perspective || !axisAligned)
                val affine = rigid(stored.quad, orientation, sourceWidth, sourceHeight)
                // Only metric rigid bases survive. The selection itself may be a
                // trapezoid; it is never used as the preview sampling grid.
                if (affine != null) withReference(affine, full, stored)?.let { return it }
                return full.copy(perspective = true)
            }
            if (axisAligned) return full
            val legacy = rigid(selection, orientation, sourceWidth, sourceHeight)
            return legacy?.let { withReference(it, full, null) } ?: full.copy(perspective = true)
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
            val seed = selection
            return CropEditDomain(basis, normalized, inverse, pixelWidth, pixelHeight, boundary, seed)
                .also { require(it.valid(seed)) }
        }
    }
}
