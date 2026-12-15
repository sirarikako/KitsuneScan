package com.kitsunescan.core.designsystem

import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal object ScanMotion {
    const val workspaceMillis = 260
    val workspaceEasing = FastOutSlowInEasing
    val workspaceToolTravel = 8.dp
    private const val shortMillis = 150

    fun homeControls(toolbar: Boolean, entering: Boolean, distance: Float) = tween<Float>(
        durationMillis = ((if (toolbar) workspaceMillis else shortMillis) * distance).roundToInt(),
        easing = if (entering) LinearOutSlowInEasing else FastOutLinearInEasing
    )
}
