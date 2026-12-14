package com.kitsunescan.feature.editor

import android.os.SystemClock
import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.delay

internal interface EditorPageTurnClock {
    fun now(): Long
    suspend fun await(deadline: Long)

    companion object : EditorPageTurnClock {
        override fun now() = SystemClock.uptimeMillis()
        override suspend fun await(deadline: Long) = delay((deadline - now()).coerceAtLeast(0))
    }
}

/** One S05 composition owns a read-only frame across the outgoing draft and incoming load. */
internal class EditorPageTurn(
    val sourceSession: String,
    val target: String,
    val started: Long,
    val frame: WorkspaceFrame?,
    val pageCount: Pair<Int, Int>?,
    val mock: Boolean
)

// The observer is called by the canvas host after drawing its content.
internal data class EditorPageDraw(
    val uptime: Long,
    val session: String?,
    val page: String?,
    val closed: Boolean,
    val requestedPage: String?,
    val imagePage: String?,
    val rasterId: Int?,
    val temporary: Boolean,
    val image: Rect?,
    val viewport: Rect?,
    val bottomHeight: Int,
    val progress: Boolean
)
