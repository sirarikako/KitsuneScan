package com.kitsunescan.engine.renderer

import com.kitsunescan.restoration.BinaryReference
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer

class BinaryPreviewGridTest {
    @Test fun oddGridPreservesSinglePixelInkAndExactCoordinates() {
        val width = 7
        val height = 5
        val ink = setOf(0 to 0, 3 to 2, 6 to 4)
        val pixels = ByteArray((width * height + 7) / 8)
        for ((x, y) in ink) {
            val i = y * width + x
            pixels[i / 8] = (pixels[i / 8].toInt() or (1 shl (i % 8))).toByte()
        }
        val bytes = ByteBuffer.allocate(12 + pixels.size)
            .putInt(0x4b425231).putInt(width).putInt(height).put(pixels).array()
        val reference = BinaryReference.read(ByteArrayInputStream(bytes), width, height)
        for (y in 0 until height) for (x in 0 until width) {
            assertEquals((x to y) in ink, BinaryPreviewGrid.isBlack(reference, x, y, width, height))
        }
        val reduced = (0 until 3).flatMap { y ->
            (0 until 4).mapNotNull { x -> (x to y).takeIf { BinaryPreviewGrid.isBlack(reference, x, y, 4, 3) } }
        }
        assertEquals(setOf(0 to 0, 2 to 1, 3 to 2), reduced.toSet())
    }

    @Test fun pendingPreviewCannotBeAppliedEvenWhenValuesMatch() {
        val edit = com.kitsunescan.feature.editor.CandidateQualityEdit(
            com.kitsunescan.engine.ai.QualityPreset.BALANCED,
            com.kitsunescan.restoration.QualityComposition()
        )
        assertFalse(edit.pending)
        assertTrue(edit.copy(dragging = true).pending)
        assertTrue(edit.copy(composition = edit.composition.copy(handwritingThreshold = 0.65f)).pending)
        assertTrue(edit.copy(preset = com.kitsunescan.engine.ai.QualityPreset.PRESERVE_CONTENT).pending)
    }
}
