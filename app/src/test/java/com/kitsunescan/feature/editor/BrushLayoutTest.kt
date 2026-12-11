package com.kitsunescan.feature.editor

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrushLayoutTest {
    @Test
    fun comparisonKeepsPageGeometryAndClipsBrushToVisibleResult() {
        val canvas = Rect(0f, 0f, 400f, 320f)
        val viewport = BrushViewport(split = .625f, anchor = CanvasAnchor(Offset(.55f, .475f), 2f))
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

        assertEquals(260f, split.originalArea.right, .001f)
        assertEquals(260f, split.resultArea.left, .001f)
        assertEquals(400f, split.resultArea.right, .001f)
        val clip = checkNotNull(split.clip)
        assertEquals(.625f, clip.left, .001f)
        assertEquals(.225f, clip.top, .001f)
        assertEquals(.8f, clip.right, .001f)
        assertEquals(.725f, clip.bottom, .001f)
    }
}
