package com.kitsunescan.feature.idcard

import android.graphics.*
import android.graphics.pdf.PdfDocument
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withRotation
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.engine.output.PrintLayout
import com.kitsunescan.engine.renderer.PageRenderer
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import kotlin.math.roundToInt

/** Draw in the same local coordinate space for phone, PNG, PDF and print. */
internal fun drawFace(canvas: Canvas, bitmap: Bitmap, face: Face, box: RectF, lines: List<String>,
                      cornerFraction: Float = 0f) {
    val checkpoint = canvas.save()
    try {
        canvas.translate(box.centerX(), box.centerY())
        val w = box.width()
        val h = box.height()
        if (w <= 0 || h <= 0) return
        // Clip the physical slot before rotating the source. Preview uses its Surface clip.
        val radius = w * cornerFraction
        if (radius > 0f) {
            canvas.clipPath(Path().apply {
                addRoundRect(-w / 2, -h / 2, w / 2, h / 2, radius, radius, Path.Direction.CW)
            })
        }
        val horizontal = face.turns % 2 == 0
        val dx = (if (horizontal) w else h) / 2
        val dy = (if (horizontal) h else w) / 2
        canvas.withRotation(90f * face.turns) {
            drawBitmap(bitmap, null, RectF(-dx, -dy, dx, dy),
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        }
        if (lines.isEmpty()) return
        // Use the actual drawn area: portrait, square and unusually narrow slots need
        // both horizontal AND vertical bounds after the fixed watermark rotation.
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(128, 105, 105, 105)
            textAlign = Paint.Align.CENTER
            textSize = minOf(w, h) * .0963f
        }
        canvas.rotate(-25f)
        val base = ink.textSize
        val spacing = ink.fontSpacing
        val extentY = spacing * lines.size / 2
        // Bounding box of an axis-aligned text block after rotation by 25 degrees.
        val cos = .9063078f
        val sin = .4226183f
        val safeWidth = minOf((w * .9f - 2 * extentY * sin) / cos,
            (h * .9f - 2 * extentY * cos) / sin, w * .8f).coerceAtLeast(0f)
        lines.forEachIndexed { i, line ->
            ink.textSize = base
            ink.textSize *= minOf(1f, safeWidth / ink.measureText(line).coerceAtLeast(.000001f))
            val center = -(ink.ascent() + ink.descent()) / 2
            canvas.drawText(line, 0f, center + (i - (lines.size - 1) / 2f) * spacing, ink)
        }
    } finally {
        canvas.restoreToCount(checkpoint)
    }
}

internal class CardArtwork(private val renderer: PageRenderer, val plan: CardPlan,
                          private val sources: Map<String, RenderSnapshot>,
                          private val photos: Map<String, CardPhoto> = emptyMap()) {
    init {
        plan.validate()
        plan.activeFaces.occupied.forEach { face ->
            val photo = photos[face.id]
            if (photo != null) {
                require(photo.id == face.id && face.id !in sources)
                require(face.width == photo.width && face.height == photo.height)
                return@forEach
            }
            val page = sources.getValue(face.id)
            require(page.page.id == face.id && page.restoration?.actualBackend != "MOCK")
            require(face.width == page.geometry.width && face.height == page.geometry.height)
        }
    }

    // Render only the needed card detail, sequentially, never export a preview bitmap.
    private suspend fun draw(canvas: Canvas, cornerFraction: Float, convert: (Double) -> Float) {
        canvas.drawColor(Color.WHITE)
        for ((side, mm) in plan.slots) {
            val face = plan.activeFaces[side] ?: continue
            currentCoroutineContext().ensureActive()
            val image = photos[face.id]?.decode(plan.detailEdge(face))
                ?: renderer.render(sources.getValue(face.id),
                RenderSpec(maxEdge = plan.detailEdge(face)))
            var corrected: Bitmap? = null
            try {
                currentCoroutineContext().ensureActive()
                if (face.lightingEnabled) corrected = plan.lighting[face.id]?.corrected(image)
                drawFace(canvas, corrected ?: image, face, RectF(convert(mm.left), convert(mm.top),
                    convert(mm.right), convert(mm.bottom)), plan.lines, cornerFraction)
            } finally {
                corrected?.recycle()
                image.recycle()
            }
        }
        currentCoroutineContext().ensureActive()
    }

    suspend fun png(out: OutputStream) {
        val paper = plan.paper
        val bitmap = createBitmap(rasterPixels(paper.width), rasterPixels(paper.height))
        try {
            draw(Canvas(bitmap), cornerFraction = 0f) { (it * CARD_DPI / 25.4).toFloat() }
            val encoded = DensityStream(out)
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, encoded))
            check(encoded.tagged)
            currentCoroutineContext().ensureActive()
        } finally { bitmap.recycle() }
    }

    suspend fun pdf(out: OutputStream) {
        val paper = plan.paper
        val pdf = PdfDocument()
        try {
            val info = PdfDocument.PageInfo.Builder(PrintLayout.points(paper.width).roundToInt(),
                PrintLayout.points(paper.height).roundToInt(), 1).create()
            val page = pdf.startPage(info)
            try {
                draw(page.canvas, plan.spec.type.cornerFraction) { PrintLayout.points(it).toFloat() }
            } finally { pdf.finishPage(page) }
            pdf.writeTo(out)
            currentCoroutineContext().ensureActive()
        } finally { pdf.close() }
    }
}

// Bitmap.compress does not expose physical PNG resolution. Replace any existing pHYs
// and inject the 300 DPI metric equivalent before IDAT, streaming the payload unchanged.
private class DensityStream(private val target: OutputStream) : OutputStream() {
    var tagged = false
        private set
    private var remaining = 8 // signature
    private val header = ByteBuffer.allocate(8)
    private var skip = false

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(bytes: ByteArray, off: Int, len: Int) {
        var i = off
        while (i < off + len) {
            if (remaining > 0) {
                val n = minOf(remaining, off + len - i)
                if (!skip) target.write(bytes, i, n)
                i += n
                remaining -= n
            } else {
                val n = minOf(header.remaining(), off + len - i)
                header.put(bytes, i, n)
                i += n
                if (header.hasRemaining()) continue
                remaining = header.getInt(0) + 4 // includes trailing CRC
                val type = String(header.array(), 4, 4, Charsets.US_ASCII)
                skip = type == "pHYs"
                if (!tagged && type == "IDAT") {
                    val ppm = (CARD_DPI / .0254).roundToInt()
                    val payload = ByteBuffer.allocate(13).put("pHYs".toByteArray())
                        .putInt(ppm).putInt(ppm).put(1.toByte()).array()
                    val crc = CRC32().apply { update(payload) }.value.toInt()
                    target.write(ByteBuffer.allocate(21).putInt(9).put(payload).putInt(crc).array())
                    tagged = true
                }
                if (!skip) target.write(header.array())
                header.clear()
            }
        }
    }
}
