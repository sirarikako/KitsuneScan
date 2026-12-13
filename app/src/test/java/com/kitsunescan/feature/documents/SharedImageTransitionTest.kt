package com.kitsunescan.feature.documents

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.*
import org.junit.Test

class SharedImageTransitionTest {

    @Test
    fun computeFitImageRectHandlesPortraitLandscapeAndSquare() {
        val container = Rect(10f, 20f, 210f, 180f) // 200x160

        // Portrait 100x200 -> height-bound: scale = 160/200 = 0.8 -> 80x160 centered horizontally
        val portrait = computeFitImageRect(container, 100, 200)
        assertEquals(70f, portrait.left, 0.01f)
        assertEquals(20f, portrait.top, 0.01f)
        assertEquals(150f, portrait.right, 0.01f)
        assertEquals(180f, portrait.bottom, 0.01f)

        // Landscape 400x100 -> width-bound: scale = 200/400 = 0.5 -> 200x50 centered vertically
        val landscape = computeFitImageRect(container, 400, 100)
        assertEquals(10f, landscape.left, 0.01f)
        assertEquals(75f, landscape.top, 0.01f)
        assertEquals(210f, landscape.right, 0.01f)
        assertEquals(125f, landscape.bottom, 0.01f)

        // Degenerate dimensions return Rect.Zero
        assertEquals(Rect.Zero, computeFitImageRect(container, 0, 100))
        assertEquals(Rect.Zero, computeFitImageRect(Rect.Zero, 100, 100))
    }

    @Test
    fun lerpRectInterpolatesLinearlyAndClamps() {
        val start = Rect(0f, 0f, 100f, 200f)
        val end = Rect(100f, 50f, 300f, 450f)

        val mid = lerpRect(start, end, 0.5f)
        assertEquals(50f, mid.left, 0.01f)
        assertEquals(25f, mid.top, 0.01f)
        assertEquals(200f, mid.right, 0.01f)
        assertEquals(325f, mid.bottom, 0.01f)

        assertEquals(start, lerpRect(start, end, -1f))
        assertEquals(end, lerpRect(start, end, 2f))
    }

    @Test
    fun thumbnailAnchorRecalculatesTargetRectWhenAspectChangesAfterEdit() {
        val container = Rect(0f, 0f, 200f, 200f)
        val initial = computeFitImageRect(container, 100, 200)
        val anchor = ThumbnailAnchor(
            pageId = "p1",
            revisionId = "r1",
            bitmap = null,
            containerRect = container,
            imageRect = initial,
            visible = true
        )
        // Rotated 90 degrees -> 200x100 landscape
        val rotatedTarget = anchor.targetRectForAspect(200, 100)
        assertEquals(0f, rotatedTarget.left, 0.01f)
        assertEquals(50f, rotatedTarget.top, 0.01f)
        assertEquals(200f, rotatedTarget.right, 0.01f)
        assertEquals(150f, rotatedTarget.bottom, 0.01f)
    }

    @Test
    fun thumbnailBoundsRegistryPrunesOffscreenPages() {
        val registry = ThumbnailBoundsRegistry()
        val rect = Rect(0f, 0f, 100f, 100f)
        registry.update(ThumbnailAnchor("p1", "r1", null, rect, rect, visible = true))
        registry.update(ThumbnailAnchor("p2", "r2", null, rect, rect, visible = true))
        registry.update(ThumbnailAnchor("p3", "r3", null, rect, rect, visible = false))

        assertNotNull(registry.get("p1"))
        assertNotNull(registry.get("p2"))
        assertNull(registry.get("p3"))

        registry.retainOnly(setOf("p2"))
        assertNull(registry.get("p1"))
        assertNotNull(registry.get("p2"))
    }

    @Test
    fun thumbnailBoundsRegistryEnforcesFreshLayoutEpochOnReturn() {
        val registry = ThumbnailBoundsRegistry()
        val rect = Rect(0f, 0f, 100f, 100f)
        registry.update(ThumbnailAnchor("p1", "r1", null, rect, rect, visible = true))
        assertNotNull(registry.getFresh("p1", minEpoch = 0L))

        val nextEpoch = registry.advanceEpoch()
        // Stale pre-editor anchor is rejected until post-return layout publishes a fresh measurement.
        assertNull(registry.getFresh("p1", minEpoch = nextEpoch))

        registry.update(ThumbnailAnchor("p1", "r2", null, rect, rect, visible = true, confirmed = true, layoutEpoch = nextEpoch))
        val fresh = registry.getFresh("p1", minEpoch = nextEpoch)
        assertNotNull(fresh)
        assertEquals("r2", fresh?.revisionId)
        assertEquals(nextEpoch, fresh?.layoutEpoch)
    }

    @Test
    fun aspectRatiosCompatibleValidatesGeometryMatch() {
        assertTrue(aspectRatiosCompatible(512, 384, 1440, 1080))
        assertTrue(aspectRatiosCompatible(384, 512, 1080, 1440))
        // 90-degree rotation or crop changes aspect ratio -> must not be treated as same geometry
        assertFalse(aspectRatiosCompatible(512, 384, 1080, 1440))
        assertFalse(aspectRatiosCompatible(512, 512, 1440, 1080))
        assertFalse(aspectRatiosCompatible(0, 512, 1440, 1080))
    }

    @Test
    fun sharedImagePhaseVisibilityMatchesHandoffLifecycle() {
        assertTrue(SharedImagePhase.WAITING_FOR_TARGET_LAYOUT.isOverlayVisible)
        assertTrue(SharedImagePhase.FLYING.isOverlayVisible)
        assertTrue(SharedImagePhase.WAITING_FOR_TARGET_READY.isOverlayVisible)
        assertFalse(SharedImagePhase.HANDED_OFF.isOverlayVisible)
        assertFalse(SharedImagePhase.DEGRADED.isOverlayVisible)
    }
}
