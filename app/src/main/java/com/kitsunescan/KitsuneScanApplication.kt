package com.kitsunescan

import android.app.Activity
import com.kitsunescan.engine.ai.BatchTrace
import android.app.Application
import android.content.ComponentCallbacks2
import android.os.Bundle
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.ai.EngineLifecycleEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Application-wide lifecycle coordinator forwarding background-idle and memory-pressure signals
 * to the local AI restoration engine without interrupting active single-page or batch inference.
 * Signals received while inference or a batch is active are deferred and flushed as soon as the
 * engine becomes idle (unless superseded by returning to the foreground for BACKGROUND_IDLE).
 */
class KitsuneScanApplication : Application() {
    companion object {
        @Volatile
        var isInBackground: Boolean = false
            private set
    }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val startedActivities = AtomicInteger(0)

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                startedActivities.incrementAndGet()
                val returning = isInBackground
                isInBackground = false
                if (returning) BatchTrace.active?.record("resume")
                ScanData.peek()?.localEngine?.clearPendingBackgroundIdle()
            }

            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) {
                val remaining = startedActivities.decrementAndGet().coerceAtLeast(0)
                if (remaining == 0 && !activity.isChangingConfigurations) {
                    isInBackground = true
                    BatchTrace.active?.record("home")
                    dispatchEngineLifecycle(EngineLifecycleEvent.BACKGROUND_IDLE)
                }
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ->
                dispatchEngineLifecycle(EngineLifecycleEvent.MEMORY_PRESSURE)
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ->
                dispatchEngineLifecycle(EngineLifecycleEvent.BACKGROUND_IDLE)
        }
    }

    private fun dispatchEngineLifecycle(event: EngineLifecycleEvent) {
        val data = ScanData.peek() ?: return
        if (data.localEngine.scheduleLifecycle(event)) {
            appScope.launch {
                runCatching { data.localEngine.flushPendingLifecycle() }
            }
        }
    }
}
