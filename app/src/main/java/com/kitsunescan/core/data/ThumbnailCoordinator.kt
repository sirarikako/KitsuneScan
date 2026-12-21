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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates Tier 2 (persistent WebP on private disk), Tier 3 (formal [PageRenderer]),
 * proactive post-commit generation (concurrency = 1, coalesced per page, yielding to visible UI reads),
 * and safe file lifecycle cleanup.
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
) : DocumentRepository.ThumbnailLifecycleListener {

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
    private val pendingWrites = mutableMapOf<ThumbnailKey, SharedLoad>()
    private val pendingWriteJobs = mutableMapOf<ThumbnailKey, Job>()
    private val proactiveQueue = LinkedHashMap<String, String>() // pageId -> latest committed revisionId
    private var activeProactiveKey: ThumbnailKey? = null
    private var activeProactiveJob: Job? = null
    private var proactiveWorker: Job? = null
    private val proactiveWake = Channel<Unit>(Channel.CONFLATED)

    private val pageLocks = ConcurrentHashMap<String, Mutex>()
    private val renderPermits = Semaphore(FOREGROUND_RENDER_CONCURRENCY)

    private val activeForegroundCount = MutableStateFlow(0)
    private val pendingWorkCount = MutableStateFlow(0)

    private fun pageLock(pageId: String): Mutex = pageLocks.computeIfAbsent(pageId) { Mutex() }

    /**
     * Load a thumbnail for a committed `(page, expectedHead)` pair.
     *
     * Checks in-flight async-write buffer first, then persistent disk using lightweight DB metadata
     * (never building a full [RenderSnapshot] or calling [PageRenderer.render] on disk hit). Falls back to
     * formal rendering on miss or corrupt file and persists the resulting bitmap asynchronously without
     * blocking the UI return.
     */
    suspend fun loadThumbnail(page: PageRow, expectedHead: PageHeadRow): LoadResult {
        val key = ThumbnailKey(page.id, expectedHead.revisionId)
        activeForegroundCount.update { it + 1 }
        try {
            var pendingHit: SharedLoad? = null
            var deferred: Deferred<SharedLoad>? = null
            stateLock.withLock {
                // Take over any queued proactive entry for this exact revision so we don't render twice.
                if (proactiveQueue[page.id] == expectedHead.revisionId) {
                    proactiveQueue.remove(page.id)
                    pendingWorkCount.update { (it - 1).coerceAtLeast(0) }
                }
                // Reuse an already-rendered bitmap whose async WebP persist is still in flight.
                pendingWrites[key]?.let {
                    pendingHit = it
                    return@withLock
                }
                val runningProactive = if (activeProactiveKey == key) activeProactiveJob else null
                deferred = inFlight[key]?.takeIf { !it.isCancelled } ?: scope.async(start = CoroutineStart.LAZY) {
                    val self = coroutineContext[Job]
                    try {
                        // If the background worker is already rendering this exact revision, let it finish
                        // writing to disk so we hit disk instead of duplicating the formal render.
                        runningProactive?.join()
                        executeLoad(page.id, expectedHead.revisionId)
                    } finally {
                        withContext(NonCancellable) {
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
            val shared = pendingHit ?: checkNotNull(deferred).await()
            // Each caller owns its own PageThumbnailRaster draw-state wrapper around the shared immutable Bitmap.
            val raster = PageThumbnailRaster(page, expectedHead, shared.geometry, shared.mock, shared.bitmap)
            return LoadResult(raster = raster, fromDisk = shared.fromDisk)
        } finally {
            activeForegroundCount.update { (it - 1).coerceAtLeast(0) }
        }
    }

    /** Non-blocking hook fired after a page or committed revision is published in Room. */
    override fun onPageCommitted(pageId: String, revisionId: String) {
        pendingWorkCount.update { it + 1 }
        scope.launch {
            var handedToQueue = false
            try {
                stateLock.withLock {
                    val key = ThumbnailKey(pageId, revisionId)
                    cancelStalePendingWritesLocked(pageId, keepRevisionId = revisionId)
                    val running = activeProactiveKey
                    if (running != null && running.pageId == pageId && running.revisionId != revisionId) {
                        activeProactiveJob?.cancel()
                    }
                    if (running == key || key in inFlight || key in pendingWrites) {
                        return@withLock
                    }
                    val alreadyQueued = proactiveQueue.containsKey(pageId)
                    proactiveQueue[pageId] = revisionId
                    if (!alreadyQueued) {
                        handedToQueue = true
                    }
                    ensureProactiveWorkerLocked()
                }
                proactiveWake.trySend(Unit)
            } finally {
                if (!handedToQueue) {
                    pendingWorkCount.update { (it - 1).coerceAtLeast(0) }
                }
            }
        }
    }

    /** Non-blocking hook fired after pages or documents are permanently deleted in Room. */
    override fun onPagesDeleted(pageIds: Set<String>) {
        if (pageIds.isEmpty()) return
        pendingWorkCount.update { it + 1 }
        scope.launch {
            try {
                stateLock.withLock {
                    for (id in pageIds) {
                        cancelStalePendingWritesLocked(id, keepRevisionId = null)
                        if (proactiveQueue.remove(id) != null) {
                            pendingWorkCount.update { (it - 1).coerceAtLeast(0) }
                        }
                        if (activeProactiveKey?.pageId == id) {
                            activeProactiveJob?.cancel()
                        }
                    }
                }
                for (id in pageIds) {
                    pageLock(id).withLock {
                        if (documents.headRevisionId(id) == null) {
                            store.deletePage(id)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best-effort cleanup; startup maintenance will collect any remaining orphans.
            } finally {
                pendingWorkCount.update { (it - 1).coerceAtLeast(0) }
            }
        }
    }

    private fun cancelStalePendingWritesLocked(pageId: String, keepRevisionId: String?) {
        val staleKeys = pendingWrites.keys.filter { it.pageId == pageId && it.revisionId != keepRevisionId }
        for (stale in staleKeys) {
            pendingWrites.remove(stale)
            pendingWriteJobs.remove(stale)?.cancel()
        }
    }

    /** Schedule low-priority asynchronous cleanup of obsolete format versions, orphans, and stale temp files. */
    fun scheduleMaintenance() {
        pendingWorkCount.update { it + 1 }
        scope.launch {
            try {
                runMaintenanceNow()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Maintenance is best-effort and must never affect formal document availability.
            } finally {
                pendingWorkCount.update { (it - 1).coerceAtLeast(0) }
            }
        }
    }

    internal suspend fun runMaintenanceNow() {
        store.cleanupObsoleteFormatVersions()
        val storedIds = store.storedPageIds()
        if (storedIds.isEmpty()) return
        val validIds = documents.allPageIds().toSet()
        for (pageId in storedIds) {
            activeForegroundCount.first { it == 0 }
            pageLock(pageId).withLock {
                val currentRev = documents.headRevisionId(pageId)
                if (pageId !in validIds && currentRev == null) {
                    store.deletePage(pageId)
                } else {
                    store.cleanupStaleTempFilesForPage(pageId)
                    if (currentRev != null) {
                        store.pruneSuperseded(pageId, currentRev)
                    }
                }
            }
        }
    }

    /** Wait until all queued proactive tasks, async writes, and deletions have settled (for tests). */
    internal suspend fun awaitIdle() {
        pendingWorkCount.first { it == 0 }
    }

    private fun ensureProactiveWorkerLocked() {
        if (proactiveWorker?.isActive == true) return
        proactiveWorker = scope.launch {
            while (true) {
                activeForegroundCount.first { it == 0 }
                val next: ThumbnailKey? = stateLock.withLock {
                    val iter = proactiveQueue.entries.iterator()
                    if (!iter.hasNext()) return@withLock null
                    val entry = iter.next()
                    iter.remove()
                    ThumbnailKey(entry.key, entry.value)
                }
                if (next == null) {
                    proactiveWake.receive()
                    continue
                }
                try {
                    runProactiveItem(next)
                } finally {
                    pendingWorkCount.update { (it - 1).coerceAtLeast(0) }
                }
            }
        }
    }

    private suspend fun runProactiveItem(key: ThumbnailKey) {
        val job: Job = stateLock.withLock {
            if (key in inFlight || key in pendingWrites) return
            activeProactiveKey = key
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    generateProactive(key.pageId, key.revisionId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Proactive generation is best-effort; UI demand load will handle errors formally.
                } finally {
                    withContext(NonCancellable) {
                        stateLock.withLock {
                            if (activeProactiveKey == key) {
                                activeProactiveKey = null
                                activeProactiveJob = null
                            }
                        }
                    }
                }
            }.also {
                activeProactiveJob = it
                it.start()
            }
        }
        job.join()
    }

    private suspend fun generateProactive(pageId: String, revisionId: String) {
        if (documents.headRevisionId(pageId) != revisionId) return
        if (store.exists(pageId, revisionId)) {
            pageLock(pageId).withLock {
                if (documents.headRevisionId(pageId) == revisionId) {
                    store.pruneSuperseded(pageId, revisionId)
                }
            }
            return
        }
        val snapshot = documents.renderSnapshot(pageId, revisionId)
        if (documents.headRevisionId(pageId) != revisionId) return
        val bitmap = renderer.render(snapshot, THUMBNAIL_SPEC)
        try {
            if (documents.headRevisionId(pageId) == revisionId) {
                persistIfCurrentHead(pageId, revisionId, bitmap)
            }
        } finally {
            bitmap.recycle()
        }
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
        val shared = SharedLoad(
            geometry = snapshot.geometry,
            mock = snapshot.restoration?.actualBackend == "MOCK",
            bitmap = bitmap,
            fromDisk = false
        )
        persistAsync(ThumbnailKey(pageId, revisionId), shared)
        return shared
    }

    /**
     * Persist an immutable bitmap asynchronously without recycling it (ownership remains with UI / memory cache).
     * Registers [shared] in [pendingWrites] before returning so concurrent requests during WebP encoding and
     * atomic publish reuse it immediately without re-rendering or blocking on disk I/O.
     */
    private suspend fun persistAsync(key: ThumbnailKey, shared: SharedLoad) {
        pendingWorkCount.update { it + 1 }
        stateLock.withLock {
            pendingWrites[key] = shared
            val writeJob = scope.launch(start = CoroutineStart.LAZY) {
                val self = coroutineContext[Job]
                try {
                    persistIfCurrentHead(key.pageId, key.revisionId, shared.bitmap)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    onEvent(key.pageId, key.revisionId, ThumbnailLoadEvent.DISK_FAILURE)
                } finally {
                    withContext(NonCancellable) {
                        stateLock.withLock {
                            if (pendingWriteJobs[key] === self) {
                                pendingWriteJobs.remove(key)
                                pendingWrites.remove(key)
                            }
                        }
                        pendingWorkCount.update { (it - 1).coerceAtLeast(0) }
                    }
                }
            }
            pendingWriteJobs[key] = writeJob
            writeJob.start()
        }
    }

    internal suspend fun pendingWriteCountForTest(): Int = stateLock.withLock { pendingWrites.size }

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
