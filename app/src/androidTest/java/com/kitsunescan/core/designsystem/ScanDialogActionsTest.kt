package com.kitsunescan.core.designsystem

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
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
        applyLabel: String = "Save",
        onLabelLayout: ((String, TextLayoutResult) -> Unit)? = null
    ) {
        ScanDialogActionRow {
            ScanDialogAction(ScanDialogActionRole.Destructive, { onAction("discard") },
                Modifier.testTag("discard")) {
                Text("Discard", onTextLayout = onLabelLayout?.let { callback ->
                    { result -> callback("discard", result) }
                })
            }
            ScanDialogAction(ScanDialogActionRole.Secondary, { onAction("continue") },
                Modifier.testTag("continue")) {
                Text(keepLabel, onTextLayout = onLabelLayout?.let { callback ->
                    { result -> callback("continue", result) }
                })
            }
            ScanDialogAction(ScanDialogActionRole.Primary, { onAction("save") },
                Modifier.testTag("save")) {
                Text(applyLabel, onTextLayout = onLabelLayout?.let { callback ->
                    { result -> callback("save", result) }
                })
            }
        }
    }

    private fun assertStackedAtEnd(container: Rect? = null) {
        val save = bounds("save")
        val keep = bounds("continue")
        val discard = bounds("discard")
        assertTrue(save.bottom < keep.top && keep.bottom < discard.top)
        assertEquals(save.right, keep.right, 1f)
        assertEquals(save.right, discard.right, 1f)
        if (container != null) {
            assertTrue(save.left > container.left)
            assertEquals(container.right, save.right, 1f)
        }
    }

    @Test
    fun thirdActionIsAtStartAndNarrowStackIsReversedAtEnd() {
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
        assertEquals(bounds("container").left, discard.left, 1f)
        val gap = with(ui.density) { 8.dp.roundToPx() }.toFloat()
        assertTrue(discard.right + gap < keep.left)
        assertEquals(gap, save.left - keep.right, 1f)
        assertTrue(discard.bottom > keep.top && keep.bottom > save.top)
        assertEquals(bounds("container").right, save.right, 1f)

        ui.runOnIdle { width.value = 150.dp }
        assertStackedAtEnd(bounds("container"))
        fun touch(tag: String) = ui.onNodeWithTag(tag).fetchSemanticsNode().touchBoundsInRoot
        assertEquals(gap, touch("continue").top - touch("save").bottom, 1f)
        ui.onNodeWithTag("save").performClick()
        ui.onNodeWithTag("continue").performClick()
        ui.onNodeWithTag("discard").performClick()
        ui.runOnIdle { assertEquals(listOf("save", "continue", "discard"), selected) }
    }

    @Test
    fun realDialogWithLargeFontStacksLongLabelsWithoutClipping() {
        val selected = mutableListOf<String>()
        val labelLayouts = mutableMapOf<String, TextLayoutResult>()
        ui.setContent {
            MaterialTheme {
                ScanDialog(
                    onDismissRequest = { selected.add("dismiss") },
                    // The dialog has its own Compose root and resets LocalDensity.
                    // Override font scale inside each dialog slot, not the caller.
                    title = {
                        val density = LocalDensity.current
                        CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                            Text("Exit editing?")
                        }
                    },
                    text = {
                        val density = LocalDensity.current
                        CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                            Text("Keep your changes?")
                        }
                    },
                    confirmButton = {
                        val density = LocalDensity.current
                        CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                            ExitActions({ selected.add(it) }, "Keep editing", "Apply touch-up",
                                onLabelLayout = { tag, result -> labelLayouts[tag] = result })
                        }
                    }
                )
            }
        }
        ui.onNodeWithText("Exit editing?").assertIsDisplayed()
        assertStackedAtEnd()
        listOf("save" to "Apply touch-up", "continue" to "Keep editing", "discard" to "Discard")
            .forEach { (tag, label) ->
                val button = bounds(tag)
                val text = ui.onNodeWithText(label, useUnmergedTree = true)
                    .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue("$label must fit inside its button",
                    text.width > 0 && text.height > 0 &&
                        text.left >= button.left - 1f && text.right <= button.right + 1f &&
                        text.top >= button.top - 1f && text.bottom <= button.bottom + 1f)
                // Read the actual measured text layout from onTextLayout rather than
                // asking the accessibility semantics layer to reconstruct a layout.
                val result = ui.runOnIdle {
                    checkNotNull(labelLayouts[tag]) { "No measured layout for $label" }
                }
                assertEquals("$label must use 200% font scale", 2f,
                    result.layoutInput.density.fontScale, 0.001f)
                assertEquals(label, result.layoutInput.text.text)
                assertTrue("$label overflow: size=${result.size}, " +
                    "paragraph=${result.multiParagraph.width}x${result.multiParagraph.height}, " +
                    "width=${result.didOverflowWidth}, height=${result.didOverflowHeight}",
                    !result.hasVisualOverflow)
                assertTrue("$label has ellipsized lines",
                    (0 until result.lineCount).none { result.isLineEllipsized(it) })
                assertEquals("$label must retain all characters", label.length,
                    result.getLineEnd(result.lineCount - 1))
                ui.onNodeWithTag(tag).performClick()
            }
        ui.runOnIdle { assertEquals(listOf("save", "continue", "discard"), selected) }
    }

    @Test
    fun doubleActionsUseSlotOrderAndStackAtLargeScaleEvenForShortLabels() {
        val scale = mutableStateOf(1f)
        val calls = mutableListOf<String>()
        ui.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, scale.value)) {
                ScanDialogActionRow {
                    ScanDialogAction(ScanDialogActionRole.Secondary, { calls.add("cancel") },
                        Modifier.testTag("cancel")) { Text("取消") }
                    ScanDialogAction(ScanDialogActionRole.Destructive, { calls.add("delete") },
                        Modifier.testTag("delete")) { Text("删除") }
                }
            }
        }
        assertTrue(bounds("cancel").right < bounds("delete").left)
        ui.runOnIdle { scale.value = 2f }
        val cancel = bounds("cancel")
        val delete = bounds("delete")
        assertTrue(delete.bottom < cancel.top)
        assertEquals(delete.right, cancel.right, 1f)
        ui.onNodeWithTag("cancel").performClick()
        ui.onNodeWithTag("delete").performClick()
        ui.runOnIdle { assertEquals(listOf("cancel", "delete"), calls) }
    }

    @Test
    fun footerInheritsThemeColorsWithoutChangingFunctionalButtonsInBody() {
        val source = mutableStateOf(ColorSource.BRAND)
        val dark = mutableStateOf(false)
        val actual = mutableMapOf<String, Color>()
        val expected = mutableMapOf<String, Color>()
        ui.setContent {
            val colors = scanColors(source.value, UiSettings().seed, dark.value)
            MaterialTheme(colorScheme = colors) {
                @Composable
                fun Action(id: String, role: ScanDialogActionRole, color: Color) {
                    ScanDialogAction(role, {}) {
                        actual[id] = LocalContentColor.current
                        expected[id] = color
                        Text(id)
                    }
                }
                ScanDialog(
                    onDismissRequest = {},
                    title = { Text("测试") },
                    text = { Action("retry", ScanDialogActionRole.Primary, colors.onPrimary) },
                    confirmButton = {
                        ScanDialogActionRow {
                            Action("discard", ScanDialogActionRole.Destructive, colors.error)
                            Action("edit", ScanDialogActionRole.Secondary, colors.primary)
                            Action("save", ScanDialogActionRole.Primary, colors.primary)
                        }
                    }
                )
            }
        }
        for (palette in listOf(ColorSource.BRAND, ColorSource.INARI, ColorSource.DYNAMIC)) {
            for (night in listOf(false, true)) {
                ui.runOnIdle { source.value = palette; dark.value = night }
                ui.runOnIdle {
                    assertEquals(4, actual.size)
                    assertEquals(expected, actual)
                }
            }
        }
    }

    @Test
    fun allRolesRenderWithMinimumTouchTargets() {
        val selected = mutableListOf<ScanDialogActionRole>()
        var minimumTouchPx = 0f
        ui.setContent {
            MaterialTheme {
                minimumTouchPx = with(LocalDensity.current) { 48.dp.toPx() }
                ScanDialog(onDismissRequest = {}, title = { Text("Roles") }, confirmButton = {
                    Column {
                        ScanDialogActionRole.entries.forEach { role ->
                            ScanDialogAction(role, { selected.add(role) },
                                Modifier.testTag(role.name)) { Text(role.name) }
                        }
                    }
                })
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
                ScanDialog(onDismissRequest = {}, title = { Text("Confirm") }, confirmButton = {
                    ScanDialogAction(ScanDialogActionRole.Primary, { calls++ },
                        Modifier.testTag("apply"), enabled.value) { Text("Apply") }
                })
            }
        }
        val action = ui.onNodeWithTag("apply")
        action.assertIsNotEnabled()
        ui.runOnIdle { assertEquals(0, calls); enabled.value = true }
        action.assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(1, calls) }
    }
}
