package com.kitsunescan.engine.renderer

import android.graphics.Matrix
import com.kitsunescan.core.data.WorkingImage
import com.kitsunescan.core.data.GeometryRow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.roundToInt

/** Source-normalized quadrilateral, ordered in destination TL, TR, BR, BL order. */
data class Quad(val points: List<Float>) {
    init {
        require(points.size == 8 && points.all { it.isFinite() && it in 0f..1f })
        val crosses = (0..3).map { i ->
            val a = i * 2; val b = ((i + 1) % 4) * 2; val c = ((i + 2) % 4) * 2
            (points[b] - points[a]) * (points[c + 1] - points[b + 1]) -
                (points[b + 1] - points[a + 1]) * (points[c] - points[b])
        }
        require(crosses.all { it > 0.000001f } || crosses.all { it < -0.000001f }) {
            "Degenerate or non-convex quadrilateral"
        }
    }
    fun matrixTo(width: Float, height: Float): Matrix = Matrix().also { writeMatrixTo(it, width, height) }

    internal fun writeMatrixTo(matrix: Matrix, width: Float, height: Float) {
        require(matrix.setPolyToPoly(points.toFloatArray(), 0,
            floatArrayOf(0f, 0f, width, 0f, width, height, 0f, height), 0, 4))
    }
    fun fromOutput(pointsInOutput: List<Float>): Quad {
        Quad(pointsInOutput)
        val inverse = Matrix()
        require(matrixTo(1f, 1f).invert(inverse))
        val values = pointsInOutput.toFloatArray()
        inverse.mapPoints(values)
        require(values.all { it.isFinite() && it >= -0.0001f && it <= 1.0001f })
        return Quad(values.map { it.coerceIn(0f, 1f) })
    }
    fun reorder(vararg order: Int) = Quad(order.flatMap { listOf(points[it * 2], points[it * 2 + 1]) })
    fun json(): String = JSONObject().put("type", "quad-v1").put("points", JSONArray(points)).toString()
    companion object {
        val IDENTITY = Quad(listOf(0f,0f,1f,0f,1f,1f,0f,1f))
        fun parse(json: String): Quad {
            val obj = JSONObject(json)
            return when (obj.getString("type")) {
                "identity" -> IDENTITY
                "quad-v1" -> obj.getJSONArray("points").let { a -> Quad((0 until a.length()).map { a.getDouble(it).toFloat() }) }
                else -> error("Unknown geometry encoding")
            }
        }
    }
}

object GeometryEdits {
    fun rotateRight(row: GeometryRow) = row.copy(id = UUID.randomUUID().toString(),
        width = row.height, height = row.width, transformJson = Quad.parse(row.transformJson).reorder(3,0,1,2).json(),
        physicalWidthMm = row.physicalHeightMm, physicalHeightMm = row.physicalWidthMm,
        physicalMappingJson = null)
    internal fun rotateLeft(row: GeometryRow) = row.copy(id = UUID.randomUUID().toString(),
        width = row.height, height = row.width, transformJson = Quad.parse(row.transformJson).reorder(1,2,3,0).json(),
        physicalWidthMm = row.physicalHeightMm, physicalHeightMm = row.physicalWidthMm,
        physicalMappingJson = null)

