package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Rect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.kitsunescan.core.data.GeometryRow
import com.kitsunescan.core.data.PageHeadRow
import com.kitsunescan.core.data.PageRow
import com.kitsunescan.core.data.RenderSnapshot

/** Immutable pixels borrowed from S04. Their last reader owns their lifetime. */
internal class PageThumbnailRaster(
    val page: PageRow,
    val head: PageHeadRow,
    val geometry: GeometryRow,
    val mock: Boolean,
    val bitmap: Bitmap
) {
    var drawn = false

    fun matches(snapshot: RenderSnapshot): Boolean =
        snapshot.page.id == page.id && snapshot.page.documentId == page.documentId &&
            snapshot.page.sourceAssetId == page.sourceAssetId && snapshot.page.pdfPageIndex == page.pdfPageIndex &&
            snapshot.revision.id == head.revisionId && snapshot.geometry == geometry
}

/** One composition and navigation session. No bitmap enters editor state or the preview cache. */
internal class EditorEntryPreview(val session: String, raster: PageThumbnailRaster) {
    var candidate by mutableStateOf<PageThumbnailRaster?>(raster)
        private set
    private var verified by mutableStateOf(false)
    val visible get() = candidate.takeIf { verified }

    fun verify(matches: Boolean) {
        if (matches) verified = true else clear()
    }

    fun clear() {
        candidate = null
    }
}


// Instrumentation observes draw calls, including a canvas that painted only its background.
internal data class EditorEntryDraw(val image: Rect?, val detail: Int, val temporary: Boolean)
