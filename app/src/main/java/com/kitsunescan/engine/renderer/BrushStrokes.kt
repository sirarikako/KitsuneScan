package com.kitsunescan.engine.renderer

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.kitsunescan.core.data.MaskRow
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil
import kotlin.math.floor

internal enum class BrushTool { RESTORE, ERASE }

internal data class BrushPoint(val x: Float, val y: Float) {
    init { require(x in 0f..1f && y in 0f..1f) }
}

internal enum class EraseFill { RECORDED, OPAQUE_WHITE }

internal data class BrushStroke(
    val tool: BrushTool,
    val width: Float,
    val clip: MaskRect,
    val paths: List<List<BrushPoint>>,
    val fill: EraseFill = EraseFill.RECORDED
) {
    init { require(width > 0f && width <= 1f && paths.isNotEmpty() && paths.all { it.isNotEmpty() }) }
}

internal object BrushStrokes {
    fun parse(json: String?): List<BrushStroke> {
        if (json == null) return emptyList()
        val document = JSONObject(json)
        require(document.getInt("version") == 1)
        val strokes = document.getJSONArray("strokes")
        return List(strokes.length()) { i ->
            val stroke = strokes.getJSONObject(i)
            val bounds = stroke.getJSONArray("clip")
            val paths = stroke.getJSONArray("paths")
            BrushStroke(
                BrushTool.valueOf(stroke.getString("tool")),
                stroke.getDouble("width").toFloat(),
                MaskRect(bounds.floatAt(0), bounds.floatAt(1), bounds.floatAt(2), bounds.floatAt(3)),
                List(paths.length()) { p ->
                    val path = paths.getJSONArray(p)
                    List(path.length()) { j ->
                        path.getJSONArray(j).let { BrushPoint(it.floatAt(0), it.floatAt(1)) }
                    }
                },
                EraseFill.valueOf(stroke.optString("fill", EraseFill.RECORDED.name))
            )
        }
    }

    private fun JSONArray.floatAt(index: Int) = getDouble(index).toFloat()
    private fun numbers(vararg values: Float) = JSONArray().apply { values.forEach { put(it.toDouble()) } }

    private fun encode(strokes: List<BrushStroke>): String {
        val list = JSONArray()
        for (stroke in strokes) {
            val paths = JSONArray()
            for (path in stroke.paths) paths.put(JSONArray().apply { path.forEach { put(numbers(it.x, it.y)) } })
            val b = stroke.clip
            list.put(JSONObject().put("tool", stroke.tool.name).put("width", stroke.width.toDouble())
                .put("fill", stroke.fill.name).put("clip", numbers(b.left, b.top, b.right, b.bottom)).put("paths", paths))
        }
        return JSONObject().put("version", 1).put("strokes", list).toString()
    }

    fun mask(
        geometryId: String,
        strokes: List<BrushStroke>,
        legacyRegionsJson: String? = null,
        id: String = UUID.randomUUID().toString()
    ): MaskRow? = if (strokes.isEmpty() && legacyRegionsJson == null) null else
        MaskRow(id, geometryId, legacyRegionsJson ?: "[]", strokes.takeIf { it.isNotEmpty() }?.let(::encode))

    fun bounds(stroke: BrushStroke, width: Int, height: Int): Rect {
        val points = stroke.paths.flatten()
        val radius = stroke.width * minOf(width, height) / 2
        return Rect(
            floor(maxOf(stroke.clip.left * width, points.minOf { it.x } * width - radius)).toInt(),
            floor(maxOf(stroke.clip.top * height, points.minOf { it.y } * height - radius)).toInt(),
            ceil(minOf(stroke.clip.right * width, points.maxOf { it.x } * width + radius)).toInt(),
            ceil(minOf(stroke.clip.bottom * height, points.maxOf { it.y } * height + radius)).toInt()
        )
    }

    /** The same hard mask is used for preview patches and full-resolution output. */
    suspend fun paint(
        bitmap: Bitmap,
        canvasBounds: Rect,
        width: Int,
        height: Int,
        strokes: List<BrushStroke>,
        reference: BrushReference?,
        white: Int?
    ) {
        if (strokes.isEmpty()) return
        val row = IntArray(bitmap.width)
        for (stroke in strokes) {
            val b = stroke.clip
            val radius = stroke.width * minOf(width, height) / 2
            val radiusSquared = radius * radius
            val restore = stroke.tool == BrushTool.RESTORE
            if (restore) checkNotNull(reference) else if (stroke.fill == EraseFill.RECORDED) checkNotNull(white)
            val whitePixel = if (stroke.fill == EraseFill.OPAQUE_WHITE) Color.WHITE else white?.let { Color.rgb(it, it, it) } ?: Color.WHITE
            for (path in stroke.paths) {
                for (index in path.indices) {
                    coroutineContext.ensureActive()
                    val first = path[(index - 1).coerceAtLeast(0)]
                    val last = path[index]
                    val ax = first.x * width
                    val ay = first.y * height
                    val bx = last.x * width
                    val by = last.y * height
                    val left = maxOf(canvasBounds.left, floor(maxOf(b.left * width, minOf(ax, bx) - radius)).toInt())
                    val right = minOf(canvasBounds.right, ceil(minOf(b.right * width, maxOf(ax, bx) + radius)).toInt())
                    val top = maxOf(canvasBounds.top, floor(maxOf(b.top * height, minOf(ay, by) - radius)).toInt())
                    val bottom = minOf(canvasBounds.bottom, ceil(minOf(b.bottom * height, maxOf(ay, by) + radius)).toInt())
                    if (left >= right || top >= bottom) continue
                    val dx = bx - ax
                    val dy = by - ay
                    val lengthSquared = dx * dx + dy * dy
                    for (y in top until bottom) {
                        coroutineContext.ensureActive()
                        val py = y + .5f
                        if (py < b.top * height || py >= b.bottom * height) continue
                        val localY = y - canvasBounds.top
                        bitmap.getPixels(row, 0, right - left, left - canvasBounds.left, localY, right - left, 1)
                        for (x in left until right) {
                            val px = x + .5f
                            if (px < b.left * width || px >= b.right * width) continue
                            val t = if (lengthSquared == 0f) 0f else
                                (((px - ax) * dx + (py - ay) * dy) / lengthSquared).coerceIn(0f, 1f)
                            val ex = px - ax - t * dx
                            val ey = py - ay - t * dy
                            if (ex * ex + ey * ey > radiusSquared) continue
                            row[x - left] = if (restore) {
                                checkNotNull(reference).sample(x, y, width, height)
                            } else whitePixel
                        }
                        bitmap.setPixels(row, 0, right - left, left - canvasBounds.left, localY, right - left, 1)
                    }
                }
            }
        }
    }
}
