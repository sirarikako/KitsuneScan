package com.kitsunescan.core.designsystem

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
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

    private fun bounds(tag: String): Rect =
        ui.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot

    @Composable
    private fun ExitActions(
        onAction: (String) -> Unit,
        keepLabel: String = "Continue",
        applyLabel: String = "Save"
    ) {
        ScanDialogActionRow {
            ScanDialogAction(ScanDialogActionRole.Destructive, { onAction("discard") },
                Modifier.testTag("discard")) { Text("Discard") }
            ScanDialogAction(ScanDialogActionRole.Secondary, { onAction("continue") },
                Modifier.testTag("continue")) { Text(keepLabel) }
            ScanDialogAction(ScanDialogActionRole.Primary, { onAction("save") },
                Modifier.testTag("save")) { Text(applyLabel) }
        }
    }

    private fun assertStackedFullWidth(container: Rect? = null) {
        val save = bounds("save")
        val keep = bounds("continue")
        val discard = bounds("discard")
        assertTrue(save.bottom < keep.top && keep.bottom < discard.top)
        assertEquals(save.left, keep.left, 1f)
        assertEquals(save.right, keep.right, 1f)
        assertEquals(save.left, discard.left, 1f)
        assertEquals(save.right, discard.right, 1f)
        if (container != null) {
            assertEquals(container.left, save.left, 1f)
            assertEquals(container.right, save.right, 1f)
        }
    }

    @Test
    fun threeActionsKeepHorizontalOrderAndStackInReverseAtFullWidth() {
        val width = mutableStateOf(320.dp)
        val selected = mutableListOf<String>()
        ui.setContent {
            MaterialTheme {
                Box(Modifier.width(width.value).testTag("container")) {
                    ExitActions({ selected.add(it) })
                }
            }
        }
        val discard = bounds("discard")
        val keep = bounds("continue")
        val save = bounds("save")
        assertTrue(discard.right < keep.left && keep.right < save.left)
        assertTrue(discard.bottom > keep.top && keep.bottom > save.top)
        assertEquals(bounds("container").right, save.right, 1f)

        ui.runOnIdle { width.value = 150.dp }
        assertStackedFullWidth(bounds("container"))
        ui.onNodeWithTag("save").performClick()
        ui.onNodeWithTag("continue").performClick()
        ui.onNodeWithTag("discard").performClick()
        ui.runOnIdle { assertEquals(listOf("save", "continue", "discard"), selected) }
    }

    @Test
    fun realDialogWithLargeFontStacksLongLabelsWithoutClipping() {
        val selected = mutableListOf<String>()
        ui.setContent {
            MaterialTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                    ScanDialog(
                        onDismissRequest = { selected.add("dismiss") },
                        title = { Text("Exit editing?") },
                        text = { Text("Keep your changes?") },
                        confirmButton = {
                            ExitActions({ selected.add(it) }, "Keep editing", "Apply touch-up")
                        }
                    )
                }
            }
        }
        ui.onNodeWithText("Exit editing?").assertIsDisplayed()
        assertStackedFullWidth()
        listOf("save" to "Apply touch-up", "continue" to "Keep editing", "discard" to "Discard")
            .forEach { (tag, label) ->
                val button = bounds(tag)
                val text = ui.onNodeWithText(label, useUnmergedTree = true)
                    .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue("$label must fit inside its button",
                    text.width > 0 && text.height > 0 &&
                        text.left >= button.left - 1f && text.right <= button.right + 1f &&
                        text.top >= button.top - 1f && text.bottom <= button.bottom + 1f)
                // The layout result must retain every line, not just a clipped visible bounds.
                val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                ui.onNodeWithText(label, useUnmergedTree = true)
                    .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) {
                        it(results)
                    }
                assertTrue(results.isNotEmpty() && results.none { it.hasVisualOverflow })
                ui.onNodeWithTag(tag).performClick()
            }
        ui.runOnIdle { assertEquals(listOf("save", "continue", "discard"), selected) }
    }

    @Test
    fun allRolesRenderWithMinimumTouchTargets() {
        val selected = mutableListOf<ScanDialogActionRole>()
        var minimumTouchPx = 0f
        ui.setContent {
            MaterialTheme {
                minimumTouchPx = with(LocalDensity.current) { 48.dp.toPx() }
                Column {
                    ScanDialogActionRole.entries.forEach { role ->
                        ScanDialogAction(role, { selected.add(role) },
                            Modifier.testTag(role.name)) { Text(role.name) }
                    }
                }
            }
        }
        ScanDialogActionRole.entries.forEach { role ->
            val action = ui.onNodeWithTag(role.name).assertIsDisplayed().assertIsEnabled()
            val touch = action.fetchSemanticsNode().touchBoundsInRoot
            assertTrue("${role.name} touch width", touch.width >= minimumTouchPx - 1f)
            assertTrue("${role.name} touch height", touch.height >= minimumTouchPx - 1f)
            action.performClick()
        }
        ui.runOnIdle { assertEquals(ScanDialogActionRole.entries.toList(), selected) }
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
