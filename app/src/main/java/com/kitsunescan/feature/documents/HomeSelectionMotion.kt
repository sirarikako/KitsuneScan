package com.kitsunescan.feature.documents

import androidx.compose.animation.core.Animatable
import androidx.compose.ui.MotionDurationScale
import com.kitsunescan.core.designsystem.ScanMotion
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Negative values reveal the FABs, positive values reveal the selection toolbar. */
internal class HomeSelectionMotion(private val scope: CoroutineScope, selecting: Boolean) {
    private var target = if (selecting) 1f else -1f
    private val progress = Animatable(target)
    private var motion: Job? = null
    val value: Float get() = progress.value

    fun setSelecting(selecting: Boolean) {
        val destination = if (selecting) 1f else -1f
        if (target == destination) return
        target = destination
        // Interrupt from the input callback, before the old animation can draw another frame.
        cancel()
        motion = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (coroutineContext[MotionDurationScale]?.scaleFactor == 0f) {
                progress.snapTo(destination)
                return@launch
            }
            if (progress.value * destination < 0f) {
                progress.animateTo(0f, ScanMotion.homeControls(
                    toolbar = progress.value > 0f, entering = false, distance = abs(progress.value)
                ))
            }
            progress.animateTo(destination, ScanMotion.homeControls(
                toolbar = selecting, entering = true, distance = abs(progress.value - destination)
            ))
        }
    }

    fun cancel() {
        motion?.cancel()
    }
}
