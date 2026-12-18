package com.kitsunescan.feature.editor

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BrushSnackbarLayoutTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun snackbarFollowsMeasuredPanelWithGestureThreeButtonAndSideInsets() {
        val layout = mutableStateOf(Layout(280.dp, 360.dp, 100.dp, 24.dp))
        val snack = SnackbarHostState()
        val message = "Unable to apply local edits"
        ui.setContent {
            MaterialTheme {
                val current = layout.value
                LaunchedEffect(snack) { snack.showSnackbar(message, duration = SnackbarDuration.Indefinite) }
                Box(Modifier.width(current.width).height(current.height).testTag("brush-body")
                    .windowInsetsPadding(WindowInsets(right = current.sideInset, bottom = current.bottomInset))) {
                    val host = rememberEditorWorkspaceHost(snack)
                    host(WorkspaceSlots(
                        mode = WorkspaceVisualMode.BRUSH,
                        top = { Spacer(Modifier.fillMaxWidth().height(48.dp)) },
                        canvas = {},
                        bottom = {
                            Column(Modifier.fillMaxWidth().testTag("brush-test-panel")) {
                                Spacer(Modifier.height(current.tools))
                            }
                        }
                    ))
                }
            }
        }

        fun assertAbovePanel() {
            ui.onNodeWithText(message).assertIsDisplayed()
            val body = ui.onNodeWithTag("brush-body").fetchSemanticsNode().boundsInRoot
            val panel = ui.onNodeWithTag("brush-test-panel").fetchSemanticsNode().boundsInRoot
            val host = ui.onNodeWithTag("workspace-snackbar").fetchSemanticsNode().boundsInRoot
            assertTrue(host.top >= body.top && host.bottom <= panel.top + 1f)
            assertTrue(host.height > 0 && host.right <= panel.right + 1f)
        }

        assertAbovePanel()
        ui.runOnIdle { layout.value = Layout(280.dp, 360.dp, 100.dp, 48.dp) }
        assertAbovePanel()
        ui.runOnIdle { layout.value = Layout(320.dp, 220.dp, 102.dp, 0.dp, 48.dp) }
        assertAbovePanel()
    }

    @Test
    fun closeButtonDismissesCurrentEditorMessage() {
        val snack = SnackbarHostState()
        val message = "Unable to save"
        ui.mainClock.autoAdvance = false
        ui.setContent {
            MaterialTheme {
                LaunchedEffect(snack) { snack.showSnackbar(EditorSnackbar(message) {}) }
                EditorSnackbarHost(snack)
            }
        }
        ui.mainClock.advanceTimeBy(500)
        ui.onNodeWithText(message).assertIsDisplayed()
        ui.onNode(hasClickAction()).assertIsDisplayed().performClick()
        ui.mainClock.advanceTimeBy(500)
        ui.onNodeWithText(message).assertDoesNotExist()
    }

    private data class Layout(
        val width: Dp,
        val height: Dp,
        val tools: Dp,
        val bottomInset: Dp,
        val sideInset: Dp = 0.dp
    )
}
