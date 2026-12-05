package com.kitsunescan

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.kitsunescan.core.designsystem.KitsuneScanTheme
import com.kitsunescan.core.designsystem.UiPreferences
import com.kitsunescan.engine.ai.BatchRestorationService
import com.kitsunescan.feature.documents.DocumentScreen

class MainActivity : ComponentActivity() {
    private var pendingBatchJobId by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIntent(intent)
        val preferences = UiPreferences(this)
        setContent {
            KitsuneScanTheme(this, preferences) {
                DocumentScreen(
                    activity = this,
                    pendingJobId = pendingBatchJobId,
                    onPendingJobConsumed = { pendingBatchJobId = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val jobId = intent?.getStringExtra(BatchRestorationService.EXTRA_OPEN_JOB_ID)
        if (!jobId.isNullOrBlank()) {
            pendingBatchJobId = jobId
        }
    }
}
