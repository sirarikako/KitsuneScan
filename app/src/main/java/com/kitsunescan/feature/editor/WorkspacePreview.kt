package com.kitsunescan.feature.editor

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size

internal data class PreviewIdentity(
    val session: String?,
    val page: String,
    val geometry: String,
    val revision: String,
    val candidate: String?,
    val parameters: com.kitsunescan.engine.renderer.Adjustment? = null,
    val candidateRevision: Long? = null
)

/** Owned by the editor's main-thread state. A generation cannot migrate between inputs. */
internal class PreviewRequests {
    data class Ticket internal constructor(val identity: PreviewIdentity, val generation: Long)

    private var generation = 0L

    fun invalidate() {
        generation++
    }

    fun begin(identity: PreviewIdentity) = Ticket(identity, ++generation)

    fun accepts(ticket: Ticket, identity: PreviewIdentity?) =
        ticket.generation == generation && ticket.identity == identity
}

/** The displayed image bounds supply both directions of the coordinate transform. */
internal data class CanvasDisplay(val image: Rect) {
    fun screen(normalized: Offset): Offset =
        image.topLeft + Offset(normalized.x * image.width, normalized.y * image.height)

    fun normalized(screen: Offset): Offset =
        if (image.isEmpty) Offset.Zero
        else Offset((screen.x - image.left) / image.width, (screen.y - image.top) / image.height)

    companion object {
        fun fit(available: Rect, width: Float, height: Float): CanvasDisplay {
            val scale = minOf(available.width.coerceAtLeast(0f) / width, available.height.coerceAtLeast(0f) / height)
            val imageSize = Size(width * scale, height * scale)
            return CanvasDisplay(Rect(
                available.center - Offset(imageSize.width / 2, imageSize.height / 2),
                imageSize
            ))
        }
    }
}
