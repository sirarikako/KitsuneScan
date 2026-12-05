package com.kitsunescan.core.data

import com.kitsunescan.feature.settings.formatBytes
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelRepositoryUnitTest {
    @Test
    fun sanitizeDisplayNameStripsPathsAndOnnxExtension() {
        assertEquals("strnet2-512", ModelRepository.sanitizeDisplayName("strnet2-512.onnx"))
        assertEquals("STRnet2", ModelRepository.sanitizeDisplayName("/storage/emulated/0/Download/STRnet2.ONNX"))
        assertEquals("STRnet2", ModelRepository.sanitizeDisplayName("   .onnx  "))
        assertEquals("STRnet2", ModelRepository.sanitizeDisplayName(""))
        assertEquals(80, ModelRepository.sanitizeDisplayName("x".repeat(120) + ".onnx").length)
    }

    @Test
    fun formatBytesProducesHumanReadableUnits() {
        assertEquals("512 B", formatBytes(512))
        assertEquals("2.0 KiB", formatBytes(2048))
        assertEquals("1.50 MiB", formatBytes(1572864))
    }
}
