package com.kitsunescan.feature.output

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.output.LayoutRules
import com.kitsunescan.engine.output.NativePdfExporter
import kotlinx.coroutines.*
import java.io.File

/** Shared by the settings back handler and the form. Only an outstanding SAF request
 * survives Activity recreation; jobs belong to the export ViewModel. */
internal class CalibrationWork(pendingPath: MutableState<String?>) {
    var pending by pendingPath
    var job by mutableStateOf<Job?>(null)
    var activeExport by mutableStateOf(false)
    var saving by mutableStateOf(false)
    val outputBusy get() = job != null || activeExport || pending != null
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
    val controller: OutputExportController = viewModel(key = "calibration-output")
    val uiState by controller.state.collectAsStateWithLifecycle()
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsStateWithLifecycle()
    var error by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val failed = stringResource(R.string.output_failed)
    val cancelled = stringResource(R.string.output_cancelled)

    SideEffect {
        work.activeExport = uiState.busy
    }
    LaunchedEffect(uiState.status, uiState.error) {
        val (nextStatus, nextError) = controller.consumeMessages()
        if (nextStatus != null) status = nextStatus
        if (nextError != null) error = nextError
    }

    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        val path = work.pending ?: return@rememberLauncherForActivityResult
        work.pending = null
        val file = File(path)
        if (uri == null) {
            file.delete()
            status = cancelled
        } else {
            work.activeExport = true
            controller.startSafCopy(activity, file, uri, R.string.output_progress_export_pdf, noSpaceError = false)
        }
    }

    LaunchedEffect(uiState.pendingHandoff, lifecycleState) {
        if (lifecycleState != Lifecycle.State.RESUMED) return@LaunchedEffect
        val handoff = controller.consumeHandoff() ?: return@LaunchedEffect
        if (handoff is OutputHandoff.SavePicker) {
            work.pending = handoff.file.absolutePath
            try {
                create.launch("KitsuneScan-calibration.pdf")
            } catch (_: Exception) {
                work.pending = null
                handoff.file.delete()
                error = failed
            }
        }
    }

    uiState.progress?.let { progress ->
        OutputProgressDialog(state = progress, onCancel = controller::cancel)
    }

    CalibrationForm(prefs, initial, work,
        error = error, status = status, cancelOutput = controller::cancel,
        export = { rules ->
            if (work.busy) return@CalibrationForm
            error = null
            status = null
            work.activeExport = true
            controller.startCalibrationExport(activity, data.renderer, rules)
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
