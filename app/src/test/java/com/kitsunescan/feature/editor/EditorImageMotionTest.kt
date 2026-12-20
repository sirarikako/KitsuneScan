package com.kitsunescan.feature.editor

import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class EditorImageMotionTest {
    private val cell = Rect(10f, 20f, 110f, 120f)
    private val viewport = Rect(0f, 0f, 400f, 400f)
    private val frame = WorkspaceFrame(viewport, viewport, CanvasAnchor()) { _, _ -> }
        .copy(identity = PreviewIdentity("session", "page", "geometry", "revision", null, null, null))

    @Test fun partialRowsKeepFullImagePlacementButClipAtGridEdge() = runBlocking {
        for (visible in listOf(Rect(0f, 70f, 200f, 200f), Rect(0f, 0f, 200f, 80f))) {
            val motion = EditorImageMotion("page", entering = false)
            motion.cell = ThumbnailTarget.from(cell, visible)
            motion.capture(frame)
            motion.prepare()
            motion.seek(1f)
            assertEquals(cell, motion.imageBounds())
            assertEquals(cell.intersect(visible), motion.clipBounds())
            motion.seek(0f)
            assertEquals(viewport, motion.clipBounds())
        }
        assertNull(ThumbnailTarget.from(cell, Rect(0f, 120f, 200f, 200f)))
    }

    @Test fun timeoutKeepsFadeEvenWhenTargetArrivesBeforeRelease() = runBlocking {
        for (entering in listOf(false, true)) {
            val motion = EditorImageMotion("page", entering)
            motion.capture(frame)
            if (!entering) motion.seek(.4f)
            motion.prepare(timeoutMillis = 0)
            motion.cell = ThumbnailTarget.from(cell, cell)
            motion.prepare()
            assertFalse(motion.moving)
            assertNull(motion.imageBounds())
            assertNull(motion.clipBounds())
            if (!entering) {
                assertEquals(.6f, motion.fraction, .001f)
                motion.seek(.75f)
                assertEquals(.25f, motion.fraction, .001f)
            }
        }
    }

    @Test fun pendingGestureStartsAtEditorWhenTargetBecomesReady() = runBlocking {
        val motion = EditorImageMotion("page", entering = false)
        motion.seek(.2f)
        motion.cell = ThumbnailTarget.from(cell, cell)
        motion.capture(frame)
        motion.prepare()
        assertEquals(viewport, motion.imageBounds())
        motion.seek(.6f)
        assertEquals(.5f, motion.fraction, .001f)
        motion.seek(0f)
        assertEquals(viewport, motion.imageBounds())
    }
}
