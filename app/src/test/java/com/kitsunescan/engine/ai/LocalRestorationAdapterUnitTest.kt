package com.kitsunescan.engine.ai

import com.kitsunescan.restoration.Backend
import com.kitsunescan.restoration.BackendSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class LocalRestorationAdapterUnitTest {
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
