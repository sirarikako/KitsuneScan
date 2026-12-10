package com.kitsunescan.engine.ai

import com.kitsunescan.restoration.*
import org.junit.Assert.*
import org.junit.Test

class QualityPresetResolverTest {
    @Test fun factoryModesMatchContract() {
        val preserve = QualityPresetConfig.factory(QualityPreset.PRESERVE_CONTENT)
        val balanced = QualityPresetConfig.factory(QualityPreset.BALANCED)
        val remove = QualityPresetConfig.factory(QualityPreset.REMOVE_HANDWRITING)
        for (config in listOf(preserve, balanced, remove)) {
            assertEquals(101, config.window)
            assertEquals(10, config.offset)
            assertEquals(QualityScaleMode.AUTO, config.scaleMode)
            assertEquals(ScaleInterpolation.BICUBIC, config.interpolation)
            assertEquals(ScaleWindowOverride.AUTO, config.scaleWindowOverride)
            assertEquals(MirrorEnhancement.NONE, config.mirror)
            assertEquals(0.5f, config.composition.handwritingThreshold, 0f)
            assertEquals(NoiseCleanupOptions(), config.composition.noiseCleanup)
        }
        assertEquals(QualityComposition(mode = AiOutputMode.MASKED), preserve.composition)
        assertEquals(QualityComposition(mode = AiOutputMode.HYBRID, hardEraseThreshold = 0.90f,
            expansionMode = AiMaskExpansionMode.HYSTERESIS_CONNECTED,
            connectedSeedThreshold = 0.85f, connectedCandidateThreshold = 0.25f, connectedMaxDistance = 2,
            residualCleanup = ResidualCleanupOptions(true, 0.25f, 2, 100, 0.50f)), balanced.composition)
        assertEquals(QualityComposition(mode = AiOutputMode.HYBRID, hardEraseThreshold = 0.75f,
            expansionMode = AiMaskExpansionMode.HYSTERESIS_CONNECTED, expansionTarget = AiMaskExpansionTarget.BOTH,
            residualCleanup = ResidualCleanupOptions(true, 0.15f, 4, 400, 0.35f)), remove.composition)
    }

    @Test fun binarizationSelectionIsForwardedToProductionOptions() {
        val config = QualityPresetConfig.factory(QualityPreset.BALANCED)
        assertTrue(QualityPresetResolver.resolve(config, 800, 1000).options.binarizationEnabled)
        assertFalse(QualityPresetResolver.resolve(config, 800, 1000, binarizationEnabled = false).options.binarizationEnabled)
        assertFalse(LocalRestorationParameters(binarizationEnabled = false)
            .withPreset(QualityPreset.BALANCED, config).resolveQuality(800, 1000).options.binarizationEnabled)
    }

    @Test fun automaticScaleAndExplicitLimitsUseEngineGridRounding() {
        assertEquals(2.5, RestorationScalePlanner.plan(800, 960, QualityScaleMode.AUTO).scale, 0.0)
        assertEquals(2.0, RestorationScalePlanner.plan(1200, 1000, QualityScaleMode.AUTO).scale, 0.0)
        assertEquals(1.5, RestorationScalePlanner.plan(1600, 1200, QualityScaleMode.AUTO).scale, 0.0)
        assertEquals(1.0, RestorationScalePlanner.plan(2200, 1700, QualityScaleMode.AUTO).scale, 0.0)
        assertEquals(12_000_000L, RestorationScalePlanner.plan(3000, 4000, QualityScaleMode.AUTO).pixels)
        assertEquals(0L, RestorationScalePlanner.plan(999, 1001, QualityScaleMode.X1_5).pixels -
            1502L * 1499L)
        assertThrows(InferencePixelLimitException::class.java) {
            RestorationScalePlanner.plan(3000, 4000, QualityScaleMode.X1_5)
        }
        assertThrows(InferencePixelLimitException::class.java) {
            RestorationScalePlanner.plan(4000, 4000, QualityScaleMode.AUTO)
        }
    }

