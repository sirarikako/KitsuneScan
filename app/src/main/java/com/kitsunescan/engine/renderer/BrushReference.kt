package com.kitsunescan.engine.renderer

import android.graphics.Bitmap
import android.graphics.Color
import com.kitsunescan.core.data.RestorationRow
import com.kitsunescan.restoration.BinaryReference

/** A white-only legacy binary result lacks restore samples. Never replace a declared asset with L1. */
internal enum class ReferenceSource { KBR1, RGB, L1, MISSING_BINARY }

internal val RestorationRow.referenceSource: ReferenceSource
    get() = when {
        binaryReferenceAssetId != null -> ReferenceSource.KBR1
        rgbReferenceAssetId != null -> ReferenceSource.RGB
        whiteBackground != null -> ReferenceSource.MISSING_BINARY
        else -> ReferenceSource.L1
    }

internal val RestorationRow.rgbErase get() = referenceSource == ReferenceSource.L1 || referenceSource == ReferenceSource.RGB

internal sealed interface BrushReference {
    fun sample(x: Int, y: Int, width: Int, height: Int): Int

    class Packed(val data: BinaryReference) : BrushReference {
        override fun sample(x: Int, y: Int, width: Int, height: Int): Int {
            val rx = (((2L * x + 1) * data.width) / (2L * width)).toInt()
            val ry = (((2L * y + 1) * data.height) / (2L * height)).toInt()
            return nativePixel(rx, ry)
        }

        fun nativePixel(x: Int, y: Int) = if (data.isBlack(x, y)) Color.BLACK else Color.WHITE
    }

    /** Borrowed L1 or decoded PNG on the exact render grid. */
    class Raster(val bitmap: Bitmap) : BrushReference {
        override fun sample(x: Int, y: Int, width: Int, height: Int): Int = bitmap.getPixel(x, y)
    }
}
