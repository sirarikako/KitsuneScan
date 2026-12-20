package com.kitsunescan.feature.editor

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal val LocalEditorMotion = compositionLocalOf<EditorImageMotion?> { null }
internal val MotionImageBounds = SemanticsPropertyKey<() -> Rect?>("MotionImageBounds")

/** One transient handoff. Coordinates on both sides are in root pixels. */
internal class EditorImageMotion(val page: String, val entering: Boolean) {
    var fraction by mutableFloatStateOf(if (entering) 0f else 1f)
        private set
    var cell by mutableStateOf<Rect?>(null)
    var frame by mutableStateOf<WorkspaceFrame?>(null)
        private set
    val moving get() = cell != null && frame != null

    // Only draft frames without recyclable comparison leases can leave the workspace.
    fun capture(image: WorkspaceFrame) {
        if (frame == null && image.leases.isEmpty() && !image.image.isEmpty &&
            (image.identity?.page == page || entering && image.identity == null)) frame = image
    }

    fun imageBounds(): Rect? {
        val target = cell ?: return null
        val source = frame ?: return null
        val thumbnail = CanvasDisplay.fit(target, source.image.width, source.image.height).image
        return lerp(thumbnail, source.image, fraction)
    }

    fun seek(progress: Float) {
        fraction = 1f - progress.coerceIn(0f, 1f)
    }

    suspend fun settle(to: Float) {
        // A slow Room query or a missing thumbnail must never block navigation.
        withTimeoutOrNull(100) { snapshotFlow { moving }.first { it } }
        animate(fraction, to, animationSpec = tween(if (to == 1f) 260 else 210)) { value, _ ->
            fraction = value
        }
    }
}

@Composable
internal fun Modifier.thumbnailMotion(page: String): Modifier {
    val motion = LocalEditorMotion.current?.takeIf { it.page == page } ?: return this
    DisposableEffect(motion) { onDispose { motion.cell = null } }
    val padding = with(LocalDensity.current) { 6.dp.toPx() }
    return onGloballyPositioned {
        val origin = it.positionInRoot()
        val bounds = Rect(origin.x + padding, origin.y + padding,
            origin.x + it.size.width - padding, origin.y + it.size.height - padding)
        motion.cell = bounds.takeUnless { rect -> rect.isEmpty }
    }.drawWithContent {
        if (!motion.moving) drawContent()
    }
}

@Composable
internal fun EditorLayer(motion: EditorImageMotion?, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().graphicsLayer {
        // Keep the first workspace draw alive while waiting for its verified image.
        alpha = motion?.fraction?.coerceAtLeast(.004f) ?: 1f
    }) { content() }
    if (motion == null) return
    var origin by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    Canvas(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }
        .testTag("editor-image-motion")
        .semantics { this[MotionImageBounds] = motion::imageBounds }
        .pointerInput(Unit) {
            awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
        }) {
        val cell = motion.cell ?: return@Canvas
        val frame = motion.frame ?: return@Canvas
        val image = motion.imageBounds() ?: return@Canvas
        val clip = lerp(cell, frame.viewport, motion.fraction)
        translate(-origin.x, -origin.y) { frame.reposition(image, clip).draw(this) }
    }
}
