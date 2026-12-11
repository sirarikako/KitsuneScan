package com.kitsunescan

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.core.designsystem.KitsuneScanTheme
import com.kitsunescan.core.designsystem.UiPreferences
import com.kitsunescan.engine.ai.BatchRestorationService
import com.kitsunescan.feature.documents.DocumentScreen
import com.kitsunescan.feature.importing.ExternalDocumentIntent
import com.kitsunescan.feature.importing.ExternalImportQueue

class MainActivity : ComponentActivity() {
    private var pendingBatchJobId by mutableStateOf<String?>(null)
    private val imports by lazy { ExternalImportQueue.get(application) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val preferences = UiPreferences(this)
        pendingBatchJobId = savedInstanceState?.getString("pendingBatchJobId")
        if (savedInstanceState == null) handleIntent(intent) else clearLaunchIntent()
        setContent {
            KitsuneScanTheme(this, preferences) {
                val waiting by imports.waiting.collectAsStateWithLifecycle()
                val notice by imports.notice.collectAsStateWithLifecycle()
                val snack = remember { SnackbarHostState() }
                val waitingText = stringResource(R.string.external_import_waiting)
                val errorText = notice?.let { stringResource(it) }
                LaunchedEffect(waiting > 0, notice) {
                    val error = notice
                    if (errorText != null && error != null) {
                        snack.showSnackbar(errorText, withDismissAction = true, duration = SnackbarDuration.Long)
                        imports.acknowledgeNotice(error)
                    } else if (waiting > 0) {
                        snack.showSnackbar(waitingText, withDismissAction = true, duration = SnackbarDuration.Long)
                    }
                }
                Box(Modifier.fillMaxSize()) {
                    DocumentScreen(
                        activity = this@MainActivity,
                        pendingJobId = pendingBatchJobId,
                        onPendingJobConsumed = { pendingBatchJobId = null }
                    )
                    SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).safeDrawingPadding())
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pendingBatchJobId", pendingBatchJobId)
        super.onSaveInstanceState(outState)
    }

    private fun clearLaunchIntent() = setIntent(Intent(Intent.ACTION_MAIN))

    private fun handleIntent(intent: Intent) {
        if (ExternalDocumentIntent.handles(intent)) {
            imports.receive(intent, UiPreferences(this).settings.pdfDpi)
        } else if (intent.action == null) {
            pendingBatchJobId = runCatching {
                intent.getStringExtra(BatchRestorationService.EXTRA_OPEN_JOB_ID)
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: pendingBatchJobId
        }
        // The OS may restore the original launch Intent. Saved instance state, rather
        // than an untrusted Intent extra, distinguishes restoration from new delivery.
        clearLaunchIntent()
    }
}
