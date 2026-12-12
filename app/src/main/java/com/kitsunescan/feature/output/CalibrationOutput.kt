package com.kitsunescan.feature.output

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.stringResource
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.output.LayoutRules
import com.kitsunescan.engine.output.NativePdfExporter
import kotlinx.coroutines.*
import java.io.File

/** The calibration page needs no document, selected pages or editor session. */
@Composable
internal fun CalibrationOutput(activity: Activity, data: ScanData, close: () -> Unit) {
    val prefs = data.outputPreferences
    val initial = remember(prefs) {
        prefs.presets().firstOrNull { it.name == prefs.defaultPreset() }?.rules ?: LayoutRules()
    }
    val exporter = remember(data) { NativePdfExporter(data.renderer) }
    val scope = rememberCoroutineScope()
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val failed = stringResource(R.string.output_failed)
    val saved = stringResource(R.string.output_saved)
    val cancelled = stringResource(R.string.output_cancelled)
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        val path = pending ?: return@rememberLauncherForActivityResult
        pending = null
        val file = File(path)
        if (uri == null) {
            file.delete()
            status = cancelled
        } else {
            job = scope.launch {
                try {
                    copyToUri(activity, file, uri)
                    status = saved
                } catch (e: CancellationException) {
                    status = cancelled
                    throw e
                } catch (_: Exception) {
                    error = failed
                } finally {
                    file.delete()
                    job = null
                }
            }
        }
    }
    CalibrationDialog(prefs, initial, close, outputBusy = job != null || pending != null,
        error = error, status = status, progress = 0f, cancelOutput = { job?.cancel() },
        export = { rules ->
            error = null
            status = null
            job = scope.launch {
                var temp: File? = null
                try {
                    withContext(Dispatchers.IO) {
                        temp = File.createTempFile("calibration-", ".pdf", activity.cacheDir)
                    }
                    val file = checkNotNull(temp)
                    exporter.calibration(rules, file)
                    ensureActive()
                    pending = file.absolutePath
                    create.launch("KitsuneScan-calibration.pdf")
                    temp = null
                } catch (e: CancellationException) {
                    status = cancelled
                    throw e
                } catch (_: Exception) {
                    pending = null
                    error = failed
                } finally {
                    temp?.delete()
                    job = null
                }
            }
        },
        print = { rules ->
            status = null
            error = null
            try {
                startPrint(activity, "KitsuneScan calibration", exporter, rules, emptyList())
            } catch (_: Exception) {
                error = failed
            }
        })
}
