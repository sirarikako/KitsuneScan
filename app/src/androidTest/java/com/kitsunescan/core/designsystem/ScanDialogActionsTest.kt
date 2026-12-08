package com.kitsunescan.core.designsystem

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScanDialogActionsTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun threeActionsKeepOrderAndStackWhenWidthIsInsufficient() {
        val width = mutableStateOf(320.dp)
        val selected = mutableListOf<String>()
        ui.setContent {
            MaterialTheme {
                Box(Modifier.width(width.value)) {
                    ScanDialogActionRow {
                        ScanDialogAction(ScanDialogActionRole.Destructive, { selected.add("discard") },
                            Modifier.testTag("discard")) { Text("Discard") }
                        ScanDialogAction(ScanDialogActionRole.Secondary, { selected.add("continue") },
                            Modifier.testTag("continue")) { Text("Continue") }
                        ScanDialogAction(ScanDialogActionRole.Primary, { selected.add("save") },
                            Modifier.testTag("save")) { Text("Save") }
                    }
                }
            }
        }
        fun bounds(tag: String) = ui.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val discard = bounds("discard")
        val keep = bounds("continue")
        val save = bounds("save")
        assertTrue(discard.right < keep.left && keep.right < save.left)
        assertTrue(discard.bottom > keep.top && keep.bottom > save.top)

        ui.runOnIdle { width.value = 150.dp }
        val narrowDiscard = bounds("discard")
        val narrowKeep = bounds("continue")
        val narrowSave = bounds("save")
        assertTrue(narrowDiscard.bottom < narrowKeep.top && narrowKeep.bottom < narrowSave.top)
        ui.onNodeWithTag("continue").performClick()
        ui.onNodeWithTag("save").performClick()
        ui.onNodeWithTag("discard").performClick()
        ui.runOnIdle { assertEquals(listOf("continue", "save", "discard"), selected) }
    }

    @Test
    fun disabledPrimaryRetainsDisabledSemanticsAndCallback() {
        val enabled = mutableStateOf(false)
        var calls = 0
        ui.setContent {
            MaterialTheme {
                ScanDialogAction(ScanDialogActionRole.Primary, { calls++ },
                    Modifier.testTag("apply"), enabled.value) { Text("Apply") }
            }
        }
        val action = ui.onNodeWithTag("apply")
        action.assertIsNotEnabled()
        ui.runOnIdle { assertEquals(0, calls); enabled.value = true }
        action.assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(1, calls) }
    }
}
