package com.kitsunescan.core.data

import android.graphics.Bitmap
import com.kitsunescan.core.storage.ThumbnailStore
import com.kitsunescan.engine.renderer.PageRenderer
import com.kitsunescan.engine.renderer.RenderSpec
import com.kitsunescan.feature.documents.ThumbnailLoadEvent
import com.kitsunescan.feature.documents.ThumbnailTestHooks
import com.kitsunescan.feature.editor.PageThumbnailRaster
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates Tier 2 (persistent WebP on private disk) and Tier 3 (formal [PageRenderer]) thumbnail loading.
 *
 * Tier 1 ([com.kitsunescan.feature.documents.ThumbnailCache]) stays synchronous on the UI thread so memory hits
 * perform zero disk I/O and zero coroutine dispatch.
 *
 * In-flight loads are deduplicated by `(pageId, revisionId)` on a process-scoped coroutine scope so scrolling a
 * list item off screen does not cancel and waste an active render/persist operation.
 */
internal class ThumbnailCoordinator(
    internal val store: ThumbnailStore,
    private val documents: DocumentRepository,
    private val renderer: PageRenderer,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val onEvent: (String, String, ThumbnailLoadEvent) -> Unit = { pageId, revisionId, event ->
        ThumbnailTestHooks.onEvent?.invoke(pageId, revisionId, event)
    }
) {
    internal data class ThumbnailKey(val pageId: String, val revisionId: String)

    internal data class LoadResult(
        val raster: PageThumbnailRaster,
        val fromDisk: Boolean
    )

    private data class SharedLoad(
        val geometry: GeometryRow,
        val mock: Boolean,
        val bitmap: Bitmap,
        val fromDisk: Boolean
    )

    private val stateLock = Mutex()
    private val inFlight = mutableMapOf<ThumbnailKey, Deferred<SharedLoad>>()
    private val pageLocks = ConcurrentHashMap<String, Mutex>()
    private val renderPermits = Semaphore(FOREGROUND_RENDER_CONCURRENCY)

    private fun pageLock(pageId: String): Mutex = pageLocks.computeIfAbsent(pageId) { Mutex() }

    /**
     * Load a thumbnail for a committed `(page, expectedHead)` pair.
     *
     * Checks persistent disk first using lightweight DB metadata (never building a full [RenderSnapshot] or
     * calling [PageRenderer.render] on disk hit). Falls back to formal rendering on miss or corrupt file and
     * persists the resulting bitmap asynchronously without blocking the UI return.
     */
    suspend fun loadThumbnail(page: PageRow, expectedHead: PageHeadRow): LoadResult {
        val key = ThumbnailKey(page.id, expectedHead.revisionId)
        val deferred = stateLock.withLock {
            inFlight[key]?.takeIf { !it.isCancelled } ?: scope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                val self = coroutineContext[kotlinx.coroutines.Job]
                try {
                    executeLoad(page.id, expectedHead.revisionId)
                } finally {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        stateLock.withLock {
                            if (inFlight[key] === self) inFlight.remove(key)
                        }
                    }
                }
            }.also {
                inFlight[key] = it
                it.start()
            }
        }
        val shared = deferred.await()
        // Each caller owns its own PageThumbnailRaster draw-state wrapper around the shared immutable Bitmap.
        val raster = PageThumbnailRaster(page, expectedHead, shared.geometry, shared.mock, shared.bitmap)
        return LoadResult(raster = raster, fromDisk = shared.fromDisk)
    }

    private suspend fun executeLoad(pageId: String, revisionId: String): SharedLoad {
        val metadata = documents.thumbnailMetadata(pageId, revisionId)
        if (metadata != null && metadata.assetsReady) {
            val (expectedW, expectedH) = THUMBNAIL_SPEC.size(metadata.geometry.width, metadata.geometry.height)
            when (val disk = store.read(pageId, revisionId, expectedW, expectedH)) {
                is ThumbnailStore.ReadResult.Hit -> {
                    onEvent(pageId, revisionId, ThumbnailLoadEvent.DISK_HIT)
                    return SharedLoad(
                        geometry = metadata.geometry,
                        mock = metadata.mock,
                        bitmap = disk.bitmap,
                        fromDisk = true
                    )
                }
                is ThumbnailStore.ReadResult.Invalid -> {
                    onEvent(pageId, revisionId, ThumbnailLoadEvent.DISK_FAILURE)
                }
                ThumbnailStore.ReadResult.Miss -> Unit
            }
        }
        val (snapshot, bitmap) = renderPermits.withPermit {
            val snap = documents.renderSnapshot(pageId, revisionId)
            val rendered = renderer.render(snap, THUMBNAIL_SPEC)
            snap to rendered
        }
        onEvent(pageId, revisionId, ThumbnailLoadEvent.RENDER_MISS)
        persistAsync(pageId, revisionId, bitmap)
        return SharedLoad(
            geometry = snapshot.geometry,
            mock = snapshot.restoration?.actualBackend == "MOCK",
            bitmap = bitmap,
            fromDisk = false
        )
    }

    /**
     * Persist an immutable bitmap asynchronously without recycling it (ownership remains with UI / memory cache).
     * Verifies committed head immediately before atomic publish and prunes superseded revisions on success.
     */
    private fun persistAsync(pageId: String, revisionId: String, bitmap: Bitmap) {
        scope.launch {
            try {
                persistIfCurrentHead(pageId, revisionId, bitmap)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onEvent(pageId, revisionId, ThumbnailLoadEvent.DISK_FAILURE)
            }
        }
    }

    internal suspend fun persistIfCurrentHead(pageId: String, revisionId: String, bitmap: Bitmap): Boolean =
        pageLock(pageId).withLock {
            if (documents.headRevisionId(pageId) != revisionId) return@withLock false
            when (store.write(
                pageId = pageId,
                revisionId = revisionId,
                bitmap = bitmap,
                beforePublish = { documents.headRevisionId(pageId) == revisionId }
            )) {
                is ThumbnailStore.WriteOutcome.Published -> {
                    onEvent(pageId, revisionId, ThumbnailLoadEvent.DISK_WRITE)
                    if (documents.headRevisionId(pageId) == revisionId) {
                        store.pruneSuperseded(pageId, revisionId)
                    }
                    true
                }
                ThumbnailStore.WriteOutcome.Aborted -> false
                is ThumbnailStore.WriteOutcome.Failed -> {
                    onEvent(pageId, revisionId, ThumbnailLoadEvent.DISK_FAILURE)
                    false
                }
            }
        }

    internal companion object {
        val THUMBNAIL_SPEC = RenderSpec(maxEdge = ThumbnailStore.MAX_EDGE)
        private const val FOREGROUND_RENDER_CONCURRENCY = 2
    }
}
