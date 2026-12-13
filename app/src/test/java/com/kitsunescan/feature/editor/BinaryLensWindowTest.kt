package com.kitsunescan.feature.editor

import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.kitsunescan.engine.renderer.BinaryPreviewGrid
import com.kitsunescan.engine.renderer.BrushReference
import com.kitsunescan.restoration.BinaryReference
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class BinaryLensWindowTest {
    private val grid = IntSize(4096, 2048)
    private val page = Rect(-3500f, -1500f, 4692f, 2596f)
    private val lens = Size(192f, 144f)

    @Test fun fineWhiteGapsAreNotRecoverableFromTheOverview() {
        val bits = ByteArray(grid.width * grid.height / 8) { 0x55 }
        val bytes = ByteBuffer.allocate(12 + bits.size).putInt(0x4b425231)
            .putInt(grid.width).putInt(grid.height).put(bits).array()
        val data = BinaryReference.read(bytes.inputStream(), grid.width, grid.height)
        val packed = BrushReference.Packed(data)
        assertEquals(0, (0 until 2048).count { !BinaryPreviewGrid.isBlack(data, it, 0, 2048, 1024) })
        var white = 0
        for (x in 0 until grid.width step 64) {
            val target = page.topLeft + Offset((x + 32) * 2f, 2048f)
            val window = binaryLensWindow(page, target, lens, 1.5f, grid)
            assertEquals(IntRect(x, 1000, x + 64, 1048), window)
            for (sx in window.left until window.right) {
                val pixel = packed.nativePixel(sx, 1024)
                assertEquals(packed.sample(sx, 1024, grid.width, grid.height), pixel)
                if (pixel == Color.WHITE) white++
            }
        }
        assertEquals(2048, white)
    }

    @Test fun cornersClipWithoutMovingTheBrushAndFractionalBoundsRoundOutward() {
        fun window(point: Offset) = binaryLensWindow(page, point, lens, 1.5f, grid)
        assertEquals(IntRect(0, 0, 32, 24), window(page.topLeft))
        assertEquals(IntRect(4064, 0, 4096, 24), window(page.topRight))
        assertEquals(IntRect(0, 2024, 32, 2048), window(page.bottomLeft))
        assertEquals(IntRect(4064, 2024, 4096, 2048), window(page.bottomRight))
        assertEquals(IntRect(2016, 999, 2081, 1048), window(page.center + Offset(.5f, -.5f)))
        assertTrue(window(page.topLeft - Offset(100f, 100f)).isEmpty)
    }
}
