package com.kitsunescan.feature

import androidx.activity.BackEventCompat
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.kitsunescan.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DocumentPageMotionTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun homeSettingsCancelThenReturnThroughOuterStack() {
        ui.waitUntil(20_000) { ui.onAllNodesWithTag("settings-open").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("settings-open").performClick()
        val arrow = ui.onNodeWithTag("settings-back")
        val origin = arrow.fetchSemanticsNode().positionInRoot
        val dispatcher = ui.activity.onBackPressedDispatcher
        ui.runOnIdle { dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT)) }
        ui.runOnIdle { dispatcher.dispatchOnBackProgressed(BackEventCompat(150f, 100f, 0.5f, BackEventCompat.EDGE_LEFT)) }
        assertTrue(arrow.fetchSemanticsNode().positionInRoot.x > origin.x)
        ui.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        assertEquals(origin.x, arrow.fetchSemanticsNode().positionInRoot.x, 1f)
        ui.onNodeWithTag("settings-appearance").performScrollTo().performClick()
        ui.runOnIdle { dispatcher.onBackPressed() }
        ui.onNodeWithTag("settings-appearance").assertExists()
        ui.runOnIdle { dispatcher.onBackPressed() }
        ui.onNodeWithTag("settings-open").assertIsDisplayed()
    }
}
