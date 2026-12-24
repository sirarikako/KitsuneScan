package com.kitsunescan.feature

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.core.designsystem.UiPreferences
import com.kitsunescan.engine.ai.QualityPreset
import com.kitsunescan.engine.ai.QualityPresetResolver
import com.kitsunescan.restoration.AiOutputMode
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Navigate the shipped settings graph. Capture the whole test display, including popup windows. */
@RunWith(AndroidJUnit4::class)
class SettingsScreenshotsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val captureEnabled get() = InstrumentationRegistry.getArguments().getString("comparisonScreenshots") == "true"

    private val originalUi by lazy { UiPreferences(inst.targetContext).settings }

    @After fun restoreUi() {
        if (captureEnabled) UiPreferences(inst.targetContext).update { originalUi }
    }

    private fun node(tag: String): SemanticsNodeInteraction {
        ui.waitUntil(20_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        return ui.onNodeWithTag(tag)
    }

    private fun open(tag: String) {
        node(tag).performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
    }

    private fun back() {
        node("settings-back").performClick()
    }

    private fun capture(name: String) {
        ui.waitForIdle()
        ui.awaitScreenshotFrames(name)
        val image = checkNotNull(inst.uiAutomation.takeScreenshot())
        try {
            val folder = File(inst.targetContext.cacheDir, "comparison-screenshots").apply { mkdirs() }
            File(folder, "$name.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
    }

    private fun common() {
        // Snapshot before changing demo choices, so later CI captures use their original preferences.
        val current = originalUi
        node("settings-open").performClick()
        node("settings-appearance").assertIsDisplayed()
        capture("home")
        open("settings-scanner")
        node("settings-method").assertIsDisplayed()
        capture("scan")
        open("settings-method")
        node("choice-CAMERA").performScrollTo().assertIsDisplayed()
        capture("radio-dialog")
        node("choice-${current.scanner}").performScrollTo().performClick()
        open("settings-dpi")
        node("choice-dpi-300").assertExists()
        capture("list-menu")
        node("choice-dpi-${current.pdfDpi}").performClick()
        open("settings-mlkit-mode")
        node("mlkit-mode-BASE").assertIsDisplayed()
        capture("radio-page")
        node("mlkit-mode-FULL").performScrollTo().assertIsDisplayed()
        capture("radio-page-end")
        back()
        back()
        open("settings-local-ai")
        node("settings-paper-mode").assertIsDisplayed()
        capture("handwriting")
        open("settings-paper-mode")
        node("settings-paper-COLOR_ENHANCEMENT").performScrollTo().assertIsDisplayed()
        capture("long-menu")
        node("settings-paper-NONE").performScrollTo().assertIsDisplayed()
        inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("settings-paper-NONE").fetchSemanticsNodes().isEmpty() }
        node("settings-cleanup").performScrollTo().assertIsDisplayed()
        capture("groups")
        back()
        open("settings-engine")
        node("settings-models").assertIsDisplayed()
        capture("engine")
        node("ai-reuse-switch").performScrollTo().assertIsDisplayed()
        capture("engine-switch")
        open("settings-diagnostics")
        ui.waitUntil(20_000) {
            ui.onAllNodes(hasTestTag("ai-release-session") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        node("ai-release-session").performScrollTo().assertIsDisplayed()
        capture("diagnostics")
        back()
        back()
    }

    private fun capturePages() {
        if (!captureEnabled) return
        val data = runBlocking { ScanData.get(inst.targetContext) }
        val original = data.aiPreferences.current
        val installed = runBlocking { data.models.listModels().firstOrNull() }
        val model = installed ?: runBlocking {
            data.models.importModel("strnet2-256.onnx") {
                inst.context.assets.open("generated/strnet2-256.onnx")
            }
        }
        try {
            common()
            open("settings-appearance")
            capture("appearance")
            node("frost-reset").performScrollTo().assertIsDisplayed()
            capture("frost")
            open("settings-color")
            node("choice-DYNAMIC").performScrollTo().performClick()
            node("settings-canvas").performScrollTo().assertIsDisplayed()
            capture("dynamic")
            open("settings-color")
            node("choice-CUSTOM").performScrollTo().performClick()
            node("theme-seed").performScrollTo().assertIsDisplayed()
            capture("custom")
            open("settings-color")
            node("choice-BRAND").performScrollTo().performClick()
            back()
            open("settings-language")
            node("settings-language-en").assertExists()
            capture("language")
            inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            ui.waitUntil(10_000) { ui.onAllNodesWithTag("settings-language-en").fetchSemanticsNodes().isEmpty() }

            // Use the existing resolver to show dependent thresholds and expansion controls.
            data.aiPreferences.updatePreset(QualityPreset.BALANCED) {
                it.copy(composition = QualityPresetResolver.withMode(it.composition, AiOutputMode.HYBRID))
            }
            open("settings-local-ai")
            for (page in listOf("enhance", "gaussian", "edges", "ink", "recognition", "cleanup")) {
                open("settings-$page")
                node("settings-$page-reset").assertExists()
                capture(page)
                node("settings-$page-reset").performScrollTo().assertIsDisplayed()
                capture("$page-end")
                if (page == "cleanup") {
                    // Exercise both the single switch and a conditional group with numeric fields.
                    val before = data.aiPreferences.current.effectiveQuality.composition.noiseCleanup.enabled
                    open("quality-noise-enabled")
                    if (before) node("quality-noise-enabled").assertIsOff()
                    else node("quality-noise-area").performScrollTo().assertIsDisplayed()
                    capture("cleanup-toggled")
                    node("quality-noise-enabled").performScrollTo().assertIsDisplayed()
                    capture("cleanup-switch")
                    open("quality-noise-enabled")
                }
                back()
            }
            back()
            open("settings-engine")
            open("settings-backend")
            node("choice-backend-CPU").assertExists()
            capture("backend")
            back()
            open("settings-models")
            node("model-card-${model.id}").assertExists()
            capture("models")
            node("model-detail-${model.id}").performScrollTo().assertIsDisplayed().performClick()
            node("model-detail-delete").assertExists()
            capture("model-detail")
            back()
            back()
            back()
            open("settings-about")
            capture("about")
        } finally {
            data.aiPreferences.update { original }
            if (installed == null) runBlocking { data.models.deleteModel(model.id) }
        }
    }

    @Test fun aboutLinksRemainReachable() {
        node("settings-open").performClick()
        open("settings-about")
        node("about-logo").assertWidthIsEqualTo(144.dp).assertHeightIsEqualTo(144.dp)
        ui.onAllNodesWithText("KitsuneScan").assertCountEquals(1)
        node("about-project").performScrollTo().assertIsDisplayed().assertHasClickAction()
        open("about-licenses")
        ui.waitUntil(20_000) { ui.onAllNodesWithText("Material Icons (Google)").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Material Icons (Google)").assertIsDisplayed()
        back()
        node("about-licenses").performScrollTo().assertIsDisplayed()
    }

    @Test fun allSettingsPages() = capturePages()

    @Test fun largeTextAndRotation() = capturePages()
}
