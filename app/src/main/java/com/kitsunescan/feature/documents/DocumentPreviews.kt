package com.kitsunescan.feature.documents

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.util.LruCache
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.core.data.DocumentCover
import com.kitsunescan.core.data.PageHeadRow
import com.kitsunescan.core.data.PageRow
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.feature.editor.PageThumbnailRaster
import kotlinx.coroutines.flow.map

/** One 512px preview per page. Visible cards and editor transitions may still own evicted pixels. */
internal class ThumbnailCache(bytes: Int = 32 * 1024 * 1024) : ComponentCallbacks2 {
    private val entries = object : LruCache<String, PageThumbnailRaster>(bytes) {
        override fun sizeOf(key: String, value: PageThumbnailRaster) = value.bitmap.allocationByteCount
    }

    fun put(value: PageThumbnailRaster) { entries.put(value.page.id, value) }

    fun get(page: PageRow, head: PageHeadRow): PageThumbnailRaster? {
        val hit = entries.get(page.id) ?: return null
        if (hit.head != head || hit.page.documentId != page.documentId ||
            hit.page.sourceAssetId != page.sourceAssetId || hit.page.pdfPageIndex != page.pdfPageIndex) return null
        // 'drawn' belongs to the current card, even if its pixels were drawn on another screen.
        return PageThumbnailRaster(page, head, hit.geometry, hit.mock, hit.bitmap)
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit
    override fun onLowMemory() = entries.evictAll()
    override fun onTrimMemory(level: Int) = entries.evictAll()
}

internal data class DetailPages(val pages: List<PageRow>, val heads: Map<String, PageHeadRow>)

internal class DocumentPreviews(
    val cache: ThumbnailCache,
    val covers: State<Map<String, DocumentCover>>,
    val detail: State<DetailPages?>? = null
)

// Keep the observers above lazy items and the editor transition. Room owns the keys,
// so no cached version is used as a provisional head on re-entry.
@Composable
internal fun rememberDocumentPreviews(data: ScanData): DocumentPreviews {
    val app = LocalContext.current.applicationContext
    val cache = remember(data) { ThumbnailCache() }
    DisposableEffect(app, cache) {
        app.registerComponentCallbacks(cache)
        onDispose { app.unregisterComponentCallbacks(cache) }
    }
    val covers = remember(data) {
        data.documents.observeCovers().map { rows -> rows.associateBy { it.page.documentId } }
    }.collectAsStateWithLifecycle(emptyMap())
    return remember(cache, covers) { DocumentPreviews(cache, covers) }
}

@Composable
internal fun DocumentPreviews.forDetail(data: ScanData, documentId: String): DocumentPreviews = key(data, documentId) {
    val versions = remember {
        data.documents.observePagesWithHeads(documentId).map { rows ->
            DetailPages(rows.map { it.page }, rows.associate { it.page.id to it.head })
        }
    }.collectAsStateWithLifecycle(null)
    remember(this, versions) { DocumentPreviews(cache, covers, versions) }
}

internal object ThumbnailTestHooks {
    @Volatile var onLoad: ((String, Boolean) -> Unit)? = null
}
