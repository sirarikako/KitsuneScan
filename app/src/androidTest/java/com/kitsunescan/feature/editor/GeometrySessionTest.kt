package com.kitsunescan.feature.editor

import android.graphics.Matrix
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kitsunescan.core.data.GeometryRow
import com.kitsunescan.core.data.hasEquivalentCropGeometry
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

    private fun reopen(row: GeometryRow) = GeometrySession(row, original.width, original.height)

    private fun assertMapping(session: GeometrySession) {
        val viewport = session.preview()
        val formal = session.result()
        val expected = Quad.parse(formal.transformJson).matrixTo(1f, 1f)
        val actual = Matrix(viewport.matrix).apply { postConcat(Quad(session.points).matrixTo(1f, 1f)) }
        val sample = Quad.parse(formal.transformJson).points.toFloatArray()
        val mapped = sample.copyOf()
        expected.mapPoints(sample)
        actual.mapPoints(mapped)
        assertArrayEquals(sample, mapped, .0003f)
        assertEquals(8, viewport.sourceBoundary.size)
    }

    @Test fun firstCropReopensAndExpandsWithoutResamplingOrRoundingDrift() {
        val session = reopen(original)
        session.drag(0, .1234f, .21f, session.preview().aspect)
        session.drag(2, .8176f, .89f, session.preview().aspect)
        val cropped = session.result()
        val points = session.points
        assertEquals(833, cropped.width)
        assertEquals(1156, cropped.height)
        assertMapping(session)
        var saved = cropped
        repeat(12) {
            val reopened = reopen(saved)
            assertEquals(saved, reopened.result())
            assertArrayEquals(points.toFloatArray(), reopened.points.toFloatArray(), .00001f)
            reopened.drag(0, .08f, .16f, reopened.preview().aspect)
            assertTrue(reopened.result().width > saved.width)
            val expanded = reopen(reopened.result())
            expanded.drag(0, points[0], points[1], expanded.preview().aspect)
            saved = expanded.result()
            assertTrue(cropped.hasEquivalentCropGeometry(saved))
            assertEquals(cropped.physicalWidthMm!!, saved.physicalWidthMm!!, .0001)
            assertEquals(cropped.physicalHeightMm!!, saved.physicalHeightMm!!, .0001)
        }
        val reopened = reopen(saved)
        assertFalse(reopened.restoreNeedsConfirmation)
        reopened.restoreOriginalRange()
        val restored = reopened.result()
        assertTrue(original.hasEquivalentCropGeometry(restored))
        assertEquals(120.0, restored.physicalWidthMm!!, .0001)
        assertEquals(170.0, restored.physicalHeightMm!!, .0001)
        reopened.reset()
        assertEquals(saved, reopened.result())
    }

    @Test fun rotateAndBothFlipsKeepFullSourceAndSavedCrop() {
        val session = reopen(original)
        session.drag(0, .2f, .15f, session.preview().aspect)
        val cropped = session.result()
        session.transform(GeometryEdits::rotateRight)
        session.transform { GeometryEdits.flip(it, true) }
        session.transform { GeometryEdits.flip(it, false) }
        val oriented = session.result()
        val expected = GeometryEdits.flip(GeometryEdits.flip(GeometryEdits.rotateRight(cropped), true), false)
        assertTrue(expected.hasEquivalentCropGeometry(oriented))
        val reopened = reopen(oriented)
        assertEquals(oriented, reopened.result())
        assertEquals(original.height, reopened.preview().width)
        assertEquals(original.width, reopened.preview().height)
        assertMapping(reopened)
        reopened.restoreOriginalRange()
        val expectedFull = GeometryEdits.flip(GeometryEdits.flip(GeometryEdits.rotateRight(original), true), false)
        assertTrue(expectedFull.hasEquivalentCropGeometry(reopened.result()))
        assertEquals(170.0, reopened.result().physicalWidthMm!!, .0001)
        assertEquals(120.0, reopened.result().physicalHeightMm!!, .0001)
    }

    @Test fun legacyPerspectiveAndStraightenRemainEditableInFullSourceSpace() {
        val corrected = GeometryEdits.perspective(original, listOf(.12f, .15f, .87f, .12f, .85f, .83f, .15f, .86f))
        val initial = GeometryEdits.flip(GeometryEdits.rotateRight(corrected), true)
        for (row in listOf(initial, GeometryEdits.straighten(initial, 7.3f),
            GeometryEdits.straighten(GeometryEdits.crop(original, .1f, .1f, .9f, .9f), -6f))) {
            val session = reopen(row)
            assertEquals(row, session.result())
            assertFalse(session.fallbackToSource)
            assertTrue(session.restoreNeedsConfirmation)
            assertMapping(session)
            val seed = session.points
            val frame = cropBounds(seed)
            session.drag(0, frame.left + .03f, frame.top + .04f, session.preview().aspect)
            val smaller = session.result()
            assertTrue(smaller.width < row.width)
            val reopened = reopen(smaller)
            reopened.drag(0, seed[0], seed[1], reopened.preview().aspect)
            assertTrue(row.hasEquivalentCropGeometry(reopened.result()))
            assertMapping(reopened)
            val before = reopened.result()
            reopened.restoreOriginalRange()
            assertTrue(before.hasEquivalentCropGeometry(reopened.result()))
            reopened.restoreOriginalRange(true)
            assertFalse(reopened.restoreNeedsConfirmation)
            assertEquals(original.width.toLong() * original.height, reopened.result().width.toLong() * reopened.result().height)
            assertNull(reopened.result().physicalWidthMm)
        }
    }

    @Test fun projectivePoleFallsBackToExactOriginalFourPointsWithoutSilentReset() {
        val legacy = GeometryEdits.perspective(original, listOf(.45f, .30f, .55f, .30f, .95f, .90f, .05f, .90f))
        val session = reopen(legacy)
        assertTrue(session.fallbackToSource)
        assertTrue(session.perspective)
        assertEquals(legacy, session.result())
        assertArrayEquals(Quad.parse(legacy.transformJson).points.toFloatArray(), session.points.toFloatArray(), .00001f)
        assertMapping(session)
        session.drag(0, .38f, .25f, session.preview().aspect)
        assertTrue(session.canApply)
        assertFalse(legacy.hasEquivalentCropGeometry(session.result()))
        assertMapping(session)
        session.reset()
        assertEquals(legacy, session.result())
        session.restoreOriginalRange(true)
        assertTrue(original.hasEquivalentCropGeometry(session.result()))
    }

    @Test fun continuousStraighteningUsesTheSameSourceMappingAndZeroRestoresGeometry() {
        val initial = GeometryEdits.crop(original, .15f, .18f, .83f, .91f)
        val session = reopen(initial)
        for (tick in -150..150) {
            session.straighten(tick / 10f)
            assertEquals(tick / 10f, session.angle, 0f)
            assertTrue(session.canApply)
            assertMapping(session)
        }
        session.straighten(0f)
        assertEquals(initial, session.result())
        session.straighten(5f)
        val seed = cropBounds(session.points)
        session.drag(0, seed.left + .04f, seed.top + .04f, session.preview().aspect)
        for (degrees in listOf(.1f, 0f, -.1f, .2f, -.2f, -5f, 0f, 5f)) {
            session.straighten(degrees)
            assertEquals(degrees, session.angle, 0f)
            assertTrue(session.canApply)
            assertMapping(session)
        }
        val saved = session.result()
        assertEquals(saved, reopen(saved).result())
        session.reset()
        assertEquals(initial, session.result())
    }

    @Test fun ratioAndPerspectiveRemainEditableAndInvalidSelectionCannotApply() {
        val session = reopen(original)
        val aspect = session.preview().aspect
        session.drag(0, .15f, .25f, aspect)
        session.drag(2, .78f, .88f, aspect)
        session.chooseRatio(CropRatio.SQUARE, aspect)
        assertEquals(session.result().width, session.result().height)
        val squared = session.points
        session.chooseRatio(CropRatio.FREE, aspect)
        assertEquals(squared, session.points)
        session.togglePerspective()
        session.drag(0, .9f, .9f, aspect)
        assertFalse(session.canApply)
        session.togglePerspective()
        assertTrue(session.perspective)
        session.drag(0, .2f, .25f, aspect)
        assertTrue(session.canApply)
        val corrected = session.result()
        session.togglePerspective()
        assertFalse(session.perspective)
        assertTrue(corrected.hasEquivalentCropGeometry(session.result()))
        assertMapping(session)
        session.chooseRatio(CropRatio.SQUARE, session.preview().aspect)
        assertEquals(session.result().width, session.result().height)
        assertMapping(session)
    }

    @Test fun leftRightAndDoubleFlipAreEquivalentEvenWithNewIds() {
        val session = reopen(original)
        session.transform(GeometryEdits::rotateLeft)
        val sample = floatArrayOf(.2f, .3f)
        session.preview().matrix.mapPoints(sample)
        assertArrayEquals(floatArrayOf(.3f, .8f), sample, .0001f)
        session.transform(GeometryEdits::rotateRight)
        assertTrue(original.hasEquivalentCropGeometry(session.result()))
        repeat(2) { session.transform { GeometryEdits.flip(it, false) } }
        assertTrue(original.hasEquivalentCropGeometry(session.result()))
    }

    @Test fun ratioOptionsPreserveSelectionAndApplyPerspectiveInEditOrder() {
        val session = reopen(original)
        val aspect = session.preview().aspect
        session.drag(0, .15f, .25f, aspect)
        session.drag(2, .78f, .88f, aspect)
        val before = cropBounds(session.points)
        session.chooseRatio(CropRatio.SQUARE, aspect)
        val square = cropBounds(session.points)
        assertEquals((before.left + before.right) / 2, (square.left + square.right) / 2, .0001f)
        assertEquals((before.top + before.bottom) / 2, (square.top + square.bottom) / 2, .0001f)
        assertEquals(1f, (square.right - square.left) * aspect / (square.bottom - square.top), .0001f)
        session.chooseRatio(CropRatio.PAPER_PORTRAIT, aspect)
        assertEquals(CropRatio.PAPER_PORTRAIT, session.ratio)
        session.chooseRatio(CropRatio.ORIGINAL, session.preview().aspect)
        assertEquals(CropRatio.ORIGINAL, session.ratio)
        session.straighten(4f)
        assertEquals(CropRatio.ORIGINAL, session.ratio)
        session.straighten(0f)
        for (option in listOf(CropRatio.FREE, CropRatio.SQUARE)) {
            val perspective = reopen(original)
            perspective.togglePerspective()
            perspective.drag(0, .12f, .16f, perspective.preview().aspect)
            val corrected = perspective.result()
            perspective.chooseRatio(option, perspective.preview().aspect)
            assertFalse(perspective.perspective)
            assertEquals(option, perspective.ratio)
            assertTrue(corrected.hasEquivalentCropGeometry(perspective.base))
            if (option == CropRatio.FREE) assertEquals(perspective.base, perspective.result())
            else assertEquals(perspective.result().width, perspective.result().height)
            assertMapping(perspective)
        }
        val order = reopen(original)
        order.drag(0, .2f, .25f, aspect)
        val crop = order.result()
        order.straighten(-5f)
        assertTrue(crop.hasEquivalentCropGeometry(order.base))
        assertTrue(GeometryEdits.straighten(crop, -5f).hasEquivalentCropGeometry(order.result()))
    }

    @Test fun restoreFullRangeThenStraightenDoesNotReusePreviousCrop() {
        val cropped = GeometryEdits.crop(original, .2f, .2f, .8f, .8f)
        val session = reopen(cropped)
        session.straighten(5f)
        val frame = cropBounds(session.points)
        session.drag(0, frame.left + .03f, frame.top + .03f, session.preview().aspect)
        session.straighten(0f)
        assertFalse(session.restoreNeedsConfirmation)
        session.restoreOriginalRange()
        assertTrue(original.hasEquivalentCropGeometry(session.result()))
        session.straighten(5f)
        assertTrue(GeometryEdits.straighten(original, 5f).hasEquivalentCropGeometry(session.result()))
        assertMapping(session)
    }

    @Test fun minimumCropDoesNotShrinkAgainOnReentry() {
        var saved = original
        repeat(8) {
            val session = reopen(saved)
            session.drag(2, .001f, .001f, session.preview().aspect)
            saved = session.result()
            assertEquals(60, saved.width)
            assertEquals(85, saved.height)
        }
        val tiny = GeometryEdits.perspective(original,
            listOf(.1f, .1f, .12f, .1f, .12f, .12f, .1f, .12f))
        val legacy = reopen(tiny)
        assertEquals(tiny, legacy.result())
        legacy.drag(2, .101f, .101f, legacy.preview().aspect)
        assertTrue(legacy.result().width >= tiny.width)
        assertTrue(legacy.result().height >= tiny.height)
        legacy.drag(2, .3f, .3f, legacy.preview().aspect)
        assertTrue(legacy.result().width > tiny.width)
        assertTrue(legacy.result().height > tiny.height)
    }

    @Test fun originalRatioUsesSourceOrientationAndSurvivesStraighten() {
        val session = reopen(original)
        session.straighten(10f)
        fun assertRatio(target: Float) {
            assertEquals(CropRatio.ORIGINAL, session.ratio)
            val bounds = cropBounds(session.points)
            assertEquals(target, (bounds.right - bounds.left) * session.preview().aspect /
                (bounds.bottom - bounds.top), .0001f)
            assertMapping(session)
        }
        session.chooseRatio(CropRatio.ORIGINAL, session.preview().aspect)
        assertRatio(1200f / 1700f)
        session.straighten(8f)
        assertRatio(1200f / 1700f)
        val before = session.viewportReset
        session.transform(GeometryEdits::rotateRight)
        assertEquals(before + 1, session.viewportReset)
        session.chooseRatio(CropRatio.ORIGINAL, session.preview().aspect)
        assertRatio(1700f / 1200f)
        session.transform { GeometryEdits.flip(it, true) }
        assertEquals(before + 2, session.viewportReset)
        session.chooseRatio(CropRatio.ORIGINAL, session.preview().aspect)
        assertRatio(1700f / 1200f)
    }

    @Test fun correctedPerspectiveCanBeInvalidAndRecoveredWithoutLeavingSource() {
        val row = GeometryEdits.straighten(original, 10f)
        val session = reopen(row)
        assertFalse(session.fallbackToSource)
        session.togglePerspective()
        val start = session.points
        val frame = cropBounds(start)
        session.drag(0, frame.left + .85f * (frame.right - frame.left),
            frame.top + .85f * (frame.bottom - frame.top), session.preview().aspect)
        assertFalse(session.canApply)
        session.drag(0, start[0], start[1], session.preview().aspect)
        assertTrue(session.canApply)
        assertEquals(row, session.result())
        session.drag(0, 0f, 0f, session.preview().aspect)
        val sourcePoint = floatArrayOf(session.points[0], session.points[1])
        val inverse = Matrix()
        assertTrue(session.preview().matrix.invert(inverse))
        inverse.mapPoints(sourcePoint)
        assertTrue(sourcePoint.all { it in -.00003f..1.00003f })
    }

    @Test fun historyAndCropCommitSharePixelGeometryEquality() {
        val noisy = original.copy(id = "other", transformJson =
            Quad(listOf(.0000005f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)).json(), physicalWidthMm = 150.0)
        assertTrue(original.hasEquivalentCropGeometry(noisy))
        assertFalse(original.hasEquivalentCropGeometry(noisy.copy(pageId = "different")))
        assertFalse(original.hasEquivalentCropGeometry(noisy.copy(width = original.width - 1)))
        assertFalse(original.hasEquivalentCropGeometry(noisy.copy(transformJson =
            Quad(listOf(.00001f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)).json())))
    }

    @Test fun undoRedoGroupGesturesAndRestoreFullRangeAsOneEdit() {
        val session = reopen(original)
        assertFalse(session.canUndo)
        assertFalse(session.canRedo)
        val first = session.beginEditGesture()
        session.drag(0, .1f, .1f, session.preview().aspect)
        session.drag(0, .2f, .2f, session.preview().aspect)
        assertFalse(session.canUndo)
        session.endEditGesture(first)
        val cropped = session.result()
        assertTrue(session.canUndo)
        val ruler = session.beginEditGesture()
        for (angle in listOf(1f, 3f, 5f)) session.straighten(angle)
        session.endEditGesture(ruler)
        val straight = session.result()
        session.undo()
        assertEquals(0f, session.angle, 0f)
        assertTrue(cropped.hasEquivalentCropGeometry(session.result()))
        session.undo()
        assertEquals(original, session.result())
        assertFalse(session.canUndo)
        session.redo()
        assertTrue(cropped.hasEquivalentCropGeometry(session.result()))
        session.redo()
        assertEquals(5f, session.angle, 0f)
        assertTrue(straight.hasEquivalentCropGeometry(session.result()))
        assertFalse(session.canRedo)
        session.restoreOriginalRange(true)
        assertTrue(original.hasEquivalentCropGeometry(session.result()))
        session.undo()
        assertTrue(straight.hasEquivalentCropGeometry(session.result()))
        session.redo()
        assertTrue(original.hasEquivalentCropGeometry(session.result()))
        session.undo()
        val noOp = session.beginEditGesture()
        session.endEditGesture(noOp)
        assertTrue(session.canRedo)
        session.transform(GeometryEdits::rotateRight)
        assertFalse(session.canRedo)
    }

    @Test fun undoCanRecoverInvalidPerspectiveWithoutCommittingAnything() {
        val session = reopen(original)
        session.togglePerspective()
        val gesture = session.beginEditGesture()
        session.drag(0, .9f, .9f, session.preview().aspect)
        session.endEditGesture(gesture)
        assertFalse(session.canApply)
        assertTrue(session.canUndo)
        session.undo()
        assertTrue(session.canApply)
        assertEquals(original, session.result())
        session.redo()
        assertFalse(session.canApply)
        session.undo()
        assertTrue(session.canApply)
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
