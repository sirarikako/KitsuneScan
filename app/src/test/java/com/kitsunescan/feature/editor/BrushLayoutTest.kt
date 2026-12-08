package com.kitsunescan.feature.editor

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.kitsunescan.engine.renderer.MaskRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrushLayoutTest {
    @Test
    fun comparisonKeepsPageGeometryAndClipsBrushToVisibleResult() {
        val canvas = Rect(0f, 0f, 400f, 320f)
        val viewport = BrushViewport(split = .625f, zoom = 2f, pan = Offset(-40f, 16f))
        val result = BrushLayout(canvas, 400, 320, viewport)
        val split = BrushLayout(canvas, 400, 320, viewport, sliding = true)
        val original = BrushLayout(canvas, 400, 320, viewport, sliding = true, showingOriginal = true)

        assertEquals(result.resultPage, split.resultPage)
        assertEquals(result.resultPage, original.resultPage)
        assertEquals(canvas, result.resultArea)
        assertEquals(canvas, original.originalArea)
        assertEquals(Rect.Zero, result.originalArea)
        assertEquals(Rect.Zero, original.resultArea)
        assertNull(original.clip)

        assertEquals(Rect(0f, 0f, 260f, 320f), split.originalArea)
        assertEquals(Rect(260f, 0f, 400f, 320f), split.resultArea)
        assertEquals(MaskRect(.625f, .225f, .8f, .725f), split.clip)
    }
}
