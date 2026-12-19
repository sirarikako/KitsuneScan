package com.kitsunescan.feature.output

import android.content.res.Configuration
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class OutputProgressDialogTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun shortTaskStaysHiddenAndLongTaskShowsPagePercentElapsedAndExactCancel() {
        var fakeNow = 0L
        var state by mutableStateOf<OutputProgressState?>(
            OutputProgressState(
                taskId = 1L,
                titleRes = R.string.output_progress_export_pdf,
                stage = OutputProgressStage.PROCESSING_PAGES,
                activePage = 12,
                completedPages = 11,
                totalPages = 27,
                startedAtNanos = 0L
            )
        )
        var cancels = 0
        ui.mainClock.autoAdvance = false
        ui.setContent {
            val base = LocalContext.current
            val currentConfig = LocalConfiguration.current
            val zhConfig = remember(currentConfig) {
                Configuration(currentConfig).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
            }
            val zhCtx = remember(base, zhConfig) {
                base.createConfigurationContext(zhConfig)
            }
            CompositionLocalProvider(
                LocalConfiguration provides zhConfig,
                LocalContext provides zhCtx,
                LocalResources provides zhCtx.resources
            ) {
                MaterialTheme {
                    state?.let {
                        OutputProgressDialog(
                            state = it,
                            onCancel = {
                                cancels++
                                state = state?.copy(cancelling = true)
                            },
                            clockNanos = { fakeNow },
                            showDelayMs = 300L
                        )
                    }
                }
            }
        }
        // Before 300ms delay expires, the dialog must not flash.
        ui.mainClock.advanceTimeBy(150L)
        ui.waitForIdle()
        ui.onNodeWithTag("output-progress-dialog").assertDoesNotExist()

        // Crossing 300ms shows the modal dialog with real page, integer percent, elapsed, and strictly "取消".
        fakeNow = 13_400_000_000L
        ui.mainClock.advanceTimeBy(200L)
        ui.waitForIdle()
        ui.onNodeWithTag("output-progress-dialog").assertIsDisplayed()
        ui.onNodeWithText("正在导出 PDF").assertIsDisplayed()
        ui.onNodeWithText("正在处理第 12 / 27 页").assertIsDisplayed()
        ui.onNodeWithText("40%").assertIsDisplayed()
        ui.onNodeWithText("已用时 00:13").assertIsDisplayed()
        ui.onNodeWithTag("output-progress-cancel").assertTextEquals("取消")
        ui.onNodeWithText("取消导出").assertDoesNotExist()

        // Finalizing PDF switches off determinate percentage (no fake 100% linger).
        state = state?.copy(stage = OutputProgressStage.FINALIZING_PDF, completedPages = 27)
        ui.mainClock.advanceTimeBy(100L)
        ui.waitForIdle()
        ui.onNodeWithText("正在完成 PDF…").assertIsDisplayed()
        ui.onNodeWithTag("output-progress-percent").assertDoesNotExist()

        // Saving file stage shows real byte percentage while copying.
        state = state?.copy(stage = OutputProgressStage.SAVING_FILE, bytesCopied = 500L, totalBytes = 1000L)
        ui.mainClock.advanceTimeBy(100L)
        ui.waitForIdle()
        ui.onNodeWithText("正在保存文件…").assertIsDisplayed()
        ui.onNodeWithText("50%").assertIsDisplayed()

        // Tapping outside the centered dialog card on the scrim (below status bar) must not dismiss or cancel.
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val metrics = ui.activity.resources.displayMetrics
        val scrimX = metrics.widthPixels / 2f
        val scrimY = metrics.heightPixels / 8f
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, scrimX, scrimY, 0)
        val up = MotionEvent.obtain(downTime, downTime + 40L, MotionEvent.ACTION_UP, scrimX, scrimY, 0)
        try {
            automation.injectInputEvent(down, true)
            automation.injectInputEvent(up, true)
        } finally {
            down.recycle()
            up.recycle()
        }
        ui.mainClock.advanceTimeBy(100L)
        ui.waitForIdle()
        assertEquals(0, cancels)
        ui.onNodeWithTag("output-progress-dialog").assertIsDisplayed()

        // Clicking cancel enters cancelling state and blocks duplicate invocations.
        ui.onNodeWithTag("output-progress-cancel").performClick()
        ui.mainClock.advanceTimeBy(100L)
        ui.waitForIdle()
        assertEquals(1, cancels)
        ui.onNodeWithText("正在取消…").assertIsDisplayed()
        ui.onNodeWithTag("output-progress-cancel").assertIsNotEnabled()
        ui.onNodeWithTag("output-progress-percent").assertDoesNotExist()

        // Clearing state after worker cleanup dismisses the dialog.
        state = null
        ui.mainClock.advanceTimeBy(50L)
        ui.waitForIdle()
        ui.onNodeWithTag("output-progress-dialog").assertDoesNotExist()
    }

    @Test fun backPressTriggersCancelAndLargeFontDarkThemeStaysReachable() {
        var cancels = 0
        val state = OutputProgressState(
            taskId = 2L,
            titleRes = R.string.output_progress_prepare_share,
            stage = OutputProgressStage.PROCESSING_PAGES,
            activePage = 3,
            completedPages = 2,
            totalPages = 10,
            startedAtNanos = 0L
        )
        ui.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2.0f)) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    OutputProgressDialog(
                        state = state,
                        onCancel = { cancels++ },
                        clockNanos = { 3_661_000_000_000L },
                        showDelayMs = 0L
                    )
                }
            }
        }
        ui.waitForIdle()
        ui.onNodeWithTag("output-progress-dialog").assertIsDisplayed()
        ui.onNodeWithTag("output-progress-elapsed").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("output-progress-elapsed").assertTextContains("01:01:01", substring = true)
        ui.onNodeWithTag("output-progress-cancel").performScrollTo().assertIsDisplayed()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        ui.waitUntil(5_000) { cancels == 1 }
        assertTrue("Expected back press to invoke onCancel once, got $cancels", cancels == 1)
    }
}
