package com.kitsunescan.feature.documents

import org.junit.Assert.assertEquals
import org.junit.Test

class DetailGridViewportTest {
    private val ids = (0 until 40).map { "page-$it" }
    private val entry = DetailGridViewport("doc", "page-20", 20, 37, 2, 0, 5, "portrait", "page-22")

    @Test fun sameAndNearbyPagesKeepAnchorAndOffset() {
        assertEquals(20 to 37, entry.initialPosition(ids, "portrait"))
        assertEquals(20 to 37, entry.copy(targetPageId = "page-25").initialPosition(ids, "portrait"))
    }

    @Test fun scrollAnchorCanOwnSpacingWithoutBeingActuallyVisible() {
        val gap = entry.copy(offset = 167, firstVisibleSlot = 2, lastVisibleSlot = 7)
        assertEquals(20 to 167, gap.initialPosition(ids, "portrait"))
        assertEquals(20 to 167, gap.copy(targetPageId = "page-27").initialPosition(ids, "portrait"))
        assertEquals(20 to 0, gap.copy(targetPageId = "page-20").initialPosition(ids, "portrait"))
        assertEquals(28 to 0, gap.copy(targetPageId = "page-28").initialPosition(ids, "portrait"))
    }

    @Test fun offscreenOrChangedLayoutUsesFinalPage() {
        assertEquals(37 to 0, entry.copy(targetPageId = "page-37").initialPosition(ids, "portrait"))
        assertEquals(22 to 0, entry.initialPosition(ids, "landscape"))
    }

    @Test fun stableAnchorSurvivesInsertionAndTargetReorder() {
        assertEquals(22 to 37, entry.initialPosition(listOf("new-1", "new-2") + ids, "portrait"))
        val reordered = ids.filterNot { it == "page-22" } + "page-22"
        assertEquals(39 to 0, entry.initialPosition(reordered, "portrait"))
    }

    @Test fun deletedAnchorAndTargetHaveBoundedFallbacks() {
        assertEquals(21 to 0, entry.initialPosition(ids.filterNot { it == "page-20" }, "portrait"))
        assertEquals(20 to 37, entry.initialPosition(ids.filterNot { it == "page-22" }, "portrait"))
        assertEquals(1 to 0, entry.initialPosition(ids.take(2), "portrait"))
        assertEquals(0 to 0, entry.initialPosition(emptyList(), "portrait"))
    }

    @Test fun automaticEntryWithoutMeasuredGridLocatesTarget() {
        val unmeasured = DetailGridViewport("doc", null, 0, 0, 1, 0, -1, "portrait", "page-39")
        assertEquals(39 to 0, unmeasured.initialPosition(ids, "portrait"))
        assertEquals(0 to 0, unmeasured.copy(targetPageId = "page-0").initialPosition(ids.take(1), "portrait"))
    }
}
