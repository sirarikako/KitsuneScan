package com.kitsunescan.feature.editor

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BrushPreparationStatusTest {
    @get:Rule val ui = createComposeRule()

    private var session by mutableStateOf<Any?>(Any())
    private var retry by mutableStateOf(0)
    private var ready by mutableStateOf(false)
    private var failed by mutableStateOf(false)
    private val hint get() = ui.onNodeWithTag("brush-preparation-hint")
    private val retryButton get() = ui.onNodeWithTag("brush-preview-retry")

    private fun start() {
        ui.mainClock.autoAdvance = false
        ui.setContent {
            MaterialTheme {
                Box {
                    session?.let { key ->
                        BrushPreparationStatus(key, retry, ready, failed) {
                            retry++
                            failed = false
                        }
                    }
                }
            }
        }
        ui.mainClock.advanceTimeByFrame()
        hint.assertDoesNotExist()
    }

    private fun update(change: () -> Unit) {
        ui.runOnUiThread(change)
        ui.mainClock.advanceTimeByFrame()
    }

    @Test fun fastSuccessNeverShowsHint() {
        start()
        ui.mainClock.advanceTimeBy(448)
        hint.assertDoesNotExist()
        update { ready = true }
        ui.mainClock.advanceTimeBy(600)
        hint.assertDoesNotExist()
    }

    @Test fun slowSuccessRemovesVisibleHintOnTheReadyFrame() {
        start()
        ui.mainClock.advanceTimeBy(464)
        hint.assertDoesNotExist()
        ui.mainClock.advanceTimeBy(80)
        hint.assertIsDisplayed()
        update { ready = true }
        hint.assertDoesNotExist()
    }

    @Test fun failureIsImmediateAndRetryStartsAFreshDelay() {
        start()
        ui.mainClock.advanceTimeBy(320)
        update { failed = true }
        retryButton.assertIsDisplayed().assertIsEnabled().performClick()
        ui.mainClock.advanceTimeByFrame()
        retryButton.assertDoesNotExist()
        ui.mainClock.advanceTimeBy(320)
        hint.assertDoesNotExist()
        ui.mainClock.advanceTimeBy(224)
        hint.assertIsDisplayed()
        update { failed = true }
        hint.assertDoesNotExist()
        retryButton.assertIsDisplayed()
    }

    @Test fun newSessionAndNewAttemptCannotInheritTimerOrVisibleHint() {
        start()
        ui.mainClock.advanceTimeBy(320)
        update { session = Any() }
        ui.mainClock.advanceTimeBy(320)
        hint.assertDoesNotExist()
        ui.mainClock.advanceTimeBy(224)
        hint.assertIsDisplayed()
        update { retry++ }
        hint.assertDoesNotExist()
        ui.mainClock.advanceTimeBy(544)
        hint.assertIsDisplayed()
        update { session = Any() }
        hint.assertDoesNotExist()
    }

    @Test fun earlyExitDoesNotLeakIntoReentry() {
        start()
        val previous = session
        ui.mainClock.advanceTimeBy(320)
        update { session = null }
        ui.mainClock.advanceTimeBy(240)
        hint.assertDoesNotExist()
        update { session = previous }
        ui.mainClock.advanceTimeBy(320)
        hint.assertDoesNotExist()
        ui.mainClock.advanceTimeBy(224)
        hint.assertIsDisplayed()
    }
}
