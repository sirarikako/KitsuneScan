package com.kitsunescan.feature.editor

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ComparisonHandleTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun disabledHandleRejectsDragAndProgressAdjustment() {
        val enabled = mutableStateOf(false)
        val viewport = mutableStateOf(BrushViewport())
        ui.setContent {
            MaterialTheme {
                BoxWithConstraints(Modifier.size(240.dp)) {
                    val bounds = Rect(0f, 0f, constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
                    ComparisonHandle(bounds, bounds, viewport, "comparison-handle", enabled = enabled.value)
                }
            }
        }

        val handle = ui.onNodeWithTag("comparison-handle")
        handle.assertIsNotEnabled().assert(SemanticsMatcher.keyNotDefined(SemanticsActions.SetProgress))
        handle.performTouchInput { swipe(center, center + Offset(width.toFloat(), 0f)) }
        ui.runOnIdle {
            assertEquals(.5f, viewport.value.split, .001f)
            enabled.value = true
        }
        handle.assertIsEnabled().assert(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        handle.performTouchInput { swipe(center, center + Offset(width.toFloat(), 0f)) }
        ui.runOnIdle { assertTrue(viewport.value.split > .5f) }
    }
}