    fun flip(row: GeometryRow, horizontal: Boolean): GeometryRow {
        val quad = Quad.parse(row.transformJson)
        return row.copy(id = UUID.randomUUID().toString(),
            transformJson = (if (horizontal) quad.reorder(1,0,3,2) else quad.reorder(3,2,1,0)).json(),
            physicalMappingJson = null)
    }
    fun crop(row: GeometryRow, left: Float, top: Float, right: Float, bottom: Float): GeometryRow {
        require(left >= 0f && top >= 0f && right <= 1f && bottom <= 1f && right-left >= .04999f && bottom-top >= .04999f)
        if(left==0f && top==0f && right==1f && bottom==1f)return row
        return row.copy(id = UUID.randomUUID().toString(),
            width = (row.width * (right-left)).roundToInt().coerceAtLeast(1),
            height = (row.height * (bottom-top)).roundToInt().coerceAtLeast(1),
            transformJson = Quad.parse(row.transformJson).fromOutput(listOf(left,top,right,top,right,bottom,left,bottom)).json(),
            physicalWidthMm = row.physicalWidthMm?.times((right-left).toDouble()),
            physicalHeightMm = row.physicalHeightMm?.times((bottom-top).toDouble()), physicalMappingJson = null)
    }
    fun perspective(row: GeometryRow, corners: List<Float>): GeometryRow {
        if(corners==Quad.IDENTITY.points)return row
        val quad = Quad.parse(row.transformJson).fromOutput(corners)
        val (w, h) = perspectiveSize(row.width, row.height, corners)
        return row.copy(id = UUID.randomUUID().toString(), width=w,height=h,transformJson=quad.json(),
            physicalWidthMm=null,physicalHeightMm=null,physicalSource="UNKNOWN",physicalMappingJson=null)
    }

    internal fun perspectiveSize(width: Int, height: Int, corners: List<Float>): Pair<Int, Int> {
        fun edge(a: Int,b: Int): Double = kotlin.math.hypot(
            ((corners[a*2]-corners[b*2])*width).toDouble(),
            ((corners[a*2+1]-corners[b*2+1])*height).toDouble())
        val w = maxOf(edge(0,1),edge(3,2)).roundToInt().coerceAtLeast(1)
        val h = maxOf(edge(0,3),edge(1,2)).roundToInt().coerceAtLeast(1)
        return WorkingImage.size(w, h)
    }
    /** Rotate an inscribed rectangle; no synthetic borders or source overwrite. */
    fun straighten(row: GeometryRow, degrees: Float): GeometryRow {
        if (degrees == 0f) return row
        val frame = straightenFrame(row.width, row.height, degrees)
        return row.copy(id=UUID.randomUUID().toString(), width=frame.width, height=frame.height,
            transformJson=Quad.parse(row.transformJson).fromOutput(frame.quad.points).json(),
            physicalWidthMm=null,physicalHeightMm=null,physicalSource="UNKNOWN",physicalMappingJson=null)
    }

    internal fun straightenFrame(width: Int, height: Int, degrees: Float): StraightenFrame {
        require(degrees.isFinite() && abs(degrees) <= 15f)
        if (degrees == 0f) return StraightenFrame(width, height, Quad.IDENTITY)
        val angle = Math.toRadians(degrees.toDouble())
        val c = cos(angle)
        val s = sin(angle)
        val w = width.toDouble()
        val h = height.toDouble()
        val factor = minOf(1.0, w/(abs(c)*w+abs(s)*h), h/(abs(s)*w+abs(c)*h))
        val corners = listOf(-.5 to -.5,.5 to -.5,.5 to .5,-.5 to .5).flatMap { (x,y) ->
            listOf((.5 + factor*(c*x*w-s*y*h)/w).toFloat().coerceIn(0f,1f),
                (.5 + factor*(s*x*w+c*y*h)/h).toFloat().coerceIn(0f,1f))
        }
        return StraightenFrame((w*factor).roundToInt().coerceAtLeast(1),
            (h*factor).roundToInt().coerceAtLeast(1), Quad(corners))
    }
}

internal data class StraightenFrame(val width: Int, val height: Int, val quad: Quad)

enum class PageFilter { ORIGINAL, ENHANCE, GRAYSCALE, BLACK_WHITE }
data class Adjustment(val brightness: Int = 0, val contrast: Int = 0,
    val sharpen: Int = 0, val filter: PageFilter = PageFilter.ORIGINAL) {
    init { require(brightness in -100..100 && contrast in -100..100 && sharpen in 0..100) }
    fun json(): String = JSONObject().put("brightness",brightness).put("contrast",contrast)
        .put("sharpen",sharpen).put("filter",filter.name).toString()
    companion object {
        fun parse(json: String?): Adjustment {
            if (json == null) return Adjustment()
            val o = JSONObject(json)
            return Adjustment(o.getInt("brightness"),o.getInt("contrast"),o.getInt("sharpen"),
                PageFilter.valueOf(o.getString("filter")))
        }
    }
}
