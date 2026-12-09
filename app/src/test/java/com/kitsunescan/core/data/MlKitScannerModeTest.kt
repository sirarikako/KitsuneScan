package com.kitsunescan.core.data

import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.kitsunescan.core.designsystem.MlKitScannerMode
import com.kitsunescan.core.designsystem.UiSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class MlKitScannerModeTest {
    @Test fun defaultAndInvalidValuesUseFull() {
        assertEquals(MlKitScannerMode.FULL, UiSettings().mlKitScannerMode)
        listOf(null, "", "unknown", 1, true).forEach {
            assertEquals(MlKitScannerMode.FULL, MlKitScannerMode.fromStored(it))
        }
    }

    @Test fun persistedNamesAndSdkConstants() {
        MlKitScannerMode.entries.forEach {
            assertEquals(it, MlKitScannerMode.fromStored(it.name))
        }
        assertEquals(GmsDocumentScannerOptions.SCANNER_MODE_BASE, MlKitScannerMode.BASE.sdkMode)
        assertEquals(GmsDocumentScannerOptions.SCANNER_MODE_BASE_WITH_FILTER, MlKitScannerMode.BASE_WITH_FILTER.sdkMode)
        assertEquals(GmsDocumentScannerOptions.SCANNER_MODE_FULL, MlKitScannerMode.FULL.sdkMode)
    }
}
