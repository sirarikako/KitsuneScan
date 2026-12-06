package com.kitsunescan

import android.app.Activity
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
 */
class KitsuneScanApplication : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val startedActivities = AtomicInteger(0)

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                startedActivities.incrementAndGet()
            }

            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) {
                val remaining = startedActivities.decrementAndGet().coerceAtLeast(0)
                if (remaining == 0 && !activity.isChangingConfigurations) {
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
        // Never release a session while single-page or background batch restoration is active.
        if (data.localEngine.isProcessing || data.batch.liveProgress.value != null) return
        appScope.launch {
            if (!data.localEngine.isProcessing && data.batch.liveProgress.value == null) {
                runCatching { data.localEngine.onLifecycle(event) }
            }
        }
    }
}
