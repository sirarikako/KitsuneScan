package com.kitsunescan.feature

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kitsunescan.core.designsystem.brandColorScheme
import com.kitsunescan.feature.settings.SegmentedToggle
import com.kitsunescan.feature.settings.SettingsRadioGroup
import com.kitsunescan.feature.settings.SettingsSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsSegmentTest {
    @get:Rule val ui = createComposeRule()

    @Test fun singleLineLight() = verifyIndicators(dark = false, scale = 1f)

    @Test fun multilineDarkLargeText() = verifyIndicators(dark = true, scale = 2f)

    private fun verifyIndicators(dark: Boolean, scale: Float) {
        val active = mutableStateOf(false)
        ui.setContent {
            val density = Density(LocalDensity.current.density, fontScale = scale)
            CompositionLocalProvider(LocalDensity provides density) {
                MaterialTheme(colorScheme = brandColorScheme(dark)) {
                    Surface {
                        Column {
                            SettingsRadioGroup(
                                listOf(false, true), active.value, { if (it) "Full" else "Base" },
                                { active.value = it }, "mode",
                                description = if (scale > 1f) { { "Line 1\nLine 2" } } else null
                            )
                            SettingsSection {
                                item {
                                    SegmentedToggle("Reuse", active.value, { active.value = it }, "reuse",
                                        summary = if (scale > 1f) "Line 1\nLine 2" else null)
                                }
                            }
                        }
                    }
                }
            }
        }

        val radio = ui.onNodeWithTag("mode-true")
        val toggle = ui.onNodeWithTag("reuse")
        radio.assertIsNotSelected()
        toggle.assertIsOff()
        val rows = listOf(radio, ui.onNodeWithTag("mode-false"), toggle)
        val before = rows.map { it.captureToImage().toPixelMap() }
        // Change only the model: an in-progress press ripple is allowed to cover the row.
        ui.runOnIdle { active.value = true }
        radio.assertIsSelected()
        toggle.assertIsOn()
        rows.forEachIndexed { index, row ->
            assertOnlyIndicatorChanged(before[index], row.captureToImage().toPixelMap())
        }
        toggle.performClick().assertIsOff()
        radio.performClick().assertIsSelected()
    }

    private fun assertOnlyIndicatorChanged(before: PixelMap, after: PixelMap) {
        assertEquals(before.width, after.width)
        assertEquals(before.height, after.height)
        // M3's trailing switch is 52dp wide, inset from the rounded outer edge.
        val allowed = with(ui.density) { (before.width - 80.dp.roundToPx())..(before.width - 8.dp.roundToPx()) }
        var top = before.height
        var bottom = -1
        for (y in 0 until before.height) for (x in 0 until before.width) {
            if (before[x, y] == after[x, y]) continue
            assertTrue("Row changed outside trailing control at ($x,$y)", x in allowed)
            top = minOf(top, y)
            bottom = maxOf(bottom, y)
        }
        assertTrue("Control state must be visible", bottom >= top)
        assertEquals((before.height - 1) / 2f, (top + bottom) / 2f, with(ui.density) { 2.dp.toPx() })
    }
}
