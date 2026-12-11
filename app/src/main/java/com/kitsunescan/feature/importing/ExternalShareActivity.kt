package com.kitsunescan.feature.importing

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
            receipt.staged = ExternalImportQueue.get(application)
                .receive(intent, UiPreferences(this).settings.pdfDpi)
            startActivity(Intent.makeMainActivity(ComponentName(this, MainActivity::class.java))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        lifecycleScope.launch {
            receipt.staged?.await()
            finish()
        }
    }

    class Receipt : ViewModel() {
        internal var staged: Deferred<Unit>? = null
    }
}
