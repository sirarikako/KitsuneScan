package com.kitsunescan.feature.idcard

import com.kitsunescan.feature.idcard.LightControl.*
import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.abs
import kotlin.math.roundToInt

/** Small source-coordinate gain field shared by the preview and all output resolutions. */
internal class CardLighting private constructor(
    private val columns: Int, private val rows: Int, private val target: Int,
    private val gain: FloatArray, private val black: Int
) {
    companion object {
        suspend fun estimate(image: Bitmap, options: LightingOptions = LightingOptions()): CardLighting? {
            if (options[STRENGTH] == 0) return null
            val w = image.width
            val h = image.height
            if (minOf(w, h) < 48) return null
            val scale = options[GRID].toFloat() / maxOf(w, h)
            val nx = (w * scale).roundToInt().coerceAtLeast(3)
            val ny = (h * scale).roundToInt().coerceAtLeast(3)
            val levels = IntArray(nx * ny)
            val tile = IntArray((w / nx + 1) * (h / ny + 1))
            val histogram = IntArray(256)
            for (y in 0 until ny) {
                currentCoroutineContext().ensureActive()
                for (x in 0 until nx) {
                    val left = x * w / nx
                    val top = y * h / ny
                    val width = (x + 1) * w / nx - left
                    val height = (y + 1) * h / ny - top
                    image.getPixels(tile, 0, width, left, top, width, height)
                    histogram.fill(0)
                    var count = 0
                    for (i in 0 until width * height) {
                        val p = tile[i]
                        val r = Color.red(p)
                        val g = Color.green(p)
                        val b = Color.blue(p)
                        // Prefer light, weakly coloured substrate over ink and graphics.
                        if (Color.alpha(p) < 240 || maxOf(r, g, b) - minOf(r, g, b) > 64) continue
                        val level = (r * 54 + g * 183 + b * 19) shr 8
                        if (level < 72) continue
                        histogram[level]++
                        count++
                    }
                    if (count * 3 < width * height) continue
                    var remaining = count / 5
                    var level = 255
                    while (level > 0 && remaining >= histogram[level]) {
                        remaining -= histogram[level]
                        level--
                    }
                    levels[y * nx + x] = level
                }
            }
            val valid = levels.filter { it > 0 }.sorted()
            if (valid.size * 2 < levels.size) return null
            val target = valid[valid.size * options[TARGET] / 100]
            if (target < 135 || target - valid[valid.size / 10] < options[THRESHOLD]) return null

            // Two spatial scales suppress isolated dark details while following broad shadows.
            fun smooth(x: Int, y: Int, radius: Int): Float {
                var sum = 0
                var weights = 0
                for (j in maxOf(0, y - radius)..minOf(ny - 1, y + radius)) {
                    for (i in maxOf(0, x - radius)..minOf(nx - 1, x + radius)) {
                        val value = levels[j * nx + i]
                        if (value < target * .40f) continue
                        val weight = (radius + 1 - abs(i - x)) * (radius + 1 - abs(j - y))
                        sum += value * weight
                        weights += weight
                    }
                }
                return if (weights == 0) target.toFloat() else sum.toFloat() / weights
            }
            val weight = options[WEIGHT] / 100f
            val strength = options[STRENGTH] / 100f
            val minimum = (100 - options[DIM]) / 100f
            val maximum = (100 + options[LIFT]) / 100f
            val gains = FloatArray(levels.size) {
                val x = it % nx
                val y = it / nx
                val local = weight * smooth(x, y, options[NEAR]) + (1f - weight) * smooth(x, y, options[FAR])
                (1f + strength * (target / local - 1f)).coerceIn(minimum, maximum)
            }
            return CardLighting(nx, ny, target, gains, options[BLACK])
        }
    }

    suspend fun corrected(source: Bitmap): Bitmap {
        val w = source.width
        val h = source.height
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val pixels = IntArray(w)
            val xs = FloatArray(w) { ((it + .5f) * columns / w - .5f).coerceIn(0f, columns - 1f) }
            val row = FloatArray(columns)
            for (y in 0 until h) {
                currentCoroutineContext().ensureActive()
                val sy = ((y + .5f) * rows / h - .5f).coerceIn(0f, rows - 1f)
                val top = sy.toInt()
                val bottom = minOf(top + 1, rows - 1)
                for (i in row.indices) {
                    val a = gain[top * columns + i]
                    row[i] = a + (gain[bottom * columns + i] - a) * (sy - top)
                }
                source.getPixels(pixels, 0, w, 0, y, w, 1)
                for (x in pixels.indices) {
                    val left = xs[x].toInt()
                    val delta = row[minOf(left + 1, columns - 1)] - row[left]
                    val factor = row[left] + delta * (xs[x] - left)
                    val p = pixels[x]
                    val r = Color.red(p)
                    val g = Color.green(p)
                    val b = Color.blue(p)
                    val peak = maxOf(r, g, b)
                    if (peak <= black) continue
                    // Roll off near black and cap all channels together to avoid hue shifts.
                    val amount = minOf(1f, (peak - black) / 60f)
                    // The blurred field can straddle a shadow edge. Never lift its bright
                    // side past the estimated substrate level or clip a colour channel.
                    val ceiling = maxOf(1f, target.toFloat() / peak)
                    val k = minOf(ceiling, 1f + (factor - 1f) * amount)
                    pixels[x] = Color.argb(Color.alpha(p), (r * k).roundToInt(),
                        (g * k).roundToInt(), (b * k).roundToInt())
                }
                result.setPixels(pixels, 0, w, 0, y, w, 1)
            }
            return result
        } catch (failure: Throwable) {
            result.recycle()
            throw failure
        }
    }
}
