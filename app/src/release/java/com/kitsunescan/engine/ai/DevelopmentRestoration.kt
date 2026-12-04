package com.kitsunescan.engine.ai

import android.content.Context
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.data.ScanData

/** No simulator implementation is present in a release build. */
object DevelopmentRestoration {
    val available = false
    fun create(context: Context, data: ScanData, snapshot: RenderSnapshot, fail: Boolean): RestorationEngine =
        error("Mock processing is disabled in release builds")
}
