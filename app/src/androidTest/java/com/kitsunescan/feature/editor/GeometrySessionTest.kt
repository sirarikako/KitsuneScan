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
        val quad = Quad.parse(formal.transformJson).points
        // Dense interior samples as well as the exact four selected corners.
        val sample = (quad + (0..8).flatMap { yi -> (0..8).flatMap { xi ->
            val u = xi / 8f; val v = yi / 8f
            (0..1).map { axis ->
                (1 - v) * ((1 - u) * quad[axis] + u * quad[2 + axis]) +
                    v * ((1 - u) * quad[6 + axis] + u * quad[4 + axis])
            }
        } }).toFloatArray()
        val mapped = sample.copyOf()
        expected.mapPoints(sample)
        actual.mapPoints(mapped)
        assertArrayEquals(sample, mapped, .0003f)
        assertEquals(8, viewport.sourceBoundary.size)
    }

    private fun assertFullPerspective(session: GeometrySession, width: Int, height: Int) {
        assertTrue(session.perspective)
        val viewport = session.preview()
        assertEquals(width, viewport.width)
        assertEquals(height, viewport.height)
        assertEquals(width.toFloat() / height, viewport.aspect, .000001f)
        val m = FloatArray(9).also { viewport.matrix.getValues(it) }
        assertEquals(0f, m[Matrix.MPERSP_0], 0f)
        assertEquals(0f, m[Matrix.MPERSP_1], 0f)
        val corners = viewport.sourceBoundary.chunked(2)
        assertTrue(corners.all { point -> point.all { it == 0f || it == 1f } })
        assertEquals(4, corners.toSet().size)
        assertMapping(session)
    }

    @Test fun firstCropReopensAndExpandsWithoutResamplingOrRoundingDrift() {
        val session = reopen(original)
        session.chooseRatio(CropRatio.FREE, session.preview().aspect)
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
            reopened.chooseRatio(CropRatio.FREE, reopened.preview().aspect)
            reopened.drag(0, .08f, .16f, reopened.preview().aspect)
            assertTrue(reopened.result().width > saved.width)
            val expanded = reopen(reopened.result())
            expanded.chooseRatio(CropRatio.FREE, expanded.preview().aspect)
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
        session.chooseRatio(CropRatio.FREE, session.preview().aspect)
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
            assertTrue(session.restoreNeedsConfirmation)
            assertMapping(session)
            val seed = session.points
            assertTrue(session.perspective)
            if (session.angle == 0f) {
                val viewport = session.preview()
                assertFullPerspective(session, viewport.width, viewport.height)
            }
            session.drag(0, seed[0] + .03f, seed[1] + .04f, session.preview().aspect)
            assertTrue(session.canApply)
            val smaller = session.result()
            val reopened = reopen(smaller)
            assertEquals(smaller, reopened.result())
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

    @Test fun extremeTrapezoidReopensWithExactFourPointsOnFullSource() {
        val row = GeometryEdits.perspective(original, listOf(.45f, .30f, .55f, .30f, .95f, .90f, .05f, .90f))
        // Old PR #38 stored the arbitrary perspective quad as its sampling grid.
        val legacy = CropEditBasis(Quad.parse(row.transformJson), row.width.toDouble(),
            row.height.toDouble(), Quad.IDENTITY).attach(row)
        val session = reopen(legacy)
        assertFullPerspective(session, 1200, 1700)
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
        val bounds = cropBounds(session.points)
        val previous = session.points
        session.choosePerspective()
        assertEquals(previous, session.points)
        session.chooseRatio(CropRatio.FREE, aspect)
        assertFalse(session.perspective)
        assertArrayEquals(bounds.points().toFloatArray(), session.points.toFloatArray(), .00001f)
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

    @Test fun ratioOptionsConvertPerspectiveOnOriginalWithoutStagingWarp() {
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
        for (option in listOf(CropRatio.FREE, CropRatio.SQUARE, CropRatio.ORIGINAL)) {
            val perspective = reopen(original)
            perspective.togglePerspective()
            perspective.drag(0, .12f, .16f, perspective.preview().aspect)
            val bounds = cropBounds(perspective.points)
            val previousBase = perspective.base
            perspective.chooseRatio(option, perspective.preview().aspect)
            assertFalse(perspective.perspective)
            assertEquals(option, perspective.ratio)
            assertEquals(previousBase, perspective.base)
            assertEquals(original.width, perspective.preview().width)
            assertEquals(original.height, perspective.preview().height)
            if (option == CropRatio.FREE) assertArrayEquals(bounds.points().toFloatArray(),
                perspective.points.toFloatArray(), .00001f)
            else {
                val rect = cropBounds(perspective.points)
                val target = if (option == CropRatio.SQUARE) 1f else aspect
                assertEquals(target, (rect.right - rect.left) * aspect / (rect.bottom - rect.top), .0001f)
            }
            assertMapping(perspective)
        }
        val order = reopen(original)
        order.chooseRatio(CropRatio.FREE, aspect)
        order.drag(0, .2f, .25f, aspect)
        val crop = order.result()
        order.straighten(-5f)
        assertTrue(crop.hasEquivalentCropGeometry(order.base))
        assertTrue(GeometryEdits.straighten(crop, -5f).hasEquivalentCropGeometry(order.result()))
    }

    @Test fun restoreFullRangeThenStraightenDoesNotReusePreviousCrop() {
        val cropped = GeometryEdits.crop(original, .2f, .2f, .8f, .8f)
        val session = reopen(cropped)
        // Explicitly edit a rectangle, not a perspective corner.
        session.chooseRatio(CropRatio.FREE, session.preview().aspect)
        session.straighten(5f)
        val frame = cropBounds(session.points)
        session.drag(0, frame.left + .03f, frame.top + .03f, session.preview().aspect)
        session.straighten(0f)
        assertEquals(0f, session.angle, 0f)
        assertTrue(isCropRectangle(session.points))
        assertFalse(session.restoreNeedsConfirmation)
        session.restoreOriginalRange()
        assertTrue(original.hasEquivalentCropGeometry(session.result()))
        session.straighten(5f)
        assertTrue(GeometryEdits.straighten(original, 5f).hasEquivalentCropGeometry(session.result()))
        assertMapping(session)
    }

    @Test fun restoreFullRangeAfterPerspectiveStraightenResetRequiresConfirmation() {
        val cropped = GeometryEdits.crop(original, .2f, .2f, .8f, .8f)
        val session = reopen(cropped)
        session.straighten(5f)
        val frame = cropBounds(session.points)
        session.drag(0, frame.left + .03f, frame.top + .03f, session.preview().aspect)
        assertPerspectiveStraighten(session, 5f)
        session.straighten(0f)
        assertPerspectiveStraighten(session, 0f)
        assertTrue(session.restoreNeedsConfirmation)

        val beforeRestore = session.result()
        val points = session.points
        val reset = session.viewportReset
        session.restoreOriginalRange()
        assertEquals(points, session.points)
        assertEquals(reset, session.viewportReset)
        assertTrue(beforeRestore.hasEquivalentCropGeometry(session.result()))
        assertTrue(session.restoreNeedsConfirmation)

        session.restoreOriginalRange(true)
        assertEquals(Quad.IDENTITY.points, session.points)
        assertFalse(session.restoreNeedsConfirmation)
        assertTrue(session.perspective)
        assertTrue(original.hasEquivalentCropGeometry(session.result()))
        session.undo()
        assertTrue(beforeRestore.hasEquivalentCropGeometry(session.result()))
        assertTrue(session.restoreNeedsConfirmation)
        session.redo()
        assertTrue(original.hasEquivalentCropGeometry(session.result()))
        assertFalse(session.restoreNeedsConfirmation)
        session.straighten(5f)
        assertTrue(GeometryEdits.straighten(original, 5f).hasEquivalentCropGeometry(session.result()))
        assertMapping(session)
    }

    @Test fun minimumCropDoesNotShrinkAgainOnReentry() {
        var saved = original
        repeat(8) {
            val session = reopen(saved)
            session.chooseRatio(CropRatio.FREE, session.preview().aspect)
            session.drag(2, .001f, .001f, session.preview().aspect)
            saved = session.result()
            assertEquals(60, saved.width)
            assertEquals(85, saved.height)
        }
        val tiny = GeometryEdits.perspective(original,
            listOf(.1f, .1f, .12f, .1f, .12f, .12f, .1f, .12f))
        val legacy = reopen(tiny)
        assertEquals(tiny, legacy.result())
        legacy.chooseRatio(CropRatio.FREE, legacy.preview().aspect)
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
        assertTrue(session.perspective)
        assertEquals(10f, session.angle, 0f)
        val viewport = session.preview()
        session.choosePerspective()
        assertEquals(viewport.width, session.preview().width)
        assertEquals(viewport.height, session.preview().height)
        val start = session.points
        val frame = cropBounds(start)
        session.drag(0, frame.left + .85f * (frame.right - frame.left),
            frame.top + .85f * (frame.bottom - frame.top), session.preview().aspect)
        assertFalse(session.canApply)
        session.drag(0, start[0], start[1], session.preview().aspect)
        assertTrue(session.canApply)
        assertTrue(row.hasEquivalentCropGeometry(session.result()))
        session.drag(0, 0f, 0f, session.preview().aspect)
        val sourcePoint = floatArrayOf(session.points[0], session.points[1])
        val inverse = Matrix()
        assertTrue(session.preview().matrix.invert(inverse))
        inverse.mapPoints(sourcePoint)
        assertTrue(sourcePoint.all { it in -.00003f..1.00003f })
    }

    @Test fun repeatedPerspectiveOrientationReentryAndHistoryStayOnFullSource() {
        var session = reopen(original)
        session.togglePerspective()
        session.drag(0, .43f, .24f, session.preview().aspect)
        session.drag(1, .57f, .25f, session.preview().aspect)
        session.drag(2, .94f, .91f, session.preview().aspect)
        session.drag(3, .06f, .9f, session.preview().aspect)
        repeat(4) {
            assertFullPerspective(session, 1200, 1700)
            val previous = session.result()
            session.drag(0, .40f - it * .01f, .24f, session.preview().aspect)
            val edited = session.result()
            session.undo()
            assertTrue(previous.hasEquivalentCropGeometry(session.result()))
            assertFullPerspective(session, 1200, 1700)
            session.redo()
            assertTrue(edited.hasEquivalentCropGeometry(session.result()))
            session.transform(GeometryEdits::rotateRight)
            assertFullPerspective(session, 1700, 1200)
            session.transform { row -> GeometryEdits.flip(row, true) }
            assertFullPerspective(session, 1700, 1200)
            session.transform { row -> GeometryEdits.flip(row, false) }
            session.transform(GeometryEdits::rotateLeft)
            assertFullPerspective(session, 1200, 1700)
            val saved = session.result()
            session = reopen(saved)
            assertEquals(saved, session.result())
            assertFullPerspective(session, 1200, 1700)
        }
        val saved = session.result()
        session.restoreOriginalRange(true)
        assertTrue(session.perspective)
        assertEquals(1200, session.preview().width)
        assertEquals(1700, session.preview().height)
        session.undo()
        assertEquals(saved, session.result())
        assertFullPerspective(session, 1200, 1700)
        session.redo()
        assertTrue(session.perspective)
        assertMapping(session)
    }

    @Test fun perspectiveAndStraightenNeverShareAProjectiveCanvas() {
        val session = reopen(original)
        session.drag(0, .4f, .25f, session.preview().aspect)
        session.drag(1, .6f, .25f, session.preview().aspect)
        val perspective = session.result()
        val gesture = session.beginEditGesture()
        session.straighten(6f)
        session.straighten(12f)
        session.endEditGesture(gesture)
        assertTrue(session.perspective)
        assertFalse(isCropRectangle(session.points))
        assertEquals(12f, session.angle, 0f)
        val m = FloatArray(9).also { session.preview().matrix.getValues(it) }
        assertEquals(0f, m[Matrix.MPERSP_0], 0f)
        assertEquals(0f, m[Matrix.MPERSP_1], 0f)
        assertMapping(session)
        val straight = session.result()
        val before = session.points
        session.choosePerspective()
        assertEquals(before, session.points)
        assertTrue(straight.hasEquivalentCropGeometry(session.result()))
        session.undo()
        assertFullPerspective(session, 1200, 1700)
        assertTrue(perspective.hasEquivalentCropGeometry(session.result()))
        session.redo()
        assertTrue(session.perspective)
        assertMapping(session)
    }

    @Test fun rectangularPerspectiveModeReopensAndStraightenCanReturnToZero() {
        val session = reopen(original)
        session.togglePerspective()
        session.drag(0, .1f, .1f, session.preview().aspect)
        session.drag(1, .9f, .1f, session.preview().aspect)
        session.drag(2, .9f, .9f, session.preview().aspect)
        session.drag(3, .1f, .9f, session.preview().aspect)
        val saved = session.result()
        val reopened = reopen(saved)
        assertFullPerspective(reopened, 1200, 1700)
        reopened.straighten(6f)
        assertTrue(reopened.perspective)
        assertEquals(6f, reopened.angle, 0f)
        assertMapping(reopened)
        reopened.straighten(0f)
        assertEquals(0f, reopened.angle, 0f)
        assertTrue(reopened.perspective)
        assertTrue(saved.hasEquivalentCropGeometry(reopened.result()))
        assertMapping(reopened)
    }

    @Test fun explicitPerspectiveKeepsEvenNearlyRectangularSavedPoints() {
        val session = reopen(original)
        session.togglePerspective()
        session.drag(0, .000004f, .000003f, session.preview().aspect)
        val saved = session.result()
        val reopened = reopen(saved)
        assertFullPerspective(reopened, 1200, 1700)
        assertArrayEquals(Quad.parse(saved.transformJson).points.toFloatArray(),
            reopened.points.toFloatArray(), .0000001f)
        assertEquals(saved, reopened.result())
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

    @Test fun restoreRangeAfterReopenedPerspectiveBecomesRectangleNeedsNoConfirmation() {
        val pdf = original.copy(physicalWidthMm = 210.0, physicalHeightMm = 297.0, physicalSource = "PDF")
        val editing = GeometrySession(pdf, pdf.width, pdf.height, pdf)
        editing.togglePerspective()
        editing.drag(0, .28f, .18f, editing.preview().aspect)
        editing.drag(1, .72f, .16f, editing.preview().aspect)
        editing.drag(2, .91f, .88f, editing.preview().aspect)
        editing.drag(3, .09f, .90f, editing.preview().aspect)
        val saved = editing.result()
        assertNull(saved.physicalWidthMm)
        for (rotate in listOf(false, true)) {
            val stored = if (rotate) {
                val rotated = GeometrySession(saved, pdf.width, pdf.height, pdf)
                rotated.transform(GeometryEdits::rotateRight)
                rotated.result()
            } else saved
            val expected = if (rotate) GeometryEdits.rotateRight(pdf) else pdf
            // All nine explicit rectangle choices exit perspective.
            for (option in CropRatio.entries) {
                val session = GeometrySession(stored, pdf.width, pdf.height, pdf)
                assertTrue(session.perspective)
                assertTrue(session.restoreNeedsConfirmation)
                session.chooseRatio(option, session.preview().aspect)
                assertFalse(session.perspective)
                assertTrue(isCropRectangle(session.points))
                assertFalse(session.restoreNeedsConfirmation)
                val rectangle = session.points.toList()
                val selectedRatio = session.ratio
                val beforeRestore = session.result()
                session.restoreOriginalRange()
                assertEquals(Quad.IDENTITY.points, session.points)
                assertFalse(session.restoreNeedsConfirmation)
                assertTrue(session.perspective)
                val full = session.result()
                assertTrue(expected.hasEquivalentCropGeometry(full))
                assertEquals(expected.physicalWidthMm!!, full.physicalWidthMm!!, .0001)
                assertEquals(expected.physicalHeightMm!!, full.physicalHeightMm!!, .0001)
                assertEquals("PDF", full.physicalSource)
                assertTrue(session.canUndo)
                session.undo()
                assertEquals(rectangle, session.points)
                assertEquals(selectedRatio, session.ratio)
                assertFalse(session.restoreNeedsConfirmation)
                assertTrue(beforeRestore.hasEquivalentCropGeometry(session.result()))
                session.undo()
                assertTrue(session.perspective)
                assertTrue(session.restoreNeedsConfirmation)
                assertEquals(stored, session.result())
                session.redo()
                assertFalse(session.restoreNeedsConfirmation)
                session.redo()
                assertEquals(full, session.result())
            }
        }
    }

    @Test fun restoreRangeProtectsNewPerspectiveUntilExplicitlyConfirmed() {
        val session = GeometrySession(original, original.width, original.height, original)
        session.togglePerspective()
        assertFalse(session.restoreNeedsConfirmation)
        val gesture = session.beginEditGesture()
        session.drag(0, .25f, .15f, session.preview().aspect)
        session.drag(1, .75f, .15f, session.preview().aspect)
        session.endEditGesture(gesture)
        assertTrue(session.perspective)
        assertTrue(session.canApply)
        assertTrue(session.restoreNeedsConfirmation)
        val trapezoid = session.points.toList()
        val beforeRestore = session.result()
        val viewportReset = session.viewportReset
        val base = session.base
        session.restoreOriginalRange()
        assertTrue(session.perspective)
        assertTrue(session.restoreNeedsConfirmation)
        assertEquals(trapezoid, session.points)
        assertEquals(base, session.base)
        assertEquals(viewportReset, session.viewportReset)
        assertTrue(beforeRestore.hasEquivalentCropGeometry(session.result()))
        // A rejected restore must not create a history entry.
        session.undo()
        assertTrue(session.perspective)
        assertFalse(session.restoreNeedsConfirmation)
        assertEquals(Quad.IDENTITY.points, session.points)
        session.redo()
        assertEquals(trapezoid, session.points)
        assertTrue(session.restoreNeedsConfirmation)
        session.restoreOriginalRange(true)
        assertEquals(Quad.IDENTITY.points, session.points)
        assertTrue(session.perspective)
        assertFalse(session.restoreNeedsConfirmation)
        val full = session.result()
        assertTrue(original.hasEquivalentCropGeometry(full))
        assertEquals(original.physicalWidthMm, full.physicalWidthMm)
        assertEquals(original.physicalHeightMm, full.physicalHeightMm)
        session.undo()
        assertEquals(trapezoid, session.points)
        assertTrue(session.perspective)
        assertTrue(session.restoreNeedsConfirmation)
        assertTrue(beforeRestore.hasEquivalentCropGeometry(session.result()))
        session.redo()
        assertFalse(session.restoreNeedsConfirmation)
        assertEquals(full, session.result())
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

    @Test fun defaultPerspectiveRadioAndRectangularPhysicalSize() {
        val session = GeometrySession(original, original.width, original.height, original)
        assertTrue(session.perspective)
        assertFalse(session.canUndo)
        session.choosePerspective()
        assertFalse(session.canUndo)
        session.drag(0, .1f, .2f, session.preview().aspect)
        val trapezoid = session.points
        session.choosePerspective()
        assertEquals(trapezoid, session.points)
        for (option in CropRatio.entries) {
            session.chooseRatio(option, session.preview().aspect)
            assertFalse(session.perspective)
            assertTrue(isCropRectangle(session.points))
            val rectangle = session.points
            session.choosePerspective()
            assertTrue(session.perspective)
            assertEquals(rectangle, session.points)
            session.undo()
            assertFalse(session.perspective)
            session.undo()
            assertEquals(trapezoid, session.points)
        }
        session.reset()
        val rectangle = CropFrame(.1f, .2f, .9f, .8f).points()
        for (corner in 0..3) session.drag(corner, rectangle[corner * 2], rectangle[corner * 2 + 1], session.preview().aspect)
        assertTrue(session.perspective)
        assertTrue(isCropRectangle(session.points))
        val saved = session.result()
        assertEquals(96.0, saved.physicalWidthMm!!, .0001)
        assertEquals(102.0, saved.physicalHeightMm!!, .0001)
        assertTrue(reopen(saved).perspective)
        session.transform(GeometryEdits::rotateRight)
        assertTrue(session.perspective)
        session.transform { GeometryEdits.flip(it, true) }
        assertTrue(session.perspective)
        session.restoreOriginalRange()
        assertTrue(session.perspective)
        assertFalse(session.restoreNeedsConfirmation)
    }

    @Test fun savedAbsoluteStraightenReopensAndZeroDoesNotShrinkTwice() {
        val initial = GeometryEdits.crop(original, .1f, .15f, .9f, .85f)
        val session = GeometrySession(initial, original.width, original.height, original)
        session.straighten(6f)
        val saved = session.result()
        val reopened = GeometrySession(saved, original.width, original.height, original)
        assertTrue(reopened.perspective)
        assertEquals(6f, reopened.angle, 0f)
        assertEquals(saved, reopened.result())
        assertArrayEquals(session.points.toFloatArray(), reopened.points.toFloatArray(), .00001f)
        reopened.resetStraighten()
        assertEquals(0f, reopened.angle, 0f)
        assertTrue(initial.hasEquivalentCropGeometry(reopened.result()))
        assertEquals(initial.physicalWidthMm!!, reopened.result().physicalWidthMm!!, .0001)
        reopened.undo()
        assertEquals(saved, reopened.result())
        reopened.redo()
        assertEquals(0f, reopened.angle, 0f)
        reopened.straighten(6f)
        assertTrue(saved.hasEquivalentCropGeometry(reopened.result()))
    }

    @Test fun rotatedBasisPersistsTrapezoidAndAbsoluteAngleThroughOrientation() {
        val session = reopen(original)
        session.straighten(6f)
        val before = session.points
        session.drag(0, before[0] + .05f, before[1] + .03f, session.preview().aspect)
        assertTrue(session.perspective)
        assertTrue(session.hasNonRectangularSelection)
        val saved = session.result()
        val reopened = reopen(saved)
        assertEquals(6f, reopened.angle, 0f)
        assertEquals(saved, reopened.result())
        assertArrayEquals(session.points.toFloatArray(), reopened.points.toFloatArray(), .00001f)
        assertMapping(reopened)
        reopened.transform(GeometryEdits::rotateRight)
        assertEquals(6f, reopened.angle, 0f)
        reopened.transform { GeometryEdits.flip(it, true) }
        assertEquals(-6f, reopened.angle, 0f)
        reopened.transform { GeometryEdits.flip(it, false) }
        assertEquals(6f, reopened.angle, 0f)
        assertTrue(reopened.perspective)
        val matrix = FloatArray(9).also { reopened.preview().matrix.getValues(it) }
        assertEquals(0f, matrix[Matrix.MPERSP_0], 0f)
        assertEquals(0f, matrix[Matrix.MPERSP_1], 0f)
        val again = reopen(reopened.result())
        assertEquals(6f, again.angle, 0f)
        again.straighten(4f)
        assertTrue(again.perspective)
        assertFalse(isCropRectangle(again.points))
        assertMapping(again)
    }

    private fun assertPerspectiveStraighten(session: GeometrySession, degrees: Float) {
        assertEquals(degrees, session.angle, 0f)
        assertTrue(session.perspective)
        assertTrue(session.hasNonRectangularSelection)
        assertTrue(session.canApply)
        val row = session.result()
        val q = Quad.parse(row.transformJson).points
        assertTrue(q.all { it in 0f..1f })
        val matrix = FloatArray(9).also { session.preview().matrix.getValues(it) }
        assertEquals(0f, matrix[Matrix.MPERSP_0], 0f)
        assertEquals(0f, matrix[Matrix.MPERSP_1], 0f)
        val size = CropEditDomain.create(row, original.width, original.height).outputSize(session.points)
        assertEquals(size.first.toDouble(), row.width.toDouble(), 1.0)
        assertEquals(size.second.toDouble(), row.height.toDouble(), 1.0)
        assertNull(row.physicalWidthMm)
        assertNull(row.physicalHeightMm)
        assertEquals("UNKNOWN", row.physicalSource)
        assertMapping(session)
    }

    // In pixel space a rigid transform plus uniform scale preserves all six
    // pairwise distance ratios, including both diagonals.
    private fun assertSimilarQuad(a: GeometryRow, b: GeometryRow) {
        fun distances(row: GeometryRow): List<Double> {
            val p = Quad.parse(row.transformJson).points
            return (0..3).flatMap { i -> (i + 1..3).map { j ->
                kotlin.math.hypot((p[i * 2].toDouble() - p[j * 2]) * original.width,
                    (p[i * 2 + 1].toDouble() - p[j * 2 + 1]) * original.height)
            } }
        }
        val x = distances(a); val y = distances(b)
        for (i in x.indices) assertEquals(x[i] / x[0], y[i] / y[0], .0002)
    }

    @Test fun trapezoidRulerRoundTripKeepsShapeAndDoesNotAccumulateShrink() {
        val session = GeometrySession(original, original.width, original.height, original)
        session.drag(0, .22f, .16f, session.preview().aspect)
        session.drag(1, .78f, .16f, session.preview().aspect)
        val start = session.result()
        val token = session.beginEditGesture()
        var six: GeometryRow? = null
        for (degrees in listOf(6f, 12f, 6f, 0f)) {
            session.straighten(degrees)
            assertPerspectiveStraighten(session, degrees)
            val row = session.result()
            assertSimilarQuad(start, row)
            if (degrees == 6f) {
                six?.let { assertTrue(it.hasEquivalentCropGeometry(row)) }
                six = row
            }
        }
        session.endEditGesture(token)
        assertArrayEquals(Quad.parse(start.transformJson).points.toFloatArray(),
            Quad.parse(session.result().transformJson).points.toFloatArray(), .000001f)
        assertTrue(start.hasEquivalentCropGeometry(session.result()))
    }

    @Test fun trapezoidEditedOnRotatedCanvasSurvivesRulerResetHistoryAndReentry() {
        val session = GeometrySession(original, original.width, original.height, original)
        session.straighten(6f)
        val p = session.points
        session.drag(0, p[0] + .09f, p[1] + .04f, session.preview().aspect)
        val start = session.result()
        assertPerspectiveStraighten(session, 6f)
        val token = session.beginEditGesture()
        for (degrees in listOf(8f, 4f)) {
            session.straighten(degrees)
            assertPerspectiveStraighten(session, degrees)
            assertSimilarQuad(start, session.result())
        }
        session.endEditGesture(token)
        val four = session.result()
        val reopened = GeometrySession(four, original.width, original.height, original)
        assertEquals(four, reopened.result())
        assertPerspectiveStraighten(reopened, 4f)
        session.resetStraighten()
        assertPerspectiveStraighten(session, 0f)
        val zero = session.result()
        assertSimilarQuad(start, zero)
        session.undo()
        assertTrue(four.hasEquivalentCropGeometry(session.result()))
        session.undo()
        assertTrue(start.hasEquivalentCropGeometry(session.result()))
        session.redo()
        assertTrue(four.hasEquivalentCropGeometry(session.result()))
        session.redo()
        assertTrue(zero.hasEquivalentCropGeometry(session.result()))
        assertPerspectiveStraighten(session, 0f)
        assertPerspectiveStraighten(GeometrySession(zero, original.width, original.height, original), 0f)
        reopened.resetStraighten()
        assertPerspectiveStraighten(reopened, 0f)
        assertSimilarQuad(four, reopened.result())
    }

    @Test fun nearBoundaryTrapezoidFitsUniformlyWithoutBlankSourcePixels() {
        val session = reopen(original)
        session.straighten(6f)
        // Large, non-centered L0 quad, extending beyond the old rigid crop.
        val source = floatArrayOf(.20f, .02f, .99f, .01f, .98f, .98f, .01f, .96f)
        session.preview().matrix.mapPoints(source)
        for (i in 0..3) session.drag(i, source[2 * i], source[2 * i + 1], session.preview().aspect)
        assertPerspectiveStraighten(session, 6f)
        val start = session.result()
        val gesture = session.beginEditGesture()
        session.straighten(-12f)
        assertPerspectiveStraighten(session, -12f)
        val fitted = session.result()
        assertSimilarQuad(start, fitted)
        val q = Quad.parse(fitted.transformJson).points
        assertTrue(q.any { it < .0001f || it > .9999f })
        session.straighten(6f)
        session.endEditGesture(gesture)
        assertTrue(start.hasEquivalentCropGeometry(session.result()))
    }

    @Test fun resetAtZeroDoesNotRectangularizePerspectiveOrCreateHistory() {
        val session = reopen(original)
        session.drag(0, .23f, .15f, session.preview().aspect)
        val points = session.points
        val saved = session.result()
        assertTrue(session.hasNonRectangularSelection)
        session.resetStraighten()
        assertEquals(0f, session.angle, 0f)
        assertTrue(session.perspective)
        assertEquals(points, session.points)
        assertTrue(saved.hasEquivalentCropGeometry(session.result()))
        session.undo()
        assertEquals(original, session.result())
        assertFalse(session.canUndo)
        assertTrue(session.canRedo)
        session.resetStraighten()
        assertTrue(session.canRedo)
    }

    @Test fun reselectedRightHandCropRebasesStraightenAroundItsOwnSourceCenter() {
        val left = GeometryEdits.crop(original, .06f, .2f, .40f, .8f)
        val initial = reopen(left)
        initial.straighten(6f)
        val editing = reopen(initial.result())
        val center = floatArrayOf(.72f, .5f)
        editing.preview().matrix.mapPoints(center)
        val rect = CropFrame(center[0] - .08f, center[1] - .12f,
            center[0] + .08f, center[1] + .12f).points()
        for (corner in 0..3) editing.drag(corner, rect[corner * 2], rect[corner * 2 + 1], editing.preview().aspect)
        assertTrue(editing.canApply)
        assertTrue(isCropRectangle(editing.points))
        val saved = editing.result()
        fun sourceCenter(row: GeometryRow): Pair<Float, Float> {
            val q = Quad.parse(row.transformJson).points
            return (q[0] + q[4]) / 2 to (q[1] + q[5]) / 2
        }
        val expected = sourceCenter(saved)
        assertEquals(.72f, expected.first, .0001f)
        val session = reopen(saved)
        val token = session.beginEditGesture()
        for (degrees in listOf(6.1f, 6.2f, 6.1f)) {
            session.straighten(degrees)
            assertEquals(degrees, session.angle, 0f)
            assertTrue(session.perspective)
            val adjusted = session.result()
            val actual = sourceCenter(adjusted)
            assertEquals(expected.first, actual.first, .0001f)
            assertEquals(expected.second, actual.second, .0001f)
            assertEquals(saved.width.toDouble(), adjusted.width.toDouble(), 3.0)
            assertEquals(saved.height.toDouble(), adjusted.height.toDouble(), 3.0)
            assertMapping(session)
        }
        session.endEditGesture(token)
        val adjusted = session.result()
        session.undo()
        assertEquals(saved, session.result())
        session.redo()
        assertTrue(adjusted.hasEquivalentCropGeometry(session.result()))
        val reopened = reopen(adjusted)
        reopened.resetStraighten()
        assertEquals(0f, reopened.angle, 0f)
        val zero = reopened.result()
        val actual = sourceCenter(zero)
        assertEquals(expected.first, actual.first, .0001f)
        assertEquals(expected.second, actual.second, .0001f)
        assertTrue(zero.width >= saved.width)
        assertTrue(zero.height >= saved.height)
        assertMapping(reopened)
        reopened.straighten(6.1f)
        assertTrue(adjusted.hasEquivalentCropGeometry(reopened.result()))
    }

    @Test fun equivalentDiscreteTransformsReturnOriginalRow() {
        val session = reopen(original)
        repeat(4) { session.transform(GeometryEdits::rotateRight) }
        assertEquals(original, session.result())
        repeat(2) { session.transform { GeometryEdits.flip(it, true) } }
        assertEquals(original, session.result())
        assertTrue(session.perspective)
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
