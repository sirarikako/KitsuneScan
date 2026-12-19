package com.kitsunescan.feature.settings

import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.KitsuneScanTheme
import com.kitsunescan.core.designsystem.UiPreferences
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SettingsNavigationTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun cancelThenPopRestoresScrolledParentAndClosesOnlyAtRoot() {
        val activity = ui.activity
        val prefs = UiPreferences(activity)
        var closed = 0
        ui.setContent {
            KitsuneScanTheme(activity, prefs) {
                Box(Modifier.height(360.dp)) {
                    SettingsScreen(activity) { closed++ }
                }
            }
        }
        val about = ui.onNodeWithTag("settings-about")
        about.performScrollTo()
        val top = about.fetchSemanticsNode().boundsInRoot.top
        about.performClick()
        val licenses = ui.onNodeWithText(activity.getString(R.string.settings_licenses))
        licenses.performScrollTo().performClick()
        val dispatcher = activity.onBackPressedDispatcher
        ui.runOnIdle {
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT))
            dispatcher.dispatchOnBackProgressed(BackEventCompat(150f, 100f, 0.55f, BackEventCompat.EDGE_LEFT))
        }
        ui.waitForIdle()
        ui.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        ui.onNodeWithText("Material Icons (Google)").assertExists()
        ui.onNodeWithTag("settings-back").performClick()
        licenses.assertIsDisplayed()
        ui.runOnIdle { dispatcher.onBackPressed() }
        assertEquals(top, about.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
        ui.runOnIdle {
            assertEquals(0, closed)
            dispatcher.onBackPressed()
            assertEquals(1, closed)
        }
    }
}
