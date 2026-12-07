package com.kitsunescan.feature.editor

import android.graphics.Matrix
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kitsunescan.core.data.GeometryRow
import com.kitsunescan.engine.renderer.CropFrame
import com.kitsunescan.engine.renderer.GeometryEdits
import com.kitsunescan.engine.renderer.Quad
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GeometrySessionTest {
    private val original = GeometryRow("geometry", "page", 1200, 1700, """{"type":"identity"}""",
        120.0, 170.0, "IMAGE")

    @Test fun previewMatrixMatchesFormalResultDuringContinuousAdjustments() {
        val initial = GeometryEdits.flip(GeometryEdits.rotateRight(
            GeometryEdits.perspective(original, listOf(.04f, .08f, .96f, .05f, .91f, .97f, .02f, .89f))), true)
        val session = GeometrySession(initial)
        session.drag(0, .1f, .12f, session.preview().aspect)
        val rectangle = session.result()
        session.togglePerspective()
        assertEquals(rectangle.physicalWidthMm, session.result().physicalWidthMm)
        session.drag(1, .95f, .08f, session.preview().aspect)
        val perspective = session.result()
        val originalToSource = Matrix()
        assertTrue(Quad.parse(initial.transformJson).matrixTo(1f, 1f).invert(originalToSource))
        for (tick in -150..150) {
            session.straighten(tick / 10f)
            val viewport = session.preview()
            val formal = session.result()
            assertEquals(viewport.width, formal.width)
            assertEquals(viewport.height, formal.height)
            val expected = Matrix(originalToSource).apply {
                postConcat(Quad.parse(formal.transformJson).matrixTo(1f, 1f))
            }
            val sample = floatArrayOf(.1f, .1f, .5f, .5f, .9f, .9f, .2f, .7f)
            val actual = sample.copyOf()
            expected.mapPoints(sample)
            viewport.matrix.mapPoints(actual)
            assertArrayEquals(sample, actual, .0002f)
        }
        session.straighten(0f)
        assertEquals(perspective.transformJson, session.result().transformJson)

        session.straighten(8.14f)
        session.togglePerspective()
        val beforeCrop = session.result()
        session.drag(0, .15f, .11f, session.preview().aspect)
        val cropped = session.result()
        assertTrue(cropped.width < beforeCrop.width)
        assertTrue(cropped.height < beforeCrop.height)
        assertNull(cropped.physicalWidthMm)
        session.transform(GeometryEdits::rotateRight)
        session.transform { GeometryEdits.flip(it, false) }
        assertEquals(cropped.height, session.result().width)
        assertEquals(cropped.width, session.result().height)
        session.reset()
        assertEquals(initial, session.result())
    }

    @Test fun ratioRetainsAreaAndFreeKeepsExistingFrame() {
        val session = GeometrySession(original)
        val aspect = session.preview().aspect
        session.drag(0, .15f, .25f, aspect)
        session.drag(2, .78f, .88f, aspect)
        val before = session.points
        session.chooseRatio(CropRatio.SQUARE, aspect)
        val squared = session.points
        assertEquals((before[0] + before[2]) / 2, (squared[0] + squared[2]) / 2, .0001f)
        assertEquals((before[1] + before[5]) / 2, (squared[1] + squared[5]) / 2, .0001f)
        assertEquals(1f, (squared[2] - squared[0]) * aspect / (squared[5] - squared[1]), .0001f)
        session.chooseRatio(CropRatio.FREE, aspect)
        assertEquals(squared, session.points)

        val paper = CropRatio.PAPER_PORTRAIT.resolve(aspect)!!
        assertEquals(paper, CropRatio.ORIGINAL.resolve(paper)!!, 0f)
        session.chooseRatio(CropRatio.PAPER_PORTRAIT, paper)
        assertEquals(CropRatio.PAPER_PORTRAIT, session.ratio)
        session.chooseRatio(CropRatio.ORIGINAL, paper)
        assertEquals(CropRatio.ORIGINAL, session.ratio)
    }

    @Test fun invalidPerspectiveCannotReplaceAValidGeometry() {
        val session = GeometrySession(original)
        val aspect = session.preview().aspect
        session.togglePerspective()
        session.drag(0, .9f, .9f, aspect)
        assertFalse(session.canApply)
        session.togglePerspective()
        assertTrue(session.perspective)
        assertNull(session.ratioFrame(CropRatio.SQUARE, aspect))
        session.drag(0, .1f, .12f, aspect)
        assertTrue(session.canApply)
        val corrected = session.result()
        session.togglePerspective()
        assertFalse(session.perspective)
        assertEquals(corrected.transformJson, session.result().transformJson)
    }

    @Test fun picksEachCornerFromInsideAndOutsideAndKeepsLensClear() {
        val size = Size(360f, 480f)
        val image = fittedGeometryImage(size, .75f, 24f)
        val corners = listOf(image.topLeft, image.topRight, image.bottomRight, image.bottomLeft)
        val inward = listOf(Offset(12f, 12f), Offset(-12f, 12f), Offset(-12f, -12f), Offset(12f, -12f))
        corners.forEachIndexed { i, corner ->
            assertEquals(i, geometryCornerAt(corner + inward[i], image, CropFrame().points(), 48f))
            assertEquals(i, geometryCornerAt(corner - inward[i], image, CropFrame().points(), 48f))
            val left = i == 0 || i == 3
            val lens = geometryLensCenter(size, 60f, 8f, 24f, corner, corner - inward[i], left)!!
            assertEquals(68f, lens.y, 0f)
            assertEquals(if (left) 292f else 68f, lens.x, 0f)
        }
        assertNull(geometryCornerAt(image.center, image, CropFrame().points(), 48f))
    }
}