    @Test fun spatialConversionAndWindowRules() {
        val config = QualityPresetConfig.factory(QualityPreset.REMOVE_HANDWRITING).copy(scaleMode = QualityScaleMode.X2_5)
        val result = QualityPresetResolver.resolve(config, 801, 1001)
        assertEquals(10, result.options.composition.residualCleanup.maxNeighborDistance)
        assertEquals(10, result.options.composition.connectedMaxDistance)
        val expectedArea = kotlin.math.round(400.0 * result.scale.width / 801 * result.scale.height / 1001).toInt()
        assertEquals(expectedArea, result.options.composition.residualCleanup.maxComponentArea)
        assertTrue(result.profile.scaleWindow)
        assertFalse(QualityPresetResolver.resolve(config.copy(scaleWindowOverride = ScaleWindowOverride.OFF), 801, 1001).profile.scaleWindow)
        assertFalse(QualityPresetResolver.resolve(config.copy(scaleMode = QualityScaleMode.X1), 801, 1001).profile.scaleWindow)
        assertTrue(QualityPresetResolver.resolve(config.copy(scaleMode = QualityScaleMode.X1, scaleWindowOverride = ScaleWindowOverride.ON), 801, 1001).profile.scaleWindow)
        val c = config.composition.copy(dilationRadius = 8, connectedMaxDistance = 12,
            residualCleanup = ResidualCleanupOptions(maxNeighborDistance = 12, maxComponentArea = 5000),
            noiseCleanup = NoiseCleanupOptions(maxNoiseArea = 200, maxNeighborDistance = 12))
        val capped = QualityPresetResolver.resolve(config.copy(composition = c), 801, 1001).options.composition
        assertEquals(8, capped.dilationRadius)
        assertEquals(12, capped.connectedMaxDistance)
        assertEquals(12, capped.residualCleanup.maxNeighborDistance)
        assertEquals(5000, capped.residualCleanup.maxComponentArea)
        assertEquals(200, capped.noiseCleanup.maxNoiseArea)
        assertEquals(12, capped.noiseCleanup.maxNeighborDistance)
    }

    @Test fun thresholdCouplingAndSerialization() {
        val c = QualityPresetConfig.factory(QualityPreset.BALANCED).composition
        assertEquals(0.99f, QualityPresetResolver.withHandwritingThreshold(c, 0.99f).hardEraseThreshold, 0f)
        assertEquals(0.1f, QualityPresetResolver.withHardEraseThreshold(c, 0.1f).handwritingThreshold, 0f)
        assertEquals(0.99f, QualityPresetResolver.withCandidate(c, 0.99f).connectedSeedThreshold, 0f)
        assertEquals(0.05f, QualityPresetResolver.withSeed(c, 0.05f).connectedCandidateThreshold, 0f)
        assertEquals(0.9f, QualityPresetResolver.withMode(
            QualityComposition(mode = AiOutputMode.MASKED, handwritingThreshold = 0.9f), AiOutputMode.HYBRID).hardEraseThreshold, 0f)
        for (preset in QualityPreset.entries) {
            val config = QualityPresetConfig.factory(preset).copy(window = 51, offset = 7,
                scaleMode = QualityScaleMode.X2_5, interpolation = ScaleInterpolation.LANCZOS4,
                mirror = MirrorEnhancement.HORIZONTAL_FLIP)
            val params = LocalRestorationParameters(backend = LocalBackendChoice.CPU, threads = 2).withPreset(preset, config)
            assertEquals(params, LocalRestorationParameters.parse(params.toRestorationConfig()))
        }
        val old = LocalRestorationParameters.parse(RestorationConfig("CPU", "{\"window\":51,\"offset\":8}"))
        assertNull(old.preset)
        val resolved = old.resolveQuality(800, 1000)
        assertEquals(1.0, resolved.profile.scale, 0.0)
        assertEquals(51, resolved.profile.window)
        assertEquals(AiOutputMode.FULL, resolved.options.composition.mode)
        assertEquals(MirrorEnhancement.NONE, resolved.options.mirror)
        assertThrows(IllegalArgumentException::class.java) { QualityConfigCodec.parse("{\"window\":101,}") }
    }
}
