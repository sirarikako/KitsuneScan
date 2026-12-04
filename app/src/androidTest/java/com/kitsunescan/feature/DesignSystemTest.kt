package com.kitsunescan.feature

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.core.designsystem.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DesignSystemTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @After fun reset() { context.getSharedPreferences("scan_ui", 0).edit().clear().commit() }

    private fun click(tag: String) {
        ui.waitUntil(20_000) { ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag(tag).performClick()
    }

    @Test fun brandTokensAndSeedValidation() {
        val light = brandColorScheme(false)
        val dark = brandColorScheme(true)
        assertEquals(Color(0xFF67558D), light.primary)
        assertEquals(Color(0xFFF1ECF5), light.surfaceContainer)
        assertEquals(Color(0xFFEBDDFF), light.primaryContainer)
        assertEquals(Color(0xFF141218), dark.surface)
        assertEquals(Color(0xFFD0BCFF), dark.primary)
        assertEquals(0xFF123456.toInt(), parseSeed("#123456"))
        assertNull(parseSeed("#FFF"))
        assertNull(parseSeed("invalid"))
        assertEquals("#123456", seedHex(0xFF123456.toInt()))
    }

    @Test fun settingsModePersistsAndCanvasIsIndependent() {
        click("settings-open")
        click("settings-appearance")
        ui.onNodeWithTag("choice-DARK").performScrollTo().performClick()
        assertEquals(ThemeMode.DARK, UiPreferences(context).settings.mode)
        assertEquals(CanvasTone.DARK_GRAY, UiPreferences(context).settings.canvas)
        ui.activityRule.scenario.recreate()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("choice-DARK").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("choice-DARK").assertIsSelected()
        assertEquals(ThemeMode.DARK, UiPreferences(context).settings.mode)
    }
}
