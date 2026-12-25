package com.kitsunescan.core.designsystem

import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions

enum class MlKitScannerMode(val sdkMode: Int) {
    BASE(GmsDocumentScannerOptions.SCANNER_MODE_BASE),
    BASE_WITH_FILTER(GmsDocumentScannerOptions.SCANNER_MODE_BASE_WITH_FILTER),
    FULL(GmsDocumentScannerOptions.SCANNER_MODE_FULL);

    companion object {
        internal fun fromStored(value: Any?): MlKitScannerMode =
            entries.firstOrNull { it.name == value } ?: FULL
    }
}

/** Build fresh options at every scan launch (home, append or retry). */
internal fun UiPreferences.createMlKitScannerOptions(singlePage: Boolean = false): GmsDocumentScannerOptions =
    GmsDocumentScannerOptions.Builder()
        .setGalleryImportAllowed(true)
        .apply { if (singlePage) setPageLimit(1) }
        .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
        .setScannerMode(settings.mlKitScannerMode.sdkMode)
        .build()
