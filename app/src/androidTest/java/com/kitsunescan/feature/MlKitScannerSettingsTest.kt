package com.kitsunescan.feature

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.kitsunescan.MainActivity
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.MlKitScannerMode
import com.kitsunescan.core.designsystem.UiPreferences
import com.kitsunescan.core.designsystem.createMlKitScannerOptions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class MlKitScannerSettingsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val stored get() = context.getSharedPreferences("scan_ui", Context.MODE_PRIVATE)
    private val key = "mlkit_scanner_mode"
    private var previous: String? = null

    @Before fun resetMode() {
        previous = stored.all[key] as? String
        stored.edit().remove(key).commit()
        ui.activityRule.scenario.recreate()
    }

    @After fun restoreMode() {
        stored.edit().putString(key, previous).commit()
    }

    private fun expected(mode: Int, singlePage: Boolean = false) = GmsDocumentScannerOptions.Builder()
        .setGalleryImportAllowed(true)
        .apply { if (singlePage) setPageLimit(1) }
        .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
        .setScannerMode(mode)
        .build()

    @Test fun missingInvalidAndWrongTypeFallbackAndFreshOptions() {
        ui.runOnIdle {
            val prefs = UiPreferences(context)
            assertEquals(MlKitScannerMode.FULL, prefs.settings.mlKitScannerMode)
            assertEquals(expected(GmsDocumentScannerOptions.SCANNER_MODE_FULL), prefs.createMlKitScannerOptions())
            prefs.update { it.copy(mlKitScannerMode = MlKitScannerMode.BASE) }
            assertEquals(expected(GmsDocumentScannerOptions.SCANNER_MODE_BASE), prefs.createMlKitScannerOptions())
            prefs.update { it.copy(mlKitScannerMode = MlKitScannerMode.BASE_WITH_FILTER) }
            assertEquals(expected(GmsDocumentScannerOptions.SCANNER_MODE_BASE_WITH_FILTER), prefs.createMlKitScannerOptions())
            assertEquals(expected(GmsDocumentScannerOptions.SCANNER_MODE_BASE_WITH_FILTER, singlePage = true),
                prefs.createMlKitScannerOptions(singlePage = true))
            assertEquals(expected(GmsDocumentScannerOptions.SCANNER_MODE_BASE_WITH_FILTER), prefs.createMlKitScannerOptions())
            assertEquals(MlKitScannerMode.BASE_WITH_FILTER, UiPreferences(context).settings.mlKitScannerMode)
            stored.edit().putString(key, "invalid").commit()
            assertEquals(MlKitScannerMode.FULL, UiPreferences(context).settings.mlKitScannerMode)
            stored.edit().putInt(key, 3).commit()
            assertEquals(MlKitScannerMode.FULL, UiPreferences(context).settings.mlKitScannerMode)
        }
    }

    private fun click(tag: String) {
        ui.waitUntil(20_000) { ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag(tag).performClick()
    }

    @Test fun scannerSettingsKeepModeAndDpiWithoutPageFilterChoices() {
        click("settings-open")
        click("settings-scanner")
        ui.waitUntil(20_000) { ui.onAllNodesWithTag("settings-mlkit-mode").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("settings-dpi").assert(hasText("${UiPreferences(context).settings.pdfDpi} DPI"))
        listOf(R.string.editor_original, R.string.editor_enhance, R.string.editor_gray, R.string.editor_bw)
            .forEach { ui.onNodeWithText(ui.activity.getString(it)).assertDoesNotExist() }
        if (InstrumentationRegistry.getArguments().getString("comparisonScreenshots") == "true") {
            val file = File(context.cacheDir, "comparison-screenshots/s17-scanner.png")
            file.parentFile?.mkdirs()
            val image = ui.onRoot().captureToImage().asAndroidBitmap()
            try {
                file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                image.recycle()
            }
        }
    }

    @Test fun selectModeShowsCurrentValueAndSurvivesActivityRecreation() {
        click("settings-open")
        click("settings-scanner")
        click("settings-mlkit-mode")
        ui.onNodeWithTag("mlkit-mode-FULL").assertIsSelected()
        click("mlkit-mode-BASE")
        ui.onNodeWithTag("mlkit-mode-BASE").assertIsSelected()
        click("settings-back")
        ui.onNodeWithTag("settings-mlkit-mode").assert(hasText(ui.activity.getString(R.string.settings_mlkit_base)))
        click("settings-mlkit-mode")
        click("mlkit-mode-BASE_WITH_FILTER")
        ui.onNodeWithTag("mlkit-mode-BASE_WITH_FILTER").assertIsSelected()
        ui.activityRule.scenario.recreate()
        ui.waitUntil(20_000) { ui.onAllNodesWithTag("mlkit-mode-BASE_WITH_FILTER").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("mlkit-mode-BASE_WITH_FILTER").assertIsSelected()
        click("mlkit-mode-FULL")
        ui.onNodeWithTag("mlkit-mode-FULL").assertIsSelected()
        assertEquals(MlKitScannerMode.FULL, UiPreferences(context).settings.mlKitScannerMode)
    }
}
