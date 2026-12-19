package com.kitsunescan.core.designsystem

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.navigationevent.NavigationEvent
import androidx.compose.runtime.Composable
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.ui.NavDisplay

/** Shared motion only. The caller owns its routes, back policy and business state. */
@Composable
internal fun ScanPageDisplay(
    backStack: List<String>,
    onBack: () -> Unit,
    entryProvider: (String) -> NavEntry<String>
) {
    NavDisplay(
        backStack = backStack,
        onBack = onBack,
        transitionSpec = { pageSlide(forward = true) },
        popTransitionSpec = { pageSlide(forward = false) },
        predictivePopTransitionSpec = { edge ->
            // Three-button navigation can deliver progress with EDGE_NONE.
            if (edge == NavigationEvent.EDGE_LEFT || edge == NavigationEvent.EDGE_RIGHT) {
                val direction = if (edge == NavigationEvent.EDGE_RIGHT) -1 else 1
                slideInHorizontally(tween(220, easing = LinearEasing)) { -direction * it / 4 } togetherWith
                    slideOutHorizontally(tween(220, easing = LinearEasing)) { direction * it }
            } else {
                pageSlide(forward = false)
            }
        },
        entryProvider = entryProvider
    )
}

private fun pageSlide(forward: Boolean): androidx.compose.animation.ContentTransform {
    val duration = if (forward) 280 else 220
    val enter = slideInHorizontally(tween(duration, easing = FastOutSlowInEasing)) {
        if (forward) it / 5 else -it / 10
    } + fadeIn(tween(duration))
    val exit = slideOutHorizontally(tween(duration, easing = FastOutSlowInEasing)) {
        if (forward) -it / 10 else it / 5
    } + fadeOut(tween(duration))
    return enter togetherWith exit
}
