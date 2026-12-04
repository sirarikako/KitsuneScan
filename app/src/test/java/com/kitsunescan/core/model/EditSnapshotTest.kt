package com.kitsunescan.core.model

import org.junit.Assert.*
import org.junit.Test

class EditSnapshotTest {
    private val geometry = GeometryRevision("g1", "source", 3000, 4000)
    private val result = RestorationRevision("r1", "g1", "output", true)

    @Test fun geometryChangeRetainsOldSnapshotWithoutReusingRestoration() {
        val old = EditSnapshot(geometry, result, MaskRevision("m1", "g1"), "a1")
        val next = old.changeGeometry(GeometryRevision("g2", "source", 2000, 3000))
        assertNull(next.restoration)
        assertNull(next.mask)
        assertEquals("a1", next.adjustmentId)
        assertEquals(result, old.restoration)
    }

    @Test(expected = IllegalArgumentException::class)
    fun staleResultCannotBeApplied() {
        EditSnapshot(geometry.copy(id = "g2")).applyRestoration(result)
    }

    @Test(expected = IllegalArgumentException::class)
    fun unalignedResultCannotUseMask() {
        EditSnapshot(geometry, result.copy(aligned = false), MaskRevision("m1", "g1"))
    }
}
