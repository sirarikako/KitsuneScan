package com.kitsunescan.feature.documents

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.core.data.DocumentCover
import com.kitsunescan.core.data.PageHeadRow
import com.kitsunescan.core.data.PageRow
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.feature.editor.PageThumbnailRaster
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

/** Main-thread cache. The map stores pixels once. The set tracks recent cover IDs in home access order. */
internal class ThumbnailCache(
    private val bytes: Int = 32 * 1024 * 1024,
    private val homeBytes: Int = minOf(bytes / 4, 8 * 1024 * 1024)
) : ComponentCallbacks2 {
    private val entries = linkedMapOf<String, PageThumbnailRaster>()
    private val home = linkedSetOf<String>()
    private var used = 0
    private var protectedBytes = 0

    init { require(bytes > 0 && homeBytes in 0..bytes) }

    private fun unprotect(id: String) {
        if (home.remove(id)) protectedBytes -= entries.getValue(id).bitmap.allocationByteCount
    }

    private fun protect(id: String) {
        unprotect(id)
        home.add(id)
        protectedBytes += entries.getValue(id).bitmap.allocationByteCount
        // Losing protection keeps the bitmap in the ordinary LRU.
        while (protectedBytes > homeBytes) unprotect(home.first())
    }

    fun updateCovers(covers: Map<String, DocumentCover>) {
        // Reordering, deleting or editing a cover frees its reservation even while home is hidden.
        for (id in home.toList()) {
            val cached = entries.getValue(id)
            if (covers[cached.page.documentId]?.head != cached.head) unprotect(id)
        }
    }

    fun put(value: PageThumbnailRaster, fromHome: Boolean = false) {
        val id = value.page.id
        val size = value.bitmap.allocationByteCount
        if (size > bytes) return
        if (!fromHome && id in home && entries[id]?.head == value.head) return
        unprotect(id)
        entries.remove(id)?.let { used -= it.bitmap.allocationByteCount }
        entries[id] = value
        used += size
        if (fromHome) protect(id)
        if (used <= bytes) return
        val oldest = entries.entries.iterator()
        while (used > bytes) {
            val entry = oldest.next()
            if (entry.key in home) continue
            used -= entry.value.bitmap.allocationByteCount
            oldest.remove()
        }
    }

    fun get(page: PageRow, head: PageHeadRow, fromHome: Boolean = false): PageThumbnailRaster? {
        val hit = entries[page.id] ?: return null
        if (hit.head != head || hit.page.documentId != page.documentId ||
            hit.page.sourceAssetId != page.sourceAssetId || hit.page.pdfPageIndex != page.pdfPageIndex) return null
        entries.remove(page.id)
        entries[page.id] = hit
        if (fromHome) protect(page.id)
        // A card owns its draw state. An editor transition may still hold evicted pixels.
        return PageThumbnailRaster(page, head, hit.geometry, hit.mock, hit.bitmap)
    }

    private fun clear() {
        entries.clear()
        home.clear()
        used = 0
        protectedBytes = 0
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit
    override fun onLowMemory() = clear()
    override fun onTrimMemory(level: Int) {
        // Running pressure levels are numerically below UI_HIDDEN.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level < ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) clear()
    }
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
    val covers = remember(data, cache) {
        data.documents.observeCovers().map { rows -> rows.associateBy { it.page.documentId } }
            .onEach { cache.updateCovers(it) }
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

internal enum class ThumbnailLoadEvent {
    MEMORY_HIT,
    DISK_HIT,
    RENDER_MISS,
    DISK_WRITE,
    DISK_FAILURE
}

internal object ThumbnailTestHooks {
    @Volatile var onLoad: ((String, Boolean) -> Unit)? = null
    @Volatile var onEvent: ((pageId: String, revisionId: String, event: ThumbnailLoadEvent) -> Unit)? = null
}
