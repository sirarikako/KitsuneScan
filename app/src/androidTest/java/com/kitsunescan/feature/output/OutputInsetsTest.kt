package com.kitsunescan.feature.output

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test

class OutputInsetsTest {
    @get:Rule val ui = createComposeRule()

    @Test fun keyboardAndBottomBarShareTheSameSpace() {
        val keyboard = mutableStateOf(0.dp)
        ui.setContent {
            val bars = PaddingValues(top = 64.dp, bottom = 80.dp)
            Box(Modifier.requiredSize(320.dp, 560.dp).outputInsets(bars, WindowInsets(bottom = keyboard.value))) {
                Box(Modifier.fillMaxSize().testTag("viewport"))
            }
        }

        val viewport = ui.onNodeWithTag("viewport")
        viewport.assertHeightIsEqualTo(416.dp)
        ui.runOnIdle { keyboard.value = 48.dp }
        viewport.assertHeightIsEqualTo(416.dp)
        ui.runOnIdle { keyboard.value = 256.dp }
        viewport.assertHeightIsEqualTo(240.dp)
        ui.runOnIdle { keyboard.value = 0.dp }
        viewport.assertHeightIsEqualTo(416.dp)
    }
}
