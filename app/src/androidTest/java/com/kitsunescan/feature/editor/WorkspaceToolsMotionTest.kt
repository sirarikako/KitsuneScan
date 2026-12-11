package com.kitsunescan.feature.editor

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceToolsMotionTest {
    private val motion = object : MotionDurationScale {
        override var scaleFactor: Float = 1f
    }
    @get:Rule val ui = createComposeRule(effectContext = motion)

    @Test fun toolHeightAndActionStayConsistentWhenMotionIsEnabledDisabledOrInterrupted() {
        val panel = mutableStateOf(EditorPanel.MAIN)
        var applications = 0
        ui.setContent {
            Column(Modifier.height(400.dp).fillMaxWidth()) {
                Box(Modifier.weight(1f).fillMaxWidth().testTag("motion-canvas"))
                WorkspaceTools(panel.value) { displayed, interactive ->
                    when (displayed) {
                        EditorPanel.ADJUST -> Box(Modifier.height(220.dp)) {
                            Button(
                                enabled = interactive,
                                onClick = { applications++ },
                                modifier = Modifier.testTag("motion-confirm")
                            ) { Text("Apply") }
                        }
                        else -> Box(Modifier.height(120.dp))
                    }
                }
            }
        }
        ui.mainClock.autoAdvance = false
        try {
            val canvas = ui.onNodeWithTag("motion-canvas")
            fun canvasHeight() = canvas.getUnclippedBoundsInRoot().let { it.bottom - it.top }
            val initial = canvasHeight()
            val confirm = ui.onNodeWithTag("motion-confirm")
            ui.runOnIdle { panel.value = EditorPanel.ADJUST }
            ui.mainClock.advanceTimeBy(96)
            val middle = canvasHeight()
            assertTrue(middle < initial)
            assertTrue(middle > 180.dp)
            confirm.assertIsNotEnabled()
            ui.mainClock.advanceTimeBy(360)
            assertEquals(180f, canvasHeight().value, 1f)
            confirm.assertIsEnabled().performClick()

            ui.runOnIdle { panel.value = EditorPanel.MAIN }
            ui.mainClock.advanceTimeBy(360)

            ui.runOnIdle { motion.scaleFactor = 0f; panel.value = EditorPanel.ADJUST }
            ui.mainClock.advanceTimeBy(64)
            assertEquals(180f, canvasHeight().value, 1f)
            confirm.assertIsEnabled().performClick()
            ui.runOnIdle { panel.value = EditorPanel.MAIN }
            ui.mainClock.advanceTimeBy(64)

            ui.runOnIdle { motion.scaleFactor = 1f; panel.value = EditorPanel.ADJUST }
            ui.mainClock.advanceTimeBy(64)
            ui.runOnIdle { panel.value = EditorPanel.MAIN }
            ui.mainClock.advanceTimeBy(64)
            ui.runOnIdle { panel.value = EditorPanel.ADJUST }
            ui.mainClock.advanceTimeBy(400)
            assertEquals(180f, canvasHeight().value, 1f)
            confirm.assertIsEnabled().performClick()
            ui.runOnIdle { assertEquals(3, applications) }
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }
}
