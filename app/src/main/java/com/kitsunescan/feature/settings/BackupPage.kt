package com.kitsunescan.feature.settings

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.net.Uri
import android.os.LocaleList
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import com.kitsunescan.R
import com.kitsunescan.core.data.ManualBackup
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.core.designsystem.*
import kotlinx.coroutines.*
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

internal class BackupWork : ViewModel() {
    var busy by mutableIntStateOf(0)
    var progress by mutableStateOf<Pair<Int, Int>?>(null)
    var pending by mutableStateOf<ManualBackup.Pending?>(null)
    var result by mutableIntStateOf(0)
    var language by mutableStateOf<String?>(null)

    private fun runJob(label: Int, failure: Int, action: suspend () -> Unit) {
        if (busy != 0) return
        busy = label
        progress = null
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                result = failure
            } finally {
                busy = 0
            }
        }
    }

    fun start(app: Context, data: ScanData, uri: Uri, full: Boolean?) {
        val save = full != null
        runJob(if (save) R.string.backup_writing else R.string.backup_checking,
            if (save) R.string.backup_failed else R.string.backup_invalid) {
            val backup = ManualBackup(app, data.database) { done, total -> progress = done to total }
            val resolver = app.contentResolver
            if (full == null) {
                val checked = checkNotNull(resolver.openInputStream(uri)).use { backup.prepare(it) }
                try {
                    withContext(Dispatchers.Main) { pending = checked }
                } catch (e: CancellationException) {
                    checked.close()
                    throw e
                }
            } else {
                checkNotNull(resolver.openOutputStream(uri, "wt")).use { backup.export(full, it) }
                result = R.string.backup_saved
            }
        }
    }

    fun confirm(data: ScanData) {
        val checked = pending ?: return
        pending = null
        runJob(R.string.backup_installing, R.string.backup_install_failed) {
            val heads = checked.install()
            data.aiPreferences.reloadBackup()
            language = checked.language
            result = R.string.backup_restored
            runCatching { data.documents.notifyPagesCommitted(heads) }
        }
    }

    fun dismiss() {
        val checked = pending ?: return
        pending = null
        viewModelScope.launch(Dispatchers.IO) { checked.close() }
    }

    override fun onCleared() { pending?.close() }
}

@Composable
internal fun BackupPage(activity: Activity, data: ScanData, message: (String) -> Unit) {
    val app = activity.applicationContext
    val work = remember(activity) { ViewModelProvider(activity as ViewModelStoreOwner)[BackupWork::class.java] }
    val prefs = LocalUiPreferences.current
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) {
        it?.let { uri -> work.start(app, data, uri, false) }
    }
    val full = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) {
        it?.let { uri -> work.start(app, data, uri, true) }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        it?.let { uri -> work.start(app, data, uri, null) }
    }
    fun filename(type: String): String {
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        return "KitsuneScan-$type-$stamp.zip"
    }
    SettingsSection(stringResource(R.string.backup_manual)) {
        item {
            SettingsLink(stringResource(R.string.backup_settings), { settings.launch(filename("settings")) },
                Modifier.testTag("backup-settings"), stringResource(R.string.backup_settings_info), ScanIcon.SETTINGS)
        }
        item {
            SettingsLink(stringResource(R.string.backup_full), { full.launch(filename("full")) },
                Modifier.testTag("backup-full"), stringResource(R.string.backup_full_info), ScanIcon.DOCUMENT)
        }
    }
    SettingsSection {
        item {
            SettingsLink(stringResource(R.string.backup_open), { open.launch(arrayOf("*/*")) },
                Modifier.testTag("backup-open"), stringResource(R.string.backup_open_info), ScanIcon.RESET)
        }
    }
    Text(stringResource(R.string.backup_notice), Modifier.padding(16.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

    val busy = work.busy
    if (busy != 0) {
        AlertDialog(onDismissRequest = {}, confirmButton = {}, title = { Text(stringResource(busy)) },
            text = {
                val progress = work.progress
                if (progress == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else Column {
                    LinearProgressIndicator(progress = { progress.first.toFloat() / progress.second },
                        modifier = Modifier.fillMaxWidth())
                    Text("${progress.first} / ${progress.second}")
                }
            })
    } else work.pending?.let { checked ->
        AlertDialog(onDismissRequest = work::dismiss,
            title = { Text(stringResource(if (checked.full) R.string.backup_full else R.string.backup_settings)) },
            text = {
                Text(if (checked.full) stringResource(R.string.backup_confirm_full, checked.count)
                    else stringResource(R.string.backup_confirm_settings))
            },
            confirmButton = { TextButton({ work.confirm(data) }) { Text(stringResource(R.string.backup_restore)) } },
            dismissButton = { TextButton(work::dismiss) { Text(stringResource(R.string.cancel)) } })
    }
    LaunchedEffect(work.result, busy) {
        if (busy == 0 && work.result != 0) {
            val result = work.result
            work.result = 0
            work.language?.let {
                work.language = null
                prefs.update { UiPreferences(app).settings }
                activity.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags(it)
            }
            message(activity.getString(result))
        }
    }
}
