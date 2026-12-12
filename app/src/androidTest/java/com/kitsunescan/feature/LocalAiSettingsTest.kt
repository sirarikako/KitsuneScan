package com.kitsunescan.feature

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.MainActivity
import com.kitsunescan.core.data.LocalAiPreferences
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.ai.LocalBackendChoice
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
        ui.onNodeWithTag("paper-edges").assertIsOff().assertIsNotEnabled()
        scrollClick("paper-shadow")
        ui.onNodeWithTag("paper-edges").assertIsOn()
        scrollClick("paper-edges")
        val settings = checkNotNull(LocalAiPreferences(context).current.preprocessing)
        assertFalse(settings.edgesEnabled)
        assertFalse(settings.edges.removeBorder)
        assertTrue(settings.edges.compensateShadow)
        scrollClick("settings-edges-reset")
        assertTrue(checkNotNull(LocalAiPreferences(context).current.preprocessing).edges.removeBorder)
        ui.onNodeWithTag("paper-edges").assertIsOff()
    }

    @Test
    fun localAiSettingsPersistsBackendAndAdvancedOptions() {
        click("settings-open")
        scrollClick("settings-local-ai")
        ui.waitUntil(20_000) { ui.onAllNodesWithTag("choice-backend-NPU").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("choice-backend-NPU").performScrollTo().assertIsNotEnabled()
        assertEquals(LocalBackendChoice.AUTO, LocalAiPreferences(context).current.backend)

        scrollClick("choice-backend-CPU")
        ui.onNodeWithTag("choice-backend-CPU").assertIsSelected()
        assertEquals(LocalBackendChoice.CPU, LocalAiPreferences(context).current.backend)

        scrollClick("local-ai-advanced-toggle")
        scrollClick("ai-threads-2")
        assertEquals(2, LocalAiPreferences(context).current.threads)

        ui.activityRule.scenario.recreate()
        ui.waitUntil(15_000) { ui.onAllNodesWithTag("choice-backend-CPU").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("choice-backend-CPU").assertIsSelected()
        assertEquals(LocalBackendChoice.CPU, LocalAiPreferences(context).current.backend)
        assertEquals(2, LocalAiPreferences(context).current.threads)

        scrollClick("ai-reset-defaults")
        assertEquals(LocalBackendChoice.AUTO, LocalAiPreferences(context).current.backend)
        assertEquals(4, LocalAiPreferences(context).current.threads)
    }

    @Test
    fun presetSettingsEditIndependentlySurviveRecreationAndReset() {
        click("settings-open")
        scrollClick("settings-local-ai")
        scrollClick("local-ai-quality-presets")
        ui.onNodeWithTag("quality-balanced-only").assertExists()
        ui.onNodeWithTag("quality-settings-preset-BALANCED").assertIsSelected()
        ui.onNodeWithTag("quality-settings-preset-PRESERVE_CONTENT").assertExists()
        scrollClick("quality-settings-preset-REMOVE_HANDWRITING")
        scrollClick("quality-mirror")
        scrollClick("quality-scale-X2_5")
        assertEquals(com.kitsunescan.engine.ai.QualityPreset.BALANCED, LocalAiPreferences(context).current.preset)
        val changed = LocalAiPreferences(context).presets.value
        assertEquals(com.kitsunescan.engine.ai.QualityScaleMode.X2_5,
            changed.getValue(com.kitsunescan.engine.ai.QualityPreset.REMOVE_HANDWRITING).scaleMode)
        assertEquals(com.kitsunescan.restoration.MirrorEnhancement.HORIZONTAL_FLIP,
            changed.getValue(com.kitsunescan.engine.ai.QualityPreset.REMOVE_HANDWRITING).mirror)
        assertEquals(com.kitsunescan.engine.ai.QualityPresetConfig.factory(com.kitsunescan.engine.ai.QualityPreset.BALANCED),
            changed.getValue(com.kitsunescan.engine.ai.QualityPreset.BALANCED))
        ui.activityRule.scenario.recreate()
        ui.waitUntil(15_000) { ui.onAllNodesWithTag("quality-settings-preset-REMOVE_HANDWRITING").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("quality-settings-preset-REMOVE_HANDWRITING").assertIsSelected()
        scrollClick("quality-reset-preset")
        click("quality-reset-confirm")
        assertEquals(com.kitsunescan.engine.ai.QualityPresetConfig.factory(com.kitsunescan.engine.ai.QualityPreset.REMOVE_HANDWRITING),
            LocalAiPreferences(context).presets.value.getValue(com.kitsunescan.engine.ai.QualityPreset.REMOVE_HANDWRITING))
    }

    @Test
    fun modelManagementShowsEmptyStateInstalledModelsDetailsSwitchDefaultAndDelete() {
        click("settings-open")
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
