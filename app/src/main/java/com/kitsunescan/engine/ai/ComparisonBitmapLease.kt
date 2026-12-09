package com.kitsunescan.engine.ai

import android.graphics.Bitmap

/** Owner retirement and UI disposal are separate: never recycle a still-displayed image. */
class ComparisonBitmapLease internal constructor(val bitmap: Bitmap) {
    private var retired = false
    private var readers = 0

    @Synchronized
    fun acquire(): Boolean {
        if (retired || bitmap.isRecycled) return false
        readers++
        return true
    }

    @Synchronized
    fun release() {
        check(readers > 0)
        readers--
        releaseIfUnused()
    }

    @Synchronized
    internal fun retire() {
        retired = true
        releaseIfUnused()
    }

    private fun releaseIfUnused() {
        if (retired && readers == 0 && !bitmap.isRecycled) bitmap.recycle()
    }
}
