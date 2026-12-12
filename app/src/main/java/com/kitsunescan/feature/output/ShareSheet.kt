package com.kitsunescan.feature.output

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.ScanGlyph
import com.kitsunescan.core.designsystem.ScanIcon
import com.kitsunescan.core.designsystem.ScanSheet
import com.kitsunescan.core.designsystem.ScanSpacing

@Composable
internal fun ShareSheet(
    content: ShareContent?,
    loadError: ShareController.Error?,
    state: ShareController.State,
    onDismiss: () -> Unit,
    onAction: (ShareAction) -> Unit,
    onSaveToFiles: () -> Unit
) {
    val progress = state.progress
    val canOutput = content != null && content.pages.isNotEmpty() && !content.containsMock && progress == null &&
        state.handoff == null && !state.close
    ScanSheet(onDismiss, skipPartiallyExpanded = true) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = ScanSpacing.page).padding(bottom = ScanSpacing.page)
            .testTag("share-sheet")) {
            Text(stringResource(R.string.share_title), style = MaterialTheme.typography.headlineSmall)
            Box(Modifier.heightIn(min = 24.dp), contentAlignment = Alignment.CenterStart) {
                if (content != null) {
                    val pages = pluralStringResource(R.plurals.share_page_count, content.pages.size, content.pages.size)
                    Text(
                        if (content.documents.size > 1) stringResource(R.string.share_scope_documents, content.documents.size, pages)
                        else pages,
                        style = MaterialTheme.typography.bodyMedium
                    )
                } else if (loadError == null) {
                    CircularProgressIndicator(Modifier.size(24.dp).testTag("share-loading"))
                }
            }
            if (content != null && content.skippedEmpty > 0) {
                Text(stringResource(if (content.pages.isEmpty()) R.string.share_no_pages else R.string.share_skipped_empty),
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("share-empty-notice"))
            }
            if (progress != null) {
                Text(stringResource(R.string.share_progress, progress.completed, progress.total))
                LinearProgressIndicator(
                    progress = { progress.completed.toFloat() / progress.total },
                    modifier = Modifier.fillMaxWidth().testTag("share-progress")
                )
                TextButton(onClick = onDismiss, enabled = !progress.cancelling,
                    modifier = Modifier.testTag("share-cancel")) { Text(stringResource(R.string.cancel)) }
            }
            val error = when {
                content?.containsMock == true -> ShareController.Error(R.string.output_mock_error)
                else -> loadError ?: state.error
            }
            if (error != null) {
                Text(error.text(), color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("share-error"))
                if (error.layout) {
                    Text(stringResource(R.string.share_layout_help), style = MaterialTheme.typography.bodyMedium)
                }
            }
            ShareOption(ScanIcon.PDF, R.string.share_pdf, "share-pdf", canOutput) { onAction(ShareAction.PDF) }
            ShareOption(ScanIcon.IMAGES, R.string.share_images, "share-images", canOutput) { onAction(ShareAction.IMAGES) }
            ShareOption(ScanIcon.IMAGES, R.string.share_gallery, "share-gallery", canOutput) { onAction(ShareAction.GALLERY) }
            ShareOption(ScanIcon.EXPORT, R.string.share_files, "share-files", canOutput, onSaveToFiles)
        }
    }
}

@Composable
internal fun ShareController.Error.text(): String = detail?.takeIf { it.isNotBlank() } ?: stringResource(label)

@Composable
private fun ShareOption(icon: ScanIcon, label: Int, tag: String, enabled: Boolean, onClick: () -> Unit) {
    val tint = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f)
    ListItem(
        headlineContent = { Text(stringResource(label), color = tint) },
        leadingContent = { ScanGlyph(icon, tint = tint) },
        colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
        modifier = Modifier.testTag(tag).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
    )
}
