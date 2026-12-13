package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kitsunescan.engine.renderer.*
import com.kitsunescan.restoration.BinaryReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer

@RunWith(AndroidJUnit4::class)
class BinaryBrushLensTest {
    private val width = 4096
    private val height = 2048
    private val size = Size(192f, 144f)
    private val page = Rect(-3500f, -1500f, 4692f, 2596f)
    private val reference = run {
        val bits = ByteArray(width * height / 8) { 0x55 }
        val bytes = ByteBuffer.allocate(12 + bits.size)
            .putInt(0x4b425231).putInt(width).putInt(height).put(bits).array()
        BrushReference.Packed(BinaryReference.read(bytes.inputStream(), width, height))
    }

    private fun draw(lens: BinaryBrushLens, target: Offset): Bitmap {
        val result = Bitmap.createBitmap(192, 144, Bitmap.Config.ARGB_8888)
        result.eraseColor(Color.MAGENTA)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(result.asImageBitmap()), size) {
            withTransform({
                translate(center.x - target.x, center.y - target.y)
                scale(1.5f, 1.5f, pivot = target)
            }) { lens.draw(this, page, target, 1.5f) }
        }
        return result
    }

    @Test fun magnifiedNativeStripesMatchActualRestorePatchAndStayRegisteredAtEdges() = runBlocking {
        val lens = BinaryBrushLens(reference)
        val restored = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        val stroke = BrushStroke(BrushTool.RESTORE, .05f, MaskRect(0f, 0f, 1f, 1f),
            listOf(listOf(BrushPoint(.5f, .5f))))
        BrushStrokes.paint(restored, android.graphics.Rect(2016, 1000, 2080, 1048),
            width, height, listOf(stroke), reference, null)
        val center = draw(lens, page.center)
        for (x in 0 until 64) {
            assertEquals(if (x % 2 == 0) Color.BLACK else Color.WHITE, restored.getPixel(x, 24))
            assertEquals(restored.getPixel(x, 24), center.getPixel(x * 3 + 1, 73))
        }
        val start = draw(lens, page.topLeft)
        assertEquals(Color.MAGENTA, start.getPixel(95, 73))
        assertEquals(Color.MAGENTA, start.getPixel(97, 71))
        assertEquals(Color.BLACK, start.getPixel(97, 73))
        assertEquals(Color.WHITE, start.getPixel(100, 73))
        val end = draw(lens, page.bottomRight)
        assertEquals(Color.WHITE, end.getPixel(94, 70))
        assertEquals(Color.MAGENTA, end.getPixel(96, 70))
        assertEquals(Color.MAGENTA, end.getPixel(94, 72))
    }

    @Test fun bufferIsLensSizedEvenForWholePageAndReusedAcrossStrokes() {
        val lens = BinaryBrushLens(reference)
        val buffer = lens.decode(IntRect(0, 0, width, height), size)
        assertEquals(Bitmap.Config.RGB_565, buffer.config)
        assertTrue(buffer.allocationByteCount <= 196 * 146 * 2)
        repeat(64) { i ->
            val left = i * 64
            val window = IntRect(left, 1000, left + 64, 1048)
            assertSame(buffer, lens.decode(window, size))
            assertSame(buffer, lens.decode(window, size))
            assertEquals(Color.BLACK, buffer.getPixel(0, 0))
            assertEquals(Color.WHITE, buffer.getPixel(63, 0))
        }
    }
}
