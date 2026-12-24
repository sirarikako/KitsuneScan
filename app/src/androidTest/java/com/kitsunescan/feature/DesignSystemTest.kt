package com.kitsunescan.feature

import androidx.compose.material3.ListItemDefaults
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.feature.documents.FrostLayer
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.Lifecycle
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

    private fun scrollClick(tag: String) {
        ui.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun back() {
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        ui.waitForIdle()
    }

    private fun openAppearance() {
        click("settings-open")
        click("settings-appearance")
    }

    @Test fun settingsSegmentsKeepInsetsAndConstrainTheLongMenuToItsAnchor() {
        click("settings-open")
        // An inset alone cannot distinguish a rounded group from a flat surface.
        val first = ui.onNodeWithTag("settings-appearance").captureToImage().toPixelMap()
        assertNotEquals(first[1, 1], first[1, first.height / 2])
        val root = ui.onRoot().getUnclippedBoundsInRoot()
        val rows = listOf("settings-scanner", "settings-local-ai", "settings-engine").map {
            ui.onNodeWithTag(it).assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
        }
        rows.forEach {
            assertEquals(16f, (it.left - root.left).value, .5f)
            assertEquals(16f, (root.right - it.right).value, .5f)
        }
        rows.zipWithNext().forEach { (above, below) ->
            assertEquals(ListItemDefaults.SegmentedGap.value, (below.top - above.bottom).value, .5f)
        }
        scrollClick("settings-local-ai")
        ui.waitUntil(20_000) { ui.onAllNodesWithTag("settings-paper-mode").fetchSemanticsNodes().isNotEmpty() }
        val anchor = ui.onNodeWithTag("settings-paper-mode").getUnclippedBoundsInRoot()
        scrollClick("settings-paper-mode")
        ui.onNodeWithTag("settings-paper-COLOR_ENHANCEMENT").performScrollTo().assertIsDisplayed()
        val menu = ui.onNodeWithTag("settings-paper-mode-menu").getUnclippedBoundsInRoot()
        assertTrue(menu.right > menu.left && menu.right - menu.left <= anchor.right - anchor.left)
        back()
    }

    @Test fun brandTokensAndSeedValidation() {
        val light = brandColorScheme(false)
        val dark = brandColorScheme(true)
        val inariLight = inariColorScheme(false)
        val inariDark = inariColorScheme(true)
        val expectedLight = com.materialkolor.dynamicColorScheme(Color(KITSUNE_ORANGE_SEED), isDark = false, style = com.materialkolor.PaletteStyle.Fidelity)
        val expectedDark = com.materialkolor.dynamicColorScheme(Color(KITSUNE_ORANGE_SEED), isDark = true, style = com.materialkolor.PaletteStyle.Fidelity)
        val expectedInariLight = com.materialkolor.dynamicColorScheme(Color(INARI_ORANGE_SEED), isDark = false, style = com.materialkolor.PaletteStyle.Fidelity)
        val expectedInariDark = com.materialkolor.dynamicColorScheme(Color(INARI_ORANGE_SEED), isDark = true, style = com.materialkolor.PaletteStyle.Fidelity)
        assertEquals(expectedLight.primary, light.primary)
        assertEquals(expectedLight.primaryContainer, light.primaryContainer)
        assertEquals(expectedLight.surfaceContainer, light.surfaceContainer)
        assertEquals(expectedDark.primary, dark.primary)
        assertEquals(expectedDark.surface, dark.surface)
        assertEquals(expectedInariLight.primary, inariLight.primary)
        assertEquals(expectedInariDark.primary, inariDark.primary)
        assertNotEquals(light.primary, inariLight.primary)
        assertNotEquals(light.surface, dark.surface)
        assertEquals(CardFrost(2, 50), UiSettings().frost)
        assertEquals(KITSUNE_ORANGE_SEED, UiSettings().seed)
        assertEquals(0xFF123456.toInt(), parseSeed("#123456"))
        assertNull(parseSeed("#FFF"))
        assertNull(parseSeed("invalid"))
        assertEquals("#123456", seedHex(0xFF123456.toInt()))
    }

    @Test fun settingsModePersistsAndCanvasIsIndependent() {
        click("settings-open")
        click("settings-appearance")
        scrollClick("settings-theme")
        click("choice-DARK")
        assertEquals(ThemeMode.DARK, UiPreferences(context).settings.mode)
        assertEquals(CanvasTone.DARK_GRAY, UiPreferences(context).settings.canvas)
        ui.activityRule.scenario.recreate()
        scrollClick("settings-theme")
        ui.onNodeWithTag("choice-DARK").assertIsSelected()
        assertEquals(ThemeMode.DARK, UiPreferences(context).settings.mode)
    }

    @Test fun discardedFrostLayerIsRecordedAgain() {
        ui.runOnIdle {
            val layer = FrostLayer(ImageBitmap(32, 32), 2)
            val node = layer.recordedNode()
            assertTrue(node.hasDisplayList())
            node.discardDisplayList()
            assertFalse(node.hasDisplayList())
            assertTrue(layer.recordedNode().hasDisplayList())
        }
    }

    @Test fun cardFrostPersistsAndResetsIndependently() {
        openAppearance()
        val before = UiPreferences(context).settings
        fun change(tag: String, value: Float) {
            ui.onNodeWithTag(tag).performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(value) }
            ui.waitForIdle()
        }
        change("frost-radius", 0f)
        change("frost-opacity", 100f)
        assertEquals(before.copy(frost = CardFrost(0, 100)), UiPreferences(context).settings)
        change("frost-radius", 8f)
        change("frost-opacity", 40f)
        ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.waitForIdle()
        assertEquals(CardFrost(8, 40), UiPreferences(context).settings.frost)
        ui.activityRule.scenario.recreate()
        fun current(tag: String) = ui.onNodeWithTag(tag).performScrollTo().fetchSemanticsNode()
            .config[SemanticsProperties.ProgressBarRangeInfo].current
        assertEquals(8f, current("frost-radius"), .001f)
        assertEquals(40f, current("frost-opacity"), .001f)
        assertEquals(before.copy(frost = CardFrost(8, 40)), UiPreferences(context).settings)
        scrollClick("frost-reset")
        assertEquals(before.copy(frost = CardFrost(2, 50)), UiPreferences(context).settings)
    }

    @Test fun inariColorSelectionPersists() {
        openAppearance()
        scrollClick("settings-color")
        click("choice-INARI")
        scrollClick("settings-color")
        ui.onNodeWithTag("choice-INARI").assertIsSelected().performClick()
        assertEquals(ColorSource.INARI, UiPreferences(context).settings.source)
        ui.activityRule.scenario.recreate()
        scrollClick("settings-color")
        ui.onNodeWithTag("choice-INARI").assertIsSelected().performClick()
        assertEquals(ColorSource.INARI, UiPreferences(context).settings.source)
    }

    @Test fun dynamicColorSelectionPersists() {
        openAppearance()
        scrollClick("settings-color")
        click("choice-DYNAMIC")
        scrollClick("settings-color")
        ui.onNodeWithTag("choice-DYNAMIC").assertIsSelected().performClick()
        assertEquals(ColorSource.DYNAMIC, UiPreferences(context).settings.source)
        ui.activityRule.scenario.recreate()
        scrollClick("settings-color")
        ui.onNodeWithTag("choice-DYNAMIC").assertIsSelected().performClick()
        assertEquals(ColorSource.DYNAMIC, UiPreferences(context).settings.source)
    }

    @Test fun customSeedApplyAndCancel() {
        openAppearance()
        scrollClick("settings-color")
        click("choice-CUSTOM")
        val field = ui.onNodeWithTag("theme-seed")
        field.performScrollTo().performTextReplacement("#123456")
        scrollClick("theme-apply-seed")
        assertEquals(ColorSource.CUSTOM, UiPreferences(context).settings.source)
        assertEquals(0xFF123456.toInt(), UiPreferences(context).settings.seed)
        field.performScrollTo().performTextReplacement("#ABCDEF")
        scrollClick("theme-cancel-seed")
        field.assertTextContains("#123456")
        ui.onNodeWithTag("theme-apply-seed").assertDoesNotExist()
        assertEquals(0xFF123456.toInt(), UiPreferences(context).settings.seed)
        ui.activityRule.scenario.recreate()
        scrollClick("settings-color")
        ui.onNodeWithTag("choice-CUSTOM").assertIsSelected().performClick()
        ui.onNodeWithTag("theme-seed").assertTextContains("#123456")
        assertEquals(0xFF123456.toInt(), UiPreferences(context).settings.seed)
    }

    @Test fun canvasPreferencePersistsWithoutChangingTheme() {
        click("settings-open")
        scrollClick("settings-appearance")
        val before = UiPreferences(context).settings
        scrollClick("settings-canvas")
        click("choice-LIGHT_GRAY")
        scrollClick("settings-canvas")
        ui.onNodeWithTag("choice-LIGHT_GRAY").assertIsSelected().performClick()
        val changed = UiPreferences(context).settings
        assertEquals(CanvasTone.LIGHT_GRAY, changed.canvas)
        assertEquals(before, changed.copy(canvas = before.canvas))
        ui.activityRule.scenario.recreate()
        scrollClick("settings-canvas")
        ui.onNodeWithTag("choice-LIGHT_GRAY").assertIsSelected().performClick()
        assertEquals(CanvasTone.LIGHT_GRAY, UiPreferences(context).settings.canvas)
    }

    @Test fun scanAndPdfPreferencesPersistAndImportUsesDefaultDpi() {
        click("settings-open")
        scrollClick("settings-scanner")
        scrollClick("settings-method")
        click("choice-CAMERA")
        scrollClick("settings-dpi")
        click("choice-dpi-600")
        assertEquals(ScannerChoice.CAMERA, UiPreferences(context).settings.scanner)
        assertEquals(600, UiPreferences(context).settings.pdfDpi)
        ui.activityRule.scenario.recreate()
        scrollClick("settings-method")
        ui.onNodeWithTag("choice-CAMERA").assertIsSelected().performClick()
        scrollClick("settings-dpi")
        ui.onNodeWithTag("choice-dpi-600").assertIsSelected().performClick()
        back()
        back()
        click("import-sources")
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("import-pdf").fetchSemanticsNodes().isNotEmpty() }
        scrollClick("import-pdf")
        ui.onNodeWithTag("import-dpi-600").assertIsSelected()
    }
}
