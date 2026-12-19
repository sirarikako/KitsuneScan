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
import org.junit.Assert.assertTrue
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
        val heading = ui.onNodeWithText("Material Icons (Google)")
        val origin = heading.fetchSemanticsNode().positionInRoot
        for (edge in listOf(BackEventCompat.EDGE_LEFT, BackEventCompat.EDGE_RIGHT)) {
            val fromLeft = edge == BackEventCompat.EDGE_LEFT
            val width = activity.resources.displayMetrics.widthPixels.toFloat()
            ui.runOnIdle {
                dispatcher.dispatchOnBackStarted(BackEventCompat(if (fromLeft) 0f else width, 100f, 0f, edge))
            }
            ui.runOnIdle {
                dispatcher.dispatchOnBackProgressed(BackEventCompat(width / 2, 100f, 0.5f, edge))
            }
            val midway = heading.fetchSemanticsNode().positionInRoot
            assertTrue("edge=$edge origin=$origin midway=$midway",
                if (fromLeft) midway.x > origin.x else midway.x < origin.x)
            assertEquals(origin.y, midway.y, 1f)
            ui.runOnIdle { dispatcher.dispatchOnBackCancelled() }
            assertEquals(origin.x, heading.fetchSemanticsNode().positionInRoot.x, 1f)
        }
        // A system button can send the same progress as a swipe, but has no edge.
        val pageWidth = ui.onRoot().fetchSemanticsNode().size.width
        ui.runOnIdle {
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_NONE))
        }
        ui.runOnIdle {
            dispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, 0.5f, BackEventCompat.EDGE_NONE))
        }
        val buttonTravel = heading.fetchSemanticsNode().positionInRoot.x - origin.x
        assertTrue("buttonTravel=$buttonTravel width=$pageWidth",
            buttonTravel > 0f && buttonTravel <= pageWidth / 5f + 1f)
        ui.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        assertEquals(origin.x, heading.fetchSemanticsNode().positionInRoot.x, 1f)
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
