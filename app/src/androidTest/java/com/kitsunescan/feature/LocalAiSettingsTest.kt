package com.kitsunescan.feature

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.core.data.LocalAiPreferences
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.ai.*
import com.kitsunescan.restoration.AiOutputMode
import com.kitsunescan.restoration.MirrorEnhancement
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalAiSettingsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext

    @After
    fun cleanup() = runBlocking {
        val data = ScanData.get(context)
        data.aiPreferences.resetDefaults()
        for (model in data.models.listModels()) {
            data.models.deleteModel(model.id)
        }
    }

    private fun click(tag: String) {
        ui.waitUntil(20_000) { ui.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag(tag).performClick()
    }

    private fun scrollClick(tag: String) {
        ui.waitUntil(20_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag(tag).performScrollTo().performClick()
    }

    @Test
    fun edgeMasterFollowsBothOperationsAndPreservesDetails() {
        runBlocking { ScanData.get(context) }.aiPreferences.resetDefaults()
        click("settings-open")
        scrollClick("settings-local-ai")
        scrollClick("settings-edges")
        scrollClick("paper-remove")
        scrollClick("paper-shadow")
        click("settings-back")
        ui.onNodeWithTag("paper-edges").assertIsOff().assertIsNotEnabled()
        scrollClick("settings-edges")
        scrollClick("paper-shadow")
        click("settings-back")
        ui.onNodeWithTag("paper-edges").assertIsOn()
        scrollClick("paper-edges")
        val settings = checkNotNull(LocalAiPreferences(context).current.preprocessing)
        assertFalse(settings.edgesEnabled)
        assertFalse(settings.edges.removeBorder)
        assertTrue(settings.edges.compensateShadow)
        scrollClick("settings-edges")
        scrollClick("settings-edges-reset")
        click("settings-edges-reset-confirm")
        click("settings-back")
        assertTrue(checkNotNull(LocalAiPreferences(context).current.preprocessing).edges.removeBorder)
        ui.onNodeWithTag("paper-edges").assertIsOff()
    }

    @Test
    fun localAiSettingsPersistsBackendAndAdvancedOptions() {
        runBlocking { ScanData.get(context) }.aiPreferences.resetDefaults()
        click("settings-open")
        scrollClick("settings-engine")
        scrollClick("settings-backend")
        ui.waitUntil(20_000) { ui.onAllNodesWithTag("choice-backend-NPU").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("choice-backend-NPU").performScrollTo().assertIsNotEnabled()
        assertEquals(LocalBackendChoice.AUTO, LocalAiPreferences(context).current.backend)

        scrollClick("choice-backend-CPU")
        ui.onNodeWithTag("choice-backend-CPU").assertIsSelected()
        assertEquals(LocalBackendChoice.CPU, LocalAiPreferences(context).current.backend)

        click("settings-back")
        scrollClick("ai-threads")
        click("ai-threads-2")
        scrollClick("ai-reuse-switch")
        scrollClick("ai-strict-switch")
        assertFalse(LocalAiPreferences(context).current.reuseSession)
        assertTrue(LocalAiPreferences(context).current.strict)
        scrollClick("settings-backend")
        assertEquals(2, LocalAiPreferences(context).current.threads)

        ui.activityRule.scenario.recreate()
        ui.waitUntil(15_000) { ui.onAllNodesWithTag("choice-backend-CPU").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("choice-backend-CPU").assertIsSelected()
        assertEquals(LocalBackendChoice.CPU, LocalAiPreferences(context).current.backend)
        assertEquals(2, LocalAiPreferences(context).current.threads)

        click("settings-back")
        scrollClick("ai-reset-defaults")
        click("ai-reset-defaults-cancel")
        assertEquals(2, LocalAiPreferences(context).current.threads)
        scrollClick("ai-reset-defaults")
        click("ai-reset-defaults-confirm")
        assertTrue(LocalAiPreferences(context).current.reuseSession)
        assertFalse(LocalAiPreferences(context).current.strict)
        assertEquals(LocalBackendChoice.AUTO, LocalAiPreferences(context).current.backend)
        assertEquals(4, LocalAiPreferences(context).current.threads)
    }

    @Test
    fun activeParametersAndConditionsSurviveNavigationAndScopedReset() {
        val prefs = runBlocking { ScanData.get(context) }.aiPreferences
        prefs.resetDefaults()
        click("settings-open")
        scrollClick("settings-local-ai")
        ui.onNodeWithTag("settings-engine").assertDoesNotExist()
        scrollClick("settings-recognition")
        ui.onNodeWithTag("quality-settings-preset-BALANCED").assertDoesNotExist()
        ui.onNodeWithTag("quality-settings-preset-REMOVE_HANDWRITING").assertDoesNotExist()
        scrollClick("quality-mirror")
        scrollClick("quality-scale")
        click("quality-scale-X2_5")
        scrollClick("quality-output-mode")
        click("quality-output-mode-HYBRID")
        ui.onNodeWithTag("quality-hard-threshold").assertExists()
        click("settings-back")
        scrollClick("settings-cleanup")
        scrollClick("quality-expansion-mode")
        click("quality-expansion-mode-HYSTERESIS_CONNECTED")
        ui.onNodeWithTag("quality-seed").assertExists()
        scrollClick("quality-noise-enabled")
        ui.onNodeWithTag("quality-noise-area").assertExists()
        ui.activityRule.scenario.recreate()
        scrollClick("settings-cleanup-reset")
        click("settings-cleanup-reset-confirm")
        val changed = LocalAiPreferences(context).current.effectiveQuality
        assertEquals(QualityScaleMode.X2_5, changed.scaleMode)
        assertEquals(MirrorEnhancement.NONE, changed.mirror)
        assertEquals(AiOutputMode.HYBRID, changed.composition.mode)
        assertFalse(changed.composition.noiseCleanup.enabled)
        assertEquals(QualityPresetConfig.factory(QualityPreset.BALANCED).composition.expansionMode,
            changed.composition.expansionMode)
        click("settings-back")
        scrollClick("settings-recognition")
        scrollClick("settings-recognition-reset")
        click("settings-recognition-reset-confirm")
        assertEquals(QualityPresetConfig.factory(QualityPreset.BALANCED),
            LocalAiPreferences(context).current.effectiveQuality)
    }

    @Test
    fun sessionReleaseIsRejectedWhileBatchOwnsTheEngine() = runBlocking {
        val engine = ScanData.get(context).localEngine
        engine.beginBatch()
        try {
            assertFalse(engine.releaseSettingsSession())
        } finally {
            engine.endBatch()
        }
    }

    @Test
    fun modelManagementShowsEmptyStateInstalledModelsDetailsSwitchDefaultAndDelete() {
        click("settings-open")
        scrollClick("settings-engine")
        scrollClick("settings-models")
        ui.waitUntil(20_000) { ui.onAllNodesWithTag("models-empty").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("models-import-button").assertExists()

        val (first, second) = runBlocking {
            val data = ScanData.get(context)
            val m1 = data.models.importModel("strnet2-256.onnx") {
                inst.context.assets.open("generated/strnet2-256.onnx")
            }
            val m2 = data.models.importModel("strnet2-512.onnx") {
                inst.context.assets.open("generated/strnet2-512.onnx")
            }
            m1 to m2
        }

        ui.waitUntil(15_000) {
            ui.onAllNodesWithTag("model-card-${first.id}").fetchSemanticsNodes().isNotEmpty() &&
                ui.onAllNodesWithTag("model-card-${second.id}").fetchSemanticsNodes().isNotEmpty()
        }

        // Open S20 details for non-default second model, set it as default, then delete it.
        scrollClick("model-detail-${second.id}")
        scrollClick("model-detail-set-default")
        ui.waitUntil(10_000) {
            runBlocking { ScanData.get(context).models.defaultModel()?.id == second.id }
        }
        assertTrue(runBlocking { ScanData.get(context).models.defaultModel()?.id == second.id })

        scrollClick("model-detail-delete")
        click("model-detail-delete-confirm")
        ui.waitUntil(10_000) {
            ui.onAllNodesWithTag("model-card-${first.id}").fetchSemanticsNodes().isNotEmpty() &&
                ui.onAllNodesWithTag("model-card-${second.id}").fetchSemanticsNodes().isEmpty()
        }
        assertFalse(runBlocking { ScanData.get(context).models.listModels().any { it.id == second.id } })
        assertEquals(first.id, runBlocking { ScanData.get(context).models.defaultModel()?.id })
    }
}
