package com.kitsunescan.feature

import android.view.inspector.WindowInspector
import androidx.compose.ui.test.junit4.ComposeTestRule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Compose can expose semantics before UiAutomation sees the sheet or popup surface. */
internal fun ComposeTestRule.awaitScreenshotFrames(name: String) {
    val committed = runOnIdle {
        val roots = WindowInspector.getGlobalWindowViews().filter { it.isShown && it.isHardwareAccelerated }
        check(roots.isNotEmpty())
        CountDownLatch(roots.size).also { latch ->
            for (root in roots) {
                root.viewTreeObserver.registerFrameCommitCallback { latch.countDown() }
                root.invalidate()
            }
        }
    }
    check(committed.await(5, TimeUnit.SECONDS)) { "No committed frame for $name" }
}
