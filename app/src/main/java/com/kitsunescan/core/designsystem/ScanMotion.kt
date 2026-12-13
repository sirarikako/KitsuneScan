package com.kitsunescan.core.designsystem

import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween
import kotlin.math.roundToInt

internal object ScanMotion {
    const val workspaceMillis = 260
    const val pageMillis = 260
    const val batchMillis = 260
    const val sharedImageMillis = 300
    const val bannerMillis = 180

    const val horizontalShiftFraction = 0.10f
    const val verticalShiftFraction = 0.08f

    val workspaceEasing = FastOutSlowInEasing
    val pageEasing = FastOutSlowInEasing
    private const val shortMillis = 150

    fun <T> pageTween(durationMillis: Int = pageMillis): TweenSpec<T> =
        tween(durationMillis = durationMillis, easing = pageEasing)

    fun <T> batchTween(durationMillis: Int = batchMillis): TweenSpec<T> =
        tween(durationMillis = durationMillis, easing = pageEasing)

    fun <T> sharedImageTween(durationMillis: Int = sharedImageMillis): TweenSpec<T> =
        tween(durationMillis = durationMillis, easing = pageEasing)

    fun <T> bannerTween(durationMillis: Int = bannerMillis): TweenSpec<T> =
        tween(durationMillis = durationMillis, easing = pageEasing)

    fun homeControls(toolbar: Boolean, entering: Boolean, distance: Float) = tween<Float>(
        durationMillis = ((if (toolbar) workspaceMillis else shortMillis) * distance).roundToInt(),
        easing = if (entering) LinearOutSlowInEasing else FastOutLinearInEasing
    )
}
