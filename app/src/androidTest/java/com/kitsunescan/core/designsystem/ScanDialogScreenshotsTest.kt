package com.kitsunescan.core.designsystem

import android.graphics.Bitmap
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.R
import com.kitsunescan.feature.awaitScreenshotFrames
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Same strings, device, and palette on both sides; no legacy switch in the app. */
@RunWith(AndroidJUnit4::class)
class ScanDialogScreenshotsTest {
    @get:Rule val ui = createComposeRule()

    private enum class Sample { Single, Double, Delete, Triple }

    @Test
    fun compareFourDialogs() {
        if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") != "true") return
        val current = mutableStateOf(Sample.Single to true)
        ui.setContent {
            MaterialTheme(colorScheme = brandColorScheme(isSystemInDarkTheme())) {
                val (sample, before) = current.value
                key(sample, before) { SampleDialog(sample, before) }
            }
        }
        for (sample in Sample.entries) {
            for (before in listOf(true, false)) {
                ui.runOnIdle { current.value = sample to before }
                ui.onNodeWithTag("confirm").assertIsDisplayed()
                capture(sample.name.lowercase() + if (before) "-before" else "-after")
            }
        }
    }

    @Composable
    private fun SampleDialog(sample: Sample, before: Boolean) {
        val title: @Composable () -> Unit = {
            Text(stringResource(when (sample) {
                Sample.Single -> R.string.ai_progress_title
                Sample.Double -> R.string.output_overwrite_preset
                Sample.Delete -> R.string.delete
                Sample.Triple -> R.string.editor_exit
            }))
        }
        val message: (@Composable () -> Unit)? = when (sample) {
            Sample.Single -> { {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    LinearProgressIndicator(progress = { .5f }, modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.ai_progress_tiles, 2, 4))
                }
            } }
            Sample.Double -> null
            Sample.Delete -> { { Text(stringResource(R.string.delete_confirm, 1)) } }
            Sample.Triple -> { { Text(stringResource(R.string.editor_exit_message)) } }
        }
        val dismiss: (@Composable () -> Unit)? = when (sample) {
            Sample.Double, Sample.Delete -> { {
                ScanDialogAction(
                    if (sample == Sample.Delete) ScanDialogActionRole.Secondary else ScanDialogActionRole.Neutral,
                    {}
                ) { Text(stringResource(R.string.cancel)) }
            } }
            else -> null
        }
        val confirm: @Composable () -> Unit = {
            val action: @Composable () -> Unit = {
                if (sample == Sample.Triple) {
                    ScanDialogAction(ScanDialogActionRole.Destructive, {}) { Text(stringResource(R.string.editor_discard)) }
                    ScanDialogAction(ScanDialogActionRole.Secondary, {}) { Text(stringResource(R.string.editor_continue)) }
                }
                val (role, label) = when (sample) {
                    Sample.Single -> ScanDialogActionRole.Neutral to R.string.cancel
                    Sample.Delete -> ScanDialogActionRole.Destructive to R.string.delete
                    else -> ScanDialogActionRole.Primary to R.string.save
                }
                ScanDialogAction(role, {}, Modifier.testTag("confirm")) { Text(stringResource(label)) }
            }
            when {
                sample != Sample.Triple -> action()
                before -> BaselineExitRow(action)
                else -> ScanDialogActionRow(action)
            }
        }
        // Outside the footer scope the same Primary/Secondary controls still
        // render as Button/OutlinedButton, as on f11e0b40.
        if (before) AlertDialog(onDismissRequest = {}, title = title, text = message,
            confirmButton = confirm, dismissButton = dismiss)
        else ScanDialog({}, title, message, confirm, dismiss)
    }

    /** f11e0b40 editor exit: end group or reversed, full-width stack. */
    @Composable
    private fun BaselineExitRow(content: @Composable () -> Unit) {
        Layout(content, Modifier.fillMaxWidth()) { items, constraints ->
            val gap = 8.dp.roundToPx()
            val width = constraints.maxWidth
            val stacked = items.sumOf { it.maxIntrinsicWidth(Constraints.Infinity).coerceAtLeast(48.dp.roundToPx()) } +
                gap * 2 > width
            val buttons = items.map {
                it.measure(if (stacked) Constraints.fixedWidth(width) else Constraints(maxWidth = width))
            }
            val height = if (stacked) buttons.sumOf { it.height } + gap * 2 else buttons.maxOf { it.height }
            layout(width, height) {
                var x = width - buttons.sumOf { it.width } - gap * 2
                var y = 0
                for (button in if (stacked) buttons.asReversed() else buttons) {
                    button.placeRelative(if (stacked) 0 else x, if (stacked) y else (height - button.height) / 2)
                    x += button.width + gap
                    y += button.height + gap
                }
            }
        }
    }

    // There is no Japanese translation in the app. Stress the real component
    // with Japanese labels rather than claiming coverage from English fallback.
    @Test
    fun japaneseActionsRemainReachable() {
        ui.setContent {
            MaterialTheme(colorScheme = brandColorScheme(isSystemInDarkTheme())) {
                ScanDialog({}, title = { Text("編集内容を保存しますか？") },
                    text = { Text("保存した下書きを適用するか、今回の変更を破棄します。") },
                    confirmButton = {
                        ScanDialogActionRow {
                            ScanDialogAction(ScanDialogActionRole.Destructive, {}, Modifier.testTag("discard")) {
                                Text("変更を破棄")
                            }
                            ScanDialogAction(ScanDialogActionRole.Secondary, {}, Modifier.testTag("edit")) {
                                Text("編集を続ける")
                            }
                            ScanDialogAction(ScanDialogActionRole.Primary, {}, Modifier.testTag("save")) {
                                Text("保存")
                            }
                        }
                    })
            }
        }
        ui.onNodeWithText("編集内容を保存しますか？").assertIsDisplayed()
        for (tag in listOf("save", "edit", "discard")) {
            ui.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().performClick()
        }
        if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") == "true") {
            capture("japanese-actions")
        }
    }

    private fun capture(name: String) {
        ui.waitForIdle()
        ui.awaitScreenshotFrames(name)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val folder = File(instrumentation.targetContext.cacheDir, "comparison-screenshots").apply { mkdirs() }
            File(folder, "$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }
}
