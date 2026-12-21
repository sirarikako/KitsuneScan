package com.kitsunescan.core.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkingImageTest {
    @Test fun preservesSmallPagesAndCapsBothOrientations() {
        assertEquals(20 to 30, WorkingImage.size(20, 30))
        assertEquals(3000 to 4000, WorkingImage.size(3000, 4000))
        assertEquals(3000 to 4000, WorkingImage.size(3024, 4032))
        assertEquals(4000 to 3000, WorkingImage.size(8160, 6120))
        assertEquals(1080 to 1440, WorkingImage.size(6000, 8000, 1440))
        assertEquals(1 to 12_000_000, WorkingImage.size(1, 64_000_000))
    }

    @Test fun integerRoundingCannotOverflowOrShrinkAgain() {
        for (width in 2000..8000 step 7) {
            val height = 48_000_000 / width
            val (w, h) = WorkingImage.size(width, height)
            assertTrue(w in 1..width && h in 1..height)
            assertTrue(w.toLong() * h <= 12_000_000)
            assertEquals(w to h, WorkingImage.size(w, h))
            assertEquals(h to w, WorkingImage.size(height, width))
        }
    }
}
