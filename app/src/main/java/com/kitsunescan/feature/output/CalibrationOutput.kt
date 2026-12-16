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

/** Shared by the settings back handler and the form. Only an outstanding SAF request
 * survives Activity recreation; jobs belong to their composition. */
internal class CalibrationWork(pendingPath: MutableState<String?>) {
    var pending by pendingPath
    var job by mutableStateOf<Job?>(null)
    var saving by mutableStateOf(false)
    val outputBusy get() = job != null || pending != null
    val busy get() = saving || outputBusy
}

@Composable
internal fun rememberCalibrationWork(): CalibrationWork {
    val pendingPath = rememberSaveable { mutableStateOf<String?>(null) }
    return remember { CalibrationWork(pendingPath) }
}

/** The calibration page needs no document, selected pages or editor session. */
@Composable
internal fun CalibrationOutput(activity: Activity, data: ScanData, work: CalibrationWork) {
    val prefs = data.outputPreferences
    val initial = remember(prefs) {
        prefs.presets().firstOrNull { it.name == prefs.defaultPreset() }?.rules ?: LayoutRules()
    }
    val exporter = remember(data) { NativePdfExporter(data.renderer) }
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val failed = stringResource(R.string.output_failed)
    val saved = stringResource(R.string.output_saved)
    val cancelled = stringResource(R.string.output_cancelled)
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        val path = work.pending ?: return@rememberLauncherForActivityResult
        work.pending = null
        val file = File(path)
        if (uri == null) {
            file.delete()
            status = cancelled
        } else {
            work.job = scope.launch {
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
                    work.job = null
                }
            }
        }
    }
    CalibrationForm(prefs, initial, work,
        error = error, status = status, cancelOutput = { work.job?.cancel() },
        export = { rules ->
            error = null
            status = null
            work.job = scope.launch {
                var temp: File? = null
                try {
                    withContext(Dispatchers.IO) {
                        temp = File.createTempFile("calibration-", ".pdf", activity.cacheDir)
                    }
                    val file = checkNotNull(temp)
                    exporter.calibration(rules, file)
                    ensureActive()
                    work.pending = file.absolutePath
                    create.launch("KitsuneScan-calibration.pdf")
                    temp = null
                } catch (e: CancellationException) {
                    status = cancelled
                    throw e
                } catch (_: Exception) {
                    work.pending = null
                    error = failed
                } finally {
                    temp?.delete()
                    work.job = null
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
