package com.kitsunescan.feature.output

import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.ScanDialogAction
import com.kitsunescan.core.designsystem.ScanDialogActionRole
import com.kitsunescan.core.designsystem.ScanSpacing
import kotlinx.coroutines.delay
import java.util.Locale

internal const val OUTPUT_PROGRESS_DELAY_MS = 300L

internal enum class OutputProgressStage {
    PREPARING,
    PROCESSING_PAGES,
    FINALIZING_PDF,
    FINALIZING_ZIP,
    SAVING_FILE
}

internal data class OutputProgressState(
    val taskId: Long,
    @StringRes val titleRes: Int,
    val stage: OutputProgressStage = OutputProgressStage.PREPARING,
    val activePage: Int = 0,
    val completedPages: Int = 0,
    val totalPages: Int = 0,
    val bytesCopied: Long = 0L,
    val totalBytes: Long = 0L,
    val startedAtNanos: Long = 0L,
    val cancelling: Boolean = false
) {
    /** Returns 0..99 determinate fraction when progress is known; null triggers an indeterminate bar. */
    val determinateFraction: Float?
        get() = when (stage) {
            OutputProgressStage.PROCESSING_PAGES -> if (totalPages > 0) {
                (completedPages.coerceIn(0, totalPages).toFloat() / totalPages).coerceIn(0f, 0.99f)
            } else null
            OutputProgressStage.SAVING_FILE -> if (totalBytes > 0L && bytesCopied < totalBytes) {
                (bytesCopied.coerceIn(0L, totalBytes).toDouble() / totalBytes).toFloat().coerceIn(0f, 0.99f)
            } else null
            OutputProgressStage.PREPARING,
            OutputProgressStage.FINALIZING_PDF,
            OutputProgressStage.FINALIZING_ZIP -> null
        }

    val determinatePercent: Int?
        get() = when (stage) {
            OutputProgressStage.PROCESSING_PAGES -> if (totalPages > 0) {
                outputProgressPercent(completedPages.toLong(), totalPages.toLong())
            } else null
            OutputProgressStage.SAVING_FILE -> if (totalBytes > 0L && bytesCopied < totalBytes) {
                outputProgressPercent(bytesCopied, totalBytes)
            } else null
            OutputProgressStage.PREPARING,
            OutputProgressStage.FINALIZING_PDF,
            OutputProgressStage.FINALIZING_ZIP -> null
        }
}

/** Integer percentage capped at 99% until the whole task actually completes. */
internal fun outputProgressPercent(completed: Long, total: Long): Int {
    if (total <= 0L) return 0
    val clamped = completed.coerceIn(0L, total)
    return ((clamped * 100L) / total).toInt().coerceIn(0, 99)
}

internal fun formatElapsedTime(elapsedMillis: Long): String {
    val totalSeconds = elapsedMillis.coerceAtLeast(0L) / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.ROOT, "%02d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
    }
}

internal fun remainingProgressDelayMs(startedAtNanos: Long, nowNanos: Long, delayMs: Long = OUTPUT_PROGRESS_DELAY_MS): Long {
    val elapsedMs = ((nowNanos - startedAtNanos).coerceAtLeast(0L)) / 1_000_000L
    return (delayMs - elapsedMs).coerceAtLeast(0L)
}

/**
 * Centered Material 3 modal progress dialog shared by PDF/PNG/ZIP export, share preparation,
 * gallery save, and calibration PDF export.
 * Scrim taps are ignored; the system back button triggers [onCancel] directly.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OutputProgressDialog(
    state: OutputProgressState,
    onCancel: () -> Unit,
    clockNanos: () -> Long = { SystemClock.elapsedRealtimeNanos() },
    showDelayMs: Long = OUTPUT_PROGRESS_DELAY_MS,
    dialogTag: String = "output-progress-dialog",
    progressTag: String = "output-progress-bar",
    cancelTag: String = "output-progress-cancel"
) {
    var visible by remember(state.taskId) {
        mutableStateOf(remainingProgressDelayMs(state.startedAtNanos, clockNanos(), showDelayMs) == 0L)
    }
    LaunchedEffect(state.taskId, showDelayMs) {
        if (!visible) {
            val waitMs = remainingProgressDelayMs(state.startedAtNanos, clockNanos(), showDelayMs)
            if (waitMs > 0L) delay(waitMs)
            visible = true
        }
    }
    if (!visible) return

    var elapsedMs by remember(state.taskId) {
        mutableLongStateOf(((clockNanos() - state.startedAtNanos).coerceAtLeast(0L)) / 1_000_000L)
    }
    LaunchedEffect(state.taskId) {
        while (true) {
            elapsedMs = ((clockNanos() - state.startedAtNanos).coerceAtLeast(0L)) / 1_000_000L
            delay(250L)
        }
    }

    val statusText = when {
        state.cancelling -> stringResource(R.string.output_progress_cancelling)
        state.stage == OutputProgressStage.PREPARING -> stringResource(R.string.output_progress_preparing)
        state.stage == OutputProgressStage.PROCESSING_PAGES && state.totalPages > 0 ->
            stringResource(R.string.output_progress_page, state.activePage.coerceIn(1, state.totalPages), state.totalPages)
        state.stage == OutputProgressStage.FINALIZING_PDF -> stringResource(R.string.output_progress_finalizing_pdf)
        state.stage == OutputProgressStage.FINALIZING_ZIP -> stringResource(R.string.output_progress_finalizing_zip)
        state.stage == OutputProgressStage.SAVING_FILE -> stringResource(R.string.output_progress_saving_file)
        else -> stringResource(R.string.output_progress_preparing)
    }
    val fraction = if (state.cancelling) null else state.determinateFraction
    val percent = if (state.cancelling) null else state.determinatePercent
    val cancelAction = {
        if (!state.cancelling) onCancel()
    }

    BasicAlertDialog(
        onDismissRequest = cancelAction,
        properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = false)
    ) {
        Surface(
            modifier = Modifier.testTag(dialogTag),
            shape = AlertDialogDefaults.shape,
            color = AlertDialogDefaults.containerColor,
            tonalElevation = AlertDialogDefaults.TonalElevation
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(ScanSpacing.section)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(ScanSpacing.page)
            ) {
                Text(
                    text = stringResource(state.titleRes),
                    style = MaterialTheme.typography.headlineSmall,
                    color = AlertDialogDefaults.titleContentColor
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = AlertDialogDefaults.textContentColor,
                    modifier = Modifier.testTag("output-progress-status")
                )
                if (fraction != null && percent != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(ScanSpacing.grid)
                    ) {
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.weight(1f).testTag(progressTag)
                        )
                        Text(
                            text = stringResource(R.string.output_progress_percent, percent),
                            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                            color = AlertDialogDefaults.textContentColor,
                            textAlign = TextAlign.End,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.widthIn(min = 36.dp).testTag("output-progress-percent")
                        )
                    }
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().testTag(progressTag)
                    )
                }
                Text(
                    text = stringResource(R.string.output_progress_elapsed, formatElapsedTime(elapsedMs)),
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("output-progress-elapsed")
                )
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    ScanDialogAction(
                        role = ScanDialogActionRole.Neutral,
                        onClick = cancelAction,
                        enabled = !state.cancelling,
                        modifier = Modifier.testTag(cancelTag)
                    ) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            }
        }
    }
}
