package com.kitsunescan.feature

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.R
import com.kitsunescan.core.data.LocalAiPreferences
import com.kitsunescan.engine.ai.QualityPresetResolver
import com.kitsunescan.feature.quality.QualityInt
import com.kitsunescan.feature.quality.QualityScore
import com.kitsunescan.feature.settings.settingsWriter
import com.kitsunescan.restoration.AiOutputMode
import com.kitsunescan.restoration.QualityComposition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsValueSyncTest {
    @get:Rule val ui = createComposeRule()

    private fun progress(tag: String) = ui.onNodeWithTag(tag).fetchSemanticsNode()
        .config[SemanticsProperties.ProgressBarRangeInfo].current

    @Test fun failedWritesRestoreSliderAndNumberWithoutWaitingForAnEmission() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = LocalAiPreferences(context)
        var attempts = 0
        ui.setContent {
            var failure by remember { mutableStateOf("") }
            val save = settingsWriter(preferences) { failure = it }
            fun reject() = save {
                attempts++
                error("Injected commit failure")
            }
            Column {
                QualityScore("Score", 0.25f, { reject() }, "score")
                QualityInt("Size", 320, 160..640, { reject() }, "size")
                Text(failure)
            }
        }
        val slider = ui.onNodeWithTag("score")
        slider.performTouchInput {
            down(percentOffset(.25f, .5f))
            moveTo(percentOffset(.8f, .5f))
        }
        assertTrue(progress("score") > .5f)
        ui.runOnIdle { assertEquals(0, attempts) }
        slider.performTouchInput { up() }
        assertEquals(.25f, progress("score"), .001f)
        ui.onNodeWithText("0.25").assertExists()
        ui.onNodeWithText(context.getString(R.string.settings_write_failed)).assertExists()
        ui.onNodeWithTag("size").performTextReplacement("480")
        ui.onNodeWithTag("size").assertTextContains("320")
        ui.runOnIdle { assertEquals(2, attempts) }
    }

    @Test fun effectiveValueWinsWhenClampedOrUnchangedAndNoCorrectionIsWrittenBack() {
        var writes = 0
        ui.setContent {
            var score by remember { mutableFloatStateOf(.3f) }
            var size by remember { mutableIntStateOf(320) }
            Column {
                QualityScore("Score", score, { writes++; score = it.coerceAtMost(.5f) }, "score")
                QualityInt("Size", size, 160..640, { writes++; size = it.coerceAtMost(400) }, "size")
            }
        }
        val field = ui.onNodeWithTag("size")
        field.performTextReplacement("4")
        field.assertTextContains("4")
        ui.runOnIdle { assertEquals(0, writes) }
        repeat(2) {
            ui.onNodeWithTag("score").performSemanticsAction(SemanticsActions.SetProgress) { it(.9f) }
            assertEquals(.5f, progress("score"), .001f)
            ui.onNodeWithText("0.50").assertExists()
            field.performTextReplacement("500")
            field.assertTextContains("400")
        }
        field.performTextReplacement("0400")
        field.assertTextContains("400")
        ui.runOnIdle { assertEquals(4, writes) }
    }

    @Test fun hybridThresholdsRefreshTogetherAfterOneCommit() {
        var writes = 0
        ui.setContent {
            var config by remember { mutableStateOf(QualityComposition(
                mode = AiOutputMode.HYBRID, handwritingThreshold = .3f, hardEraseThreshold = .7f
            )) }
            Column {
                QualityScore("Handwriting", config.handwritingThreshold, {
                    writes++
                    config = QualityPresetResolver.withHandwritingThreshold(config, it)
                }, "handwriting")
                QualityScore("Hard", config.hardEraseThreshold, {
                    writes++
                    config = QualityPresetResolver.withHardEraseThreshold(config, it)
                }, "hard")
            }
        }
        ui.onNodeWithTag("handwriting").performSemanticsAction(SemanticsActions.SetProgress) { it(.9f) }
        assertEquals(.9f, progress("hard"), .001f)
        ui.onAllNodesWithText("0.90").assertCountEquals(2)
        ui.onNodeWithTag("hard").performSemanticsAction(SemanticsActions.SetProgress) { it(.2f) }
        assertEquals(.2f, progress("handwriting"), .001f)
        ui.onAllNodesWithText("0.20").assertCountEquals(2)
        ui.runOnIdle { assertEquals(2, writes) }
    }
}
