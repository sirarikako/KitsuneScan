package com.kitsunescan.feature.settings

import android.app.Activity
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import androidx.activity.ComponentDialog
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.testTag
import androidx.core.view.doOnPreDraw
import androidx.navigation3.runtime.NavEntry
import com.kitsunescan.R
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
    SettingsWindow(activity) { ready ->
        var leaving by remember { mutableStateOf(false) }
        val stack = if (ready && !leaving) listOf("sheet", start.name) else listOf("sheet")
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

// S11 has its own window. Configure the transparent settings window before show()
// so the platform cannot animate or centre a wrap-content dialog during page entry.
@Composable
private fun SettingsWindow(activity: Activity, content: @Composable (Boolean) -> Unit) {
    val parent = rememberCompositionContext()
    val state = rememberSaveableStateHolder()
    var entered by rememberSaveable { mutableStateOf(false) }
    val currentContent by rememberUpdatedState(content)
    DisposableEffect(activity, parent) {
        val dialog = ComponentDialog(activity, R.style.SheetSettingsWindow)
        dialog.setCancelable(false)
        val window = checkNotNull(dialog.window)
        window.setDecorFitsSystemWindows(false)
        window.setWindowAnimations(0)
        window.setGravity(Gravity.TOP or Gravity.START)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        val host = ComposeView(dialog.context)
        host.setParentCompositionContext(parent)
        host.setContent {
            state.SaveableStateProvider("sheet-settings") { currentContent(entered) }
        }
        dialog.setContentView(host)
        window.setLayout(MATCH_PARENT, MATCH_PARENT)
        window.insetsController?.setSystemBarsAppearance(
            activity.window.insetsController?.systemBarsAppearance ?: 0,
            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        )
        // Wait for actual window bounds and insets, not an arbitrary frame delay.
        host.doOnPreDraw { entered = true }
        dialog.show()
        onDispose {
            dialog.dismiss()
            host.disposeComposition()
        }
    }
}
