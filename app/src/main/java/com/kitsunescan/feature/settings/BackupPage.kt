package com.kitsunescan.feature.settings

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.net.Uri
import android.os.LocaleList
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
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
import com.kitsunescan.core.data.EditConflictException
import com.kitsunescan.core.data.RestoreMode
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
            } catch (_: EditConflictException) {
                result = R.string.backup_conflict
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
            val backup = ManualBackup(app, data.database, repository = data.documents) { done, total -> progress = done to total }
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

    fun confirm(data: ScanData, mode: RestoreMode) {
        val checked = pending ?: return
        pending = null
        runJob(R.string.backup_installing, R.string.backup_install_failed) {
            val heads = checked.install(mode)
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
        key(checked) {
            RestoreDialog(checked.full, checked.count, checked.localCount, work::dismiss) { work.confirm(data, it) }
        }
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

@Composable
internal fun RestoreDialog(
    full: Boolean,
    count: Int,
    localCount: Int,
    dismiss: () -> Unit,
    confirm: (RestoreMode) -> Unit
) {
    var mode by remember { mutableStateOf(RestoreMode.APPEND) }
    var warning by remember { mutableStateOf(false) }
    fun cancel() {
        if (warning) warning = false else dismiss()
    }
    AlertDialog(
        onDismissRequest = ::cancel,
        title = {
            Text(stringResource(when {
                warning -> R.string.backup_replace_confirm
                full -> R.string.backup_full
                else -> R.string.backup_settings
            }))
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                when {
                    warning -> Text(stringResource(R.string.backup_replace_warning, localCount, count))
                    !full -> Text(stringResource(R.string.backup_confirm_settings))
                    else -> {
                        Text(stringResource(R.string.backup_confirm_full, count))
                        Column(Modifier.selectableGroup()) {
                            RestoreMode.entries.forEach { choice ->
                                val selected = choice == mode
                                val append = choice == RestoreMode.APPEND
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                        .testTag(if (append) "restore-append" else "restore-replace")
                                        .selectable(selected, role = Role.RadioButton) { mode = choice },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(selected, onClick = null)
                                    Spacer(Modifier.width(12.dp))
                                    Text(stringResource(if (append) R.string.backup_append else R.string.backup_replace))
                                }
                            }
                        }
                        if (mode == RestoreMode.APPEND) Text(stringResource(R.string.backup_append_info))
                        else Text(stringResource(R.string.backup_replace_info, localCount),
                            color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (mode == RestoreMode.REPLACE && !warning) warning = true else confirm(mode)
                },
                modifier = Modifier.testTag("restore-confirm")
            ) {
                if (warning) Text(stringResource(R.string.backup_replace_confirm), color = MaterialTheme.colorScheme.error)
                else Text(stringResource(R.string.backup_restore))
            }
        },
        dismissButton = {
            TextButton(::cancel, Modifier.testTag("restore-cancel")) { Text(stringResource(R.string.cancel)) }
        }
    )
}
