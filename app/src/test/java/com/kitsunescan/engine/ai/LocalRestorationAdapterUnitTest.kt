package com.kitsunescan.engine.ai

import com.kitsunescan.restoration.*
import com.kitsunescan.restoration.BackendSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class LocalRestorationAdapterUnitTest {
    @Test fun explicitModesOverrideLegacyAndFreezeAllSettings() {
        for (mode in PaperMode.entries) {
            val options = PreprocessingOptions(
                mode, ColorEnhancementOptions(sharpen = false, gamma = 1.87),
                edges = BorderCleanupOptions(removeBorder = false, strength = BorderCleanupStrength.STRONG,
                    boundary = PaperBoundaryOptions(maxSearchPercent = 7.3, cleanupResidual = false)),
                ink = ColorPreeraseOptions(true, InkColors.BLUE, InkDetection.LAB, 74, 3))
            val params = LocalRestorationParameters().withPaper(options)
            val config = params.toRestorationConfig()
            val legacyConflict = config.copy(serializedParameters = config.serializedParameters.replace(
                "\"binarizationEnabled\":" + params.binarizationEnabled,
                "\"binarizationEnabled\":" + !params.binarizationEnabled))
            val restored = LocalRestorationParameters.parse(legacyConflict)
            assertEquals(params, restored)
            assertEquals(options, restored.resolveQuality(100, 200).options.preprocessing)
            assertEquals(mode == PaperMode.GAUSSIAN_BINARY, restored.binarizationEnabled)
        }
        for (binary in listOf(false, true)) {
            val restored = LocalRestorationParameters.parse(RestorationConfig("CPU", "{\"binarizationEnabled\":$binary}"))
            assertEquals(legacyMode(binary), restored.paper.mode)
            assertFalse(restored.paper.cleanEdges)
            assertFalse(restored.paper.ink.enabled)
        }
    }

    @Test
    fun parametersRoundTripAndMapToEngineConfigs() {
        val params = LocalRestorationParameters(
            backend = LocalBackendChoice.AUTO,
            threads = 2,
            strict = true,
            window = 51,
            offset = 8,
            reuseSession = false
        )
        val encoded = params.toRestorationConfig()
        assertEquals("AUTO", encoded.backend)
        assertEquals(params, LocalRestorationParameters.parse(encoded))

        val profile = params.toProcessingProfile()
        assertEquals(1.0, profile.scale, 0.0)
        assertEquals(51, profile.window)
        assertEquals(8, profile.offset)

        val autoRuntime = params.toRuntimeConfig("/native/libs", null)
        assertEquals(BackendSelection.AUTO, autoRuntime.selection)
        assertEquals(Backend.NPU, autoRuntime.backend)
        assertEquals(2, autoRuntime.threads)
        assertTrue(autoRuntime.strict)
        assertFalse(autoRuntime.reuseSession)
        assertEquals("/native/libs", autoRuntime.nativeLibraryDir)

        val cpuRuntime = params.copy(backend = LocalBackendChoice.CPU).toRuntimeConfig("", null)
        assertEquals(BackendSelection.EXPLICIT, cpuRuntime.selection)
        assertEquals(Backend.CPU, cpuRuntime.backend)

        val npuRuntime = params.copy(backend = LocalBackendChoice.NPU).toRuntimeConfig("", null)
        assertEquals(BackendSelection.EXPLICIT, npuRuntime.selection)
        assertEquals(Backend.NPU, npuRuntime.backend)
    }

    @Test
    fun binarizationFlagRoundTripsAndLegacyRequestsRemainEnabled() {
        for (enabled in listOf(true, false)) {
            val parameters = LocalRestorationParameters(binarizationEnabled = enabled)
            val config = parameters.toRestorationConfig()
            assertTrue(config.serializedParameters.contains("\"binarizationEnabled\":" + enabled))
            assertEquals(parameters, LocalRestorationParameters.parse(config))
            assertEquals(enabled, parameters.resolveQuality(800, 1000).options.binarizationEnabled)
        }
        val legacy = LocalRestorationParameters.parse(RestorationConfig("CPU", "{\"window\":51}"))
        assertTrue(legacy.binarizationEnabled)
    }

    @Test
    fun metadataRecordsActualBinarizationNotRequestedFlag() {
        val request = LocalRestorationParameters(backend = LocalBackendChoice.CPU,
            binarizationEnabled = true).toRestorationConfig()
        val execution = com.kitsunescan.restoration.ExecutionMetadata(
            requestedBackend = com.kitsunescan.restoration.BackendRequest.CPU,
            actualBackend = Backend.CPU, actualProviders = emptyMap(), sessionHit = false,
            totalMs = 0, ortRunMs = 0, loadMs = 0, prepMs = 0, inferMs = 0, scaleMs = 0,
            restoreGridMs = 0, tileCount = 1, peakSampledPssMiB = 0, diagnosticSummary = "")
        for (enabled in listOf(true, false)) {
            val cfg = com.kitsunescan.restoration.EffectiveConfig(
                profile = com.kitsunescan.restoration.ProcessingProfile(),
                runtime = com.kitsunescan.restoration.RuntimeConfig(), tile = 256,
                inputWidth = 256, inputHeight = 256, inferenceWidth = 256, inferenceHeight = 256,
                effectiveWindow = 101, binarizationEnabled = enabled)
            val json = LocalRestorationMetadata.formatConfigJson(request, cfg, execution,
                "engine", "candidate", null, "test", false, "model", "1", "a".repeat(64), null)
            val effective = json.substringAfter("\"effectiveConfig\":{").substringBefore(",\"execution\":")
            assertTrue(effective.contains("\"binarizationEnabled\":" + enabled))
        }
    }

    @Test
    fun parseDefaultsEmptyParametersAndRejectsInvalidInput() {
        val defaults = LocalRestorationParameters.parse(RestorationConfig("cpu", "{}"))
        assertEquals(LocalBackendChoice.CPU, defaults.backend)
        assertEquals(4, defaults.threads)
        assertEquals(101, defaults.window)
        assertEquals(10, defaults.offset)
        assertTrue(defaults.reuseSession)

        for (badBackend in listOf("GPU", "MOCK", "", "UNKNOWN")) {
            try {
                LocalRestorationParameters.parse(RestorationConfig(badBackend, "{}"))
                fail("Backend $badBackend must be rejected")
            } catch (_: IllegalArgumentException) {}
        }

        try {
            LocalRestorationParameters(window = 100)
            fail("Even window must be rejected")
        } catch (_: IllegalArgumentException) {}

        try {
            LocalRestorationParameters(offset = 31)
            fail("Out-of-range offset must be rejected")
        } catch (_: IllegalArgumentException) {}

        try {
            LocalRestorationParameters(threads = 0)
            fail("Zero threads must be rejected")
        } catch (_: IllegalArgumentException) {}
    }

    @Test
    fun descriptorBuildsProductionModelPackage() {
        val descriptor = LocalModelDescriptor(
            id = "strnet2",
            version = "1",
            sha256 = "a".repeat(64),
            file = File("dummy.onnx"),
            tile = 256,
            supportsHtp = false
        )
        val pkg = descriptor.toModelPackage()
        assertEquals("strnet2", pkg.id)
        assertEquals(256, pkg.tile)
        assertFalse(pkg.capabilities.supportsHtp)
        assertTrue(pkg.capabilities.supportsScoreOutput)
    }

    @Test
    fun jsonQuotingEscapesControlAndSpecialCharacters() {
        assertEquals("\"a\\\"b\\\\c\\nd\\te\"", LocalRestorationMetadata.quote("a\"b\\c\nd\te"))
    }
}
