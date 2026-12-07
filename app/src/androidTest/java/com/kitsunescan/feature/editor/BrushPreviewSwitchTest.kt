package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kitsunescan.engine.renderer.Adjustment
import com.kitsunescan.engine.renderer.BrushPoint
import com.kitsunescan.engine.renderer.BrushStroke
import com.kitsunescan.engine.renderer.BrushTool
import com.kitsunescan.engine.renderer.MaskRect
import com.kitsunescan.engine.renderer.PageRenderer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BrushPreviewSwitchTest {
    @Test
    fun displaysOnlyCompleteFramesWhenZoomAndEditsRace() = runBlocking {
        val low = images(128)
        val high = images(256)
        val empty = BrushFrame(emptyList(), null)
        val erase = BrushFrame(listOf(stroke(BrushTool.ERASE)), null)
        val restored = BrushFrame(erase.added + stroke(BrushTool.RESTORE), null)
        val lowBase = BrushPreviewFrame(low)
        val highBase = BrushPreviewFrame(high)
        val lowErased = render(lowBase, erase)
        val lowRestored = render(lowErased, restored)
        val highErased = render(highBase, erase)
        val highRestored = render(highErased, restored)
        var visible = BrushPreviewState()

        visible = visible.publish(lowErased, erase, low, updating = null)
        assertSame(lowErased, visible.displayed)
        assertEquals(Color.WHITE, visible.displayed!!.patches.getValue(0 to 0).bitmap.getPixel(0, 0))

        // HD completes its base after the user has already erased part of the page.
        assertSame(visible, visible.publish(highBase, erase, high, updating = null))
        visible = visible.publish(lowRestored, restored, high, updating = low)
        assertSame(lowRestored, visible.displayed)
        assertSame(visible, visible.publish(highErased, restored, high, updating = null))
        // Zooming back out invalidates even a complete HD render of the right strokes.
        assertSame(visible, visible.publish(highRestored, restored, low, updating = null))

        visible = visible.publish(highRestored, restored, high, updating = null)
        assertSame(highRestored, visible.displayed)
        assertEquals(Color.BLACK, visible.displayed!!.patches.getValue(0 to 0).bitmap.getPixel(0, 0))
        assertSame(visible, visible.publish(lowRestored, restored, high, updating = low))

        // Undo and zoom-out overlap. The HD frame stays intact until low has the undo.
        assertSame(visible, visible.publish(lowBase, erase, low, updating = null))
        assertSame(visible, visible.publish(lowRestored, erase, low, updating = null))
        visible = visible.publish(highErased, erase, low, updating = high)
        visible = visible.publish(lowErased, erase, low, updating = null)
        assertSame(lowErased, visible.displayed)

        // Cancelled/failed load leaves low preferred, so a late HD completion has no owner.
        assertSame(visible, visible.publish(highErased, erase, low, updating = null))
        visible = visible.publish(lowBase, empty, low, updating = low)
        assertEquals(empty, visible.displayed!!.frame)
        assertTrueWithoutPatches(visible)
    }

    @Test
    fun drawingProgressCannotBePublishedAfterCancellationOrUndo() = runBlocking {
        val low = images(128)
        val base = BrushPreviewFrame(low)
        val erase = stroke(BrushTool.ERASE)
        val active = BrushFrame(emptyList(), erase)
        val moved = active.copy(active = erase.copy(paths = listOf(erase.paths.single() + BrushPoint(.3f, .3f))))
        val drawn = render(base, active)
        val visible = BrushPreviewState(base)
        assertSame(drawn, visible.publish(drawn, moved, low, updating = low).displayed)
        assertSame(visible, visible.publish(drawn, base.frame, low, updating = low))
        // Lift moves the same stroke into the committed list without changing its pixels.
        assertSame(drawn, visible.publish(drawn, BrushFrame(listOf(erase), null), low, updating = low).displayed)
        assertSame(visible, visible.publish(drawn, moved, low, updating = null))
        assertTrueWithoutPatches(BrushPreviewState(render(drawn, base.frame)))
    }

    private fun assertTrueWithoutPatches(state: BrushPreviewState) {
        assertEquals(emptySet<Pair<Int, Int>>(), state.displayed!!.patches.keys)
    }

    private fun stroke(tool: BrushTool) =
        BrushStroke(tool, .025f, MaskRect(0f, 0f, 1f, 1f), listOf(listOf(BrushPoint(.2f, .2f))))

    private fun images(edge: Int): BrushImages {
        val bitmap = Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888)
        return BrushImages(PageRenderer.BrushPreview(bitmap, null, 255, Adjustment()), bitmap, bitmap)
    }

    private suspend fun render(previous: BrushPreviewFrame, frame: BrushFrame) =
        renderBrushFrame(previous, frame) { _, strokes, area ->
            Bitmap.createBitmap(area.width(), area.height(), Bitmap.Config.ARGB_8888).apply {
                eraseColor(if (strokes.last().tool == BrushTool.ERASE) Color.WHITE else Color.BLACK)
            }
        }
}
