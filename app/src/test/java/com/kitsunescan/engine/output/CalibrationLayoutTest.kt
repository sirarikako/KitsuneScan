package com.kitsunescan.engine.output

import org.junit.Assert.*
import org.junit.Test

class CalibrationLayoutTest {
    private val preset = LayoutRules(paper = Paper.A4.mm, mode = PrintMode.FIT,
        margins = Margins(50.0, 50.0, 50.0, 50.0))

    @Test fun a4RecoveryIsIndependentOfModeAndLeavesThePresetAlone() {
        val placement = PrintLayout.solve(preset, 800, 1200, null)
        assertEquals(110.0, placement.safe.width, 0.0)
        for (mode in PrintMode.entries) {
            val rules = preset.copy(mode = mode)
            val blocked = CalibrationLayout(rules)
            assertFalse(blocked.canDraw)
            assertFalse(blocked.paperTooSmall)
            assertEquals(110.0, blocked.safe.width, 0.0)
            assertEquals(197.0, blocked.safe.height, 0.0)
            val mm = checkNotNull(blocked.recoveryMarginMm)
            assertEquals(5, mm)
            val restored = CalibrationLayout(rules.copy(margins = CalibrationLayout.uniform(mm)))
            assertTrue(restored.canDraw)
            assertEquals(MmRect(5.0, 5.0, 205.0, 292.0), restored.safe)
            assertEquals(mode, restored.rules.mode)
            assertNull(restored.recoveryMarginMm)
            assertEquals(preset.margins, rules.margins)
        }
    }

    @Test fun swappingDecimalMarginsPreservesThe115mmBoundaryOnBothAxes() {
        for ((a, b) in listOf(47.2 to 47.8, 47.8 to 47.2)) {
            val portrait = LayoutRules(paper = Paper.A4.mm, margins = Margins(left = a, right = b))
            val landscape = LayoutRules(paper = Paper.A4.mm.landscape(), margins = Margins(top = a, bottom = b))
            for (rules in listOf(portrait, landscape)) {
                val layout = CalibrationLayout(rules)
                assertEquals(115.0, minOf(layout.safe.width, layout.safe.height), 1e-12)
                assertTrue("Expected 115 mm for $rules", layout.canDraw)
                assertNull(layout.recoveryMarginMm)
            }
            // Reject 114.99 mm and a genuine shortfall that displays as 115.00 mm.
            for (extra in listOf(0.01, 0.001)) {
                assertFalse(CalibrationLayout(portrait, Margins(right = b + extra)).canDraw)
                assertFalse(CalibrationLayout(landscape, Margins(bottom = b + extra)).canDraw)
            }
        }
    }

    @Test fun exactly115OnEachAxisFitsButNeitherAxisMayFallShort() {
        val exact = LayoutRules(paper = MmSize(125.0, 125.0))
        assertTrue(CalibrationLayout(exact).canDraw)
        for (paper in listOf(MmSize(124.99, 125.0), MmSize(125.0, 124.99), MmSize(115.0, 115.0))) {
            val rules = exact.copy(paper = paper)
            val layout = CalibrationLayout(rules)
            assertFalse(layout.canDraw)
            assertFalse(layout.paperTooSmall)
            val mm = checkNotNull(layout.recoveryMarginMm)
            assertEquals(0, mm)
            assertTrue(CalibrationLayout(rules.copy(margins = CalibrationLayout.uniform(mm))).canDraw)
        }
    }

    @Test fun noRecoveryForA6OrPaperBelowMinimumInEitherOrientation() {
        for (paper in listOf(Paper.A6.mm, Paper.A6.mm.landscape(), MmSize(114.99, 200.0), MmSize(200.0, 114.99))) {
            val layout = CalibrationLayout(preset.copy(paper = paper, margins = CalibrationLayout.uniform(0)))
            assertTrue(layout.paperTooSmall)
            assertFalse(layout.canDraw)
            assertNull(layout.recoveryMarginMm)
        }
    }

    @Test fun systemMinimumsAreAppliedPerSideEvenAfterRecovery() {
        val recovered = preset.copy(margins = Margins())
        val limits = Margins(90.0, 1.0, 2.0, 8.0)
        val exact = CalibrationLayout(recovered, limits)
        assertEquals(MmRect(90.0, 5.0, 205.0, 289.0), exact.safe)
        assertTrue(exact.canDraw)
        val blocked = CalibrationLayout(recovered, limits.copy(right = 5.01))
        assertFalse(blocked.canDraw)
        assertNull(blocked.recoveryMarginMm)
    }
}
