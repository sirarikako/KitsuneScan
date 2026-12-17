package com.kitsunescan.feature.output

import android.app.Activity
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import com.kitsunescan.R
import com.kitsunescan.core.data.OutputPreferences
import com.kitsunescan.core.designsystem.KitsuneScanTheme
import com.kitsunescan.core.designsystem.UiPreferences
import com.kitsunescan.feature.settings.SettingsScreen
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class CalibrationNavigationTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun bothBackPathsWaitForExportPickerAndRecordSave() {
        // Run the real PDF export; hold only the external destination picker.
        val activity = ui.activity
        val preferences = UiPreferences(activity)
        val prefs = OutputPreferences(activity)
        val owner = object : ActivityResultRegistryOwner {
            var picker: Int? = null
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
                    options: ActivityOptionsCompat?
                ) {
                    check(contract is ActivityResultContracts.CreateDocument)
                    picker = requestCode
                }
            }
        }
        ui.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                KitsuneScanTheme(activity, preferences) {
                    SettingsScreen(activity) { fail("Back must stay in Settings") }
                }
            }
        }
        val entry = ui.onNodeWithTag("output-calibration-entry")
        entry.performScrollTo().performClick()
        ui.waitUntil(20_000) { ui.onAllNodesWithTag("calibration-pdf").fetchSemanticsNodes().isNotEmpty() }
        val pdf = ui.onNodeWithTag("calibration-pdf")
        val back = ui.onNodeWithTag("settings-back")
        fun startAndBackImmediately(tag: String) {
            val action = ui.onNodeWithTag(tag).performScrollTo().assertIsEnabled()
                .fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
            val toolbar = back.fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
            // Same main-loop turn: do not race the background write or wait for a recomposition.
            ui.runOnIdle {
                action()
                toolbar()
                activity.onBackPressedDispatcher.onBackPressed()
            }
            entry.assertDoesNotExist()
        }
        startAndBackImmediately("calibration-pdf")
        ui.waitUntil(20_000) { ui.runOnIdle { owner.picker != null } }
        pdf.assertIsNotEnabled()
        back.performClick()
        ui.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        pdf.assertIsNotEnabled()
        ui.runOnIdle {
            assertTrue(owner.activityResultRegistry.dispatchResult(checkNotNull(owner.picker), Activity.RESULT_CANCELED, null))
        }
        ui.onNodeWithText(activity.getString(R.string.output_cancelled)).assertExists()
        pdf.assertIsEnabled()

        val printer = "CI-" + UUID.randomUUID()
        try {
            ui.onNodeWithTag("calibration-printer").performScrollTo().performTextReplacement(printer)
            startAndBackImmediately("calibration-save-record")
            ui.waitUntil(10_000) { prefs.calibrations().any { it.printer == printer } }
            ui.waitUntil(10_000) {
                ui.onAllNodes(hasTestTag("calibration-pdf") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            back.performClick()
            entry.assertExists()
        } finally {
            prefs.calibrations().filter { it.printer == printer }.forEach {
                activity.getSharedPreferences("output_settings_v1", Activity.MODE_PRIVATE)
                    .edit().remove("calibration:" + it.recordedAt).commit()
            }
        }
    }
}
