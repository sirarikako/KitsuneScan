package com.kitsunescan.feature.editor

import androidx.compose.ui.geometry.Rect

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
