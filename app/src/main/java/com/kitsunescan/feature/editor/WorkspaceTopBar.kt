package com.kitsunescan.feature.editor

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkspaceTopBar(
    @StringRes title: Int,
    prefix: String,
    enabled: Boolean,
    back: () -> Unit,
    canUndo: Boolean,
    canRedo: Boolean,
    undo: () -> Unit,
    redo: () -> Unit,
    beforeUndo: @Composable RowScope.() -> Unit = {},
    extra: @Composable RowScope.() -> Unit = {}
) {
    ScanTopBar(
        title = {
            val style = LocalTextStyle.current
            Text(stringResource(title),
                Modifier.heightIn(max = TopAppBarDefaults.TopAppBarExpandedHeight).testTag("$prefix-title"),
                autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = style.fontSize),
                maxLines = 2, overflow = TextOverflow.Ellipsis, style = style.copy(lineHeight = 1.15.em))
        },
        navigationIcon = {
            ScanIconButton(ScanIcon.BACK, stringResource(R.string.back), back,
                Modifier.testTag("$prefix-back"), enabled)
        },
        actions = {
            beforeUndo()
            ScanIconButton(ScanIcon.UNDO, stringResource(R.string.action_undo), undo,
                Modifier.testTag("$prefix-undo"), enabled && canUndo)
            ScanIconButton(ScanIcon.REDO, stringResource(R.string.action_redo), redo,
                Modifier.testTag("$prefix-redo"), enabled && canRedo)
            extra()
        }
    )
}

@Composable
internal fun ToolExitDialog(
    @StringRes message: Int,
    discard: () -> Unit,
    resume: () -> Unit,
    retry: (() -> Unit)? = null,
    @StringRes discardLabel: Int = R.string.tool_discard
) {
    ScanDialog(onDismissRequest = resume,
        title = { Text(stringResource(message)) },
        confirmButton = {
            ScanDialogActionRow {
                ScanDialogAction(ScanDialogActionRole.Destructive, discard, Modifier.testTag("tool-discard")) {
                    Text(stringResource(discardLabel))
                }
                ScanDialogAction(ScanDialogActionRole.Secondary, resume, Modifier.testTag("tool-continue")) {
                    Text(stringResource(R.string.editor_continue))
                }
                if (retry != null) ScanDialogAction(ScanDialogActionRole.Primary, retry, Modifier.testTag("tool-retry")) {
                    Text(stringResource(R.string.retry))
                }
            }
        })
}
