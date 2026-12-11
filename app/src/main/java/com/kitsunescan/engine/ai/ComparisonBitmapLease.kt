package com.kitsunescan.engine.ai

import android.graphics.Bitmap
import com.kitsunescan.core.imaging.PreviewLifetime

/** Owner retirement and UI disposal are separate: never recycle a still-displayed image. */
class ComparisonBitmapLease internal constructor(val bitmap: Bitmap) {
    private val lifetime = PreviewLifetime { if (!bitmap.isRecycled) bitmap.recycle() }

    fun acquire(): Boolean = !bitmap.isRecycled && lifetime.acquire()

    fun release() = lifetime.release()

    internal fun retire() = lifetime.retire()
}
