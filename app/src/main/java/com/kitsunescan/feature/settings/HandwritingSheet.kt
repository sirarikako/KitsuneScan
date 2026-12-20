package com.kitsunescan.feature.settings

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.navigation3.runtime.NavEntry
import com.kitsunescan.core.designsystem.ScanPageDisplay
import com.kitsunescan.core.designsystem.ScanSheet

/** Keep the real S11 window, including its scroll position and live model list, under settings. */
@Composable
internal fun HandwritingSheet(
    dismiss: () -> Unit,
    content: @Composable ((SettingsStart) -> Unit) -> Unit
) {
    val activity = checkNotNull(LocalActivity.current)
    var destination by rememberSaveable { mutableStateOf<SettingsStart?>(null) }
    ScanSheet(onDismissRequest = dismiss, skipPartiallyExpanded = true) {
        content { if (destination == null) destination = it }
    }
    val start = destination ?: return
    // ModalBottomSheet is a separate window above the activity. A transparent first entry
    // reveals that window during a gesture without creating another sheet or editor.
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            dismissOnBackPress = false, dismissOnClickOutside = false,
            usePlatformDefaultWidth = false, decorFitsSystemWindows = false
        )
    ) {
        val window = (LocalView.current.parent as DialogWindowProvider).window
        var entered by rememberSaveable { mutableStateOf(false) }
        var leaving by remember { mutableStateOf(false) }
        LaunchedEffect(window) {
            window.setDimAmount(0f)
            window.setWindowAnimations(0)
            if (!entered) {
                withFrameNanos { }
                entered = true
            }
        }
        val stack = if (entered && !leaving) listOf("sheet", start.name) else listOf("sheet")
        Box(Modifier.fillMaxSize()) {
            ScanPageDisplay(stack, { leaving = true }) { route ->
                NavEntry(route) {
                    if (route == "sheet") {
                        Box(Modifier.fillMaxSize())
                    } else {
                        DisposableEffect(Unit) {
                            // A cancelled gesture keeps this entry. Release the window only
                            // after the committed exit has drawn its final frame.
                            onDispose { if (leaving) destination = null }
                        }
                        Box(Modifier.fillMaxSize().testTag("sheet-settings")) {
                            SettingsScreen(activity, start, handleRootBack = false) { leaving = true }
                        }
                    }
                }
            }
        }
    }
}
