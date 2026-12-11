package com.kitsunescan.feature.importing

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import com.kitsunescan.MainActivity
import com.kitsunescan.core.designsystem.UiPreferences
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch

/**
 * Keeps the sender's URI grant alive while staging and brings the existing launcher
 * task forward without clearing activities or replacing its current editor session.
 */
class ExternalShareActivity : ComponentActivity() {
    private val receipt by viewModels<Receipt>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            receive(intent)
        } else {
            receipt.pending.toList().forEach(::awaitStaging)
            finishIfStaged()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent) {
        val staged = ExternalImportQueue.get(application)
            .receive(intent, UiPreferences(this).settings.pdfDpi)
        bringDocumentsForward()
        if (staged != null) {
            receipt.pending.add(staged)
            awaitStaging(staged)
        } else {
            finishIfStaged()
        }
    }

    private fun bringDocumentsForward() {
        val component = ComponentName(this, MainActivity::class.java)
        val existing = getSystemService(ActivityManager::class.java)?.appTasks.orEmpty()
            .firstOrNull { it.taskInfo?.baseActivity == component }
        val broughtForward = existing != null && runCatching { existing.moveToFront() }.isSuccess
        if (!broughtForward) {
            startActivity(Intent.makeMainActivity(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun awaitStaging(staged: Deferred<Unit>) {
        lifecycleScope.launch {
            staged.await()
            receipt.pending.remove(staged)
            finishIfStaged()
        }
    }

    private fun finishIfStaged() {
        if (receipt.pending.isEmpty()) finish()
    }

    class Receipt : ViewModel() {
        internal val pending = mutableSetOf<Deferred<Unit>>()
    }
}
