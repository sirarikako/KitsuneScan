package com.kitsunescan.core.data

import android.content.Context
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

/** Persists the last successful full thumbnail maintenance timestamp and format version. */
internal interface ThumbnailMaintenanceState {
    val lastSuccessAtMs: Long?
    val lastFormatVersion: Int?
    fun recordSuccess(timestampMs: Long, formatVersion: Int)
}

internal class SharedPrefsThumbnailMaintenanceState(context: Context) : ThumbnailMaintenanceState {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override val lastSuccessAtMs: Long?
        get() = if (prefs.contains(KEY_LAST_SUCCESS_AT)) prefs.getLong(KEY_LAST_SUCCESS_AT, 0L) else null

    override val lastFormatVersion: Int?
        get() = if (prefs.contains(KEY_LAST_FORMAT_VERSION)) prefs.getInt(KEY_LAST_FORMAT_VERSION, 0) else null

    override fun recordSuccess(timestampMs: Long, formatVersion: Int) {
        prefs.edit()
            .putLong(KEY_LAST_SUCCESS_AT, timestampMs)
            .putInt(KEY_LAST_FORMAT_VERSION, formatVersion)
            .apply()
    }

    private companion object {
        const val PREFS_NAME = "thumbnail_maintenance_v1"
        const val KEY_LAST_SUCCESS_AT = "last_success_at_ms"
        const val KEY_LAST_FORMAT_VERSION = "last_format_version"
    }
}

internal class InMemoryThumbnailMaintenanceState(
    @Volatile override var lastSuccessAtMs: Long? = null,
    @Volatile override var lastFormatVersion: Int? = null
) : ThumbnailMaintenanceState {
    override fun recordSuccess(timestampMs: Long, formatVersion: Int) {
        lastSuccessAtMs = timestampMs
        lastFormatVersion = formatVersion
    }
}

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
    private val maintenanceState: ThumbnailMaintenanceState = InMemoryThumbnailMaintenanceState(),
    private val maintenanceIntervalMs: Long = DEFAULT_MAINTENANCE_INTERVAL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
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

    private class InFlightEntry(
        var waiters: Int = 0,
        var renderStarted: Boolean = false,
        var hadProactive: Boolean = false
    ) {
        lateinit var deferred: Deferred<SharedLoad>
    }

    private val stateLock = Mutex()
    private val inFlight = mutableMapOf<ThumbnailKey, InFlightEntry>()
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

    /** Optional test synchronization hook invoked after acquiring a formal render permit. */
    @Volatile internal var beforeFormalRender: (suspend (pageId: String, revisionId: String) -> Unit)? = null

    private fun pageLock(pageId: String): Mutex = pageLocks.computeIfAbsent(pageId) { Mutex() }

    /**
     * Load a thumbnail for a committed `(page, expectedHead)` pair.
     *
     * Checks in-flight async-write buffer first, then persistent disk using lightweight DB metadata
     * (never building a full [RenderSnapshot] or calling [PageRenderer.render] on disk hit). Falls back to
     * formal rendering on miss or corrupt file and persists the resulting bitmap asynchronously without
     * blocking the UI return.
     *
     * Waiting tasks that have not yet started formal rendering are cancelled when all foreground waiters leave
     * (e.g. fast scrolling past off-screen items), while already-started formal renders run to completion.
     */
    suspend fun loadThumbnail(page: PageRow, expectedHead: PageHeadRow): LoadResult {
        val key = ThumbnailKey(page.id, expectedHead.revisionId)
        activeForegroundCount.update { it + 1 }
        try {
            var pendingHit: SharedLoad? = null
            var entry: InFlightEntry? = null
            stateLock.withLock {
                // Reuse an already-rendered bitmap whose async WebP persist is still in flight.
                pendingWrites[key]?.let {
                    if (proactiveQueue[page.id] == expectedHead.revisionId) {
                        proactiveQueue.remove(page.id)
                        pendingWorkCount.update { (it - 1).coerceAtLeast(0) }
                    }
                    pendingHit = it
                    return@withLock
                }
                val tookProactive = if (proactiveQueue[page.id] == expectedHead.revisionId) {
                    proactiveQueue.remove(page.id)
                    pendingWorkCount.update { (it - 1).coerceAtLeast(0) }
                    true
                } else false

                val existing = inFlight[key]?.takeIf { !it.deferred.isCancelled }
                if (existing != null) {
                    existing.waiters++
                    if (tookProactive) existing.hadProactive = true
                    entry = existing
                } else {
                    val runningProactive = if (activeProactiveKey == key) activeProactiveJob else null
                    val created = InFlightEntry(waiters = 1, hadProactive = tookProactive)
                    created.deferred = scope.async(start = CoroutineStart.LAZY) {
                        try {
                            // If the background worker is already rendering this exact revision, let it finish
                            // writing to disk so we hit disk instead of duplicating the formal render.
                            runningProactive?.join()
                            executeLoad(key, created)
                        } finally {
                            withContext(NonCancellable) {
                                stateLock.withLock {
                                    if (inFlight[key] === created) inFlight.remove(key)
                                }
                            }
                        }
                    }
                    inFlight[key] = created
                    created.deferred.start()
                    entry = created
                }
            }
            val shared = pendingHit ?: run {
                val activeEntry = checkNotNull(entry)
                try {
                    activeEntry.deferred.await()
                } finally {
                    onForegroundWaiterDone(key, activeEntry)
                }
            }
            // Each caller owns its own PageThumbnailRaster draw-state wrapper around the shared immutable Bitmap.
            val raster = PageThumbnailRaster(page, expectedHead, shared.geometry, shared.mock, shared.bitmap)
            return LoadResult(raster = raster, fromDisk = shared.fromDisk)
        } finally {
            activeForegroundCount.update { (it - 1).coerceAtLeast(0) }
        }
    }

    private suspend fun onForegroundWaiterDone(key: ThumbnailKey, entry: InFlightEntry) {
        withContext(NonCancellable) {
            var shouldWakeProactive = false
            stateLock.withLock {
                entry.waiters = (entry.waiters - 1).coerceAtLeast(0)
                if (entry.waiters == 0 && !entry.renderStarted && !entry.deferred.isCompleted) {
                    if (inFlight[key] === entry) inFlight.remove(key)
                    entry.deferred.cancel()
                    if (entry.hadProactive) {
                        entry.hadProactive = false
                        shouldWakeProactive = requeueProactiveLocked(key)
                    }
                }
            }
            if (shouldWakeProactive) proactiveWake.trySend(Unit)
        }
    }

    private fun requeueProactiveLocked(key: ThumbnailKey): Boolean {
        if (proactiveQueue.containsKey(key.pageId) || key in pendingWrites || activeProactiveKey == key) {
            return false
        }
        proactiveQueue[key.pageId] = key.revisionId
        pendingWorkCount.update { it + 1 }
        ensureProactiveWorkerLocked()
        return true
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
                    // Clear stale proactive flag on any superseded in-flight entries for this page.
                    for ((k, e) in inFlight) {
                        if (k.pageId == pageId && k.revisionId != revisionId) e.hadProactive = false
                    }
                    val running = activeProactiveKey
                    if (running != null && running.pageId == pageId && running.revisionId != revisionId) {
                        activeProactiveJob?.cancel()
                    }
                    val existingInFlight = inFlight[key]?.takeIf { !it.deferred.isCancelled }
                    if (existingInFlight != null) {
                        // Remember proactive intent in case the foreground waiter cancels before render starts.
                        existingInFlight.hadProactive = true
                        return@withLock
                    }
                    if (running == key || key in pendingWrites) {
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
                        val staleInFlight = inFlight.entries.filter { it.key.pageId == id }
                        for ((k, e) in staleInFlight) {
                            e.hadProactive = false
                            if (!e.renderStarted) {
                                inFlight.remove(k)
                                e.deferred.cancel()
                            }
                        }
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

    /** Optional test hook invoked when maintenance visits a stored page directory. */
    @Volatile internal var onMaintenancePageVisit: (suspend (pageId: String) -> Unit)? = null

    internal fun shouldRunMaintenance(nowMs: Long = clock()): Boolean {
        val lastVersion = maintenanceState.lastFormatVersion
        if (lastVersion != store.formatVersion) return true
        val lastSuccess = maintenanceState.lastSuccessAtMs
        if (lastSuccess == null || lastSuccess <= 0L) return true
        // Self-heal on system clock rollback or abnormal clock values rather than skipping indefinitely.
        if (nowMs <= 0L || nowMs < lastSuccess) return true
        return (nowMs - lastSuccess) >= maintenanceIntervalMs
    }

    /**
     * Schedule low-priority asynchronous cleanup of obsolete format versions, orphans, and stale temp files.
     * Skips immediately with zero directory scans or database queries when the maintenance interval has not elapsed
     * and the thumbnail format version has not changed.
     */
    fun scheduleMaintenance() {
        if (!shouldRunMaintenance(clock())) return
        pendingWorkCount.update { it + 1 }
        scope.launch {
            try {
                runMaintenanceNow(force = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Maintenance is best-effort and must never affect formal document availability.
            } finally {
                pendingWorkCount.update { (it - 1).coerceAtLeast(0) }
            }
        }
    }

    /**
     * Execute full thumbnail maintenance.
     * Returns `true` if maintenance ran and completed successfully, `false` if skipped by the interval throttle.
     */
    internal suspend fun runMaintenanceNow(force: Boolean = false): Boolean {
        val startMs = clock()
        if (!force && !shouldRunMaintenance(startMs)) return false

        store.cleanupObsoleteFormatVersions()
        val storedIds = store.storedPageIds()
        if (storedIds.isNotEmpty()) {
            // One batch query for all committed page heads; destructive actions re-verify live state under pageLock.
            val batchHeads = documents.allPageHeadRevisions()
            for (pageId in storedIds) {
                activeForegroundCount.first { it == 0 }
                onMaintenancePageVisit?.invoke(pageId)
                val expectedRev = batchHeads[pageId]
                if (expectedRev == null) {
                    pageLock(pageId).withLock {
                        if (documents.headRevisionId(pageId) == null) {
                            store.deletePage(pageId)
                        }
                    }
                } else if (store.needsPageCleanup(pageId, expectedRev)) {
                    pageLock(pageId).withLock {
                        val latestRev = documents.headRevisionId(pageId)
                        if (latestRev == null) {
                            store.deletePage(pageId)
                        } else {
                            store.cleanupStaleTempFilesForPage(pageId)
                            store.pruneSuperseded(pageId, latestRev)
                        }
                    }
                }
            }
        }
        val completedAt = clock()
        if (completedAt > 0L) {
            maintenanceState.recordSuccess(completedAt, store.formatVersion)
        }
        return true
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

    private suspend fun executeLoad(key: ThumbnailKey, entry: InFlightEntry): SharedLoad {
        val pageId = key.pageId
        val revisionId = key.revisionId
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
            var shouldWakeProactive = false
            val proceed = stateLock.withLock {
                if (entry.waiters <= 0) {
                    if (entry.hadProactive) {
                        entry.hadProactive = false
                        shouldWakeProactive = requeueProactiveLocked(key)
                    }
                    false
                } else {
                    entry.renderStarted = true
                    true
                }
            }
            if (shouldWakeProactive) proactiveWake.trySend(Unit)
            if (!proceed) throw CancellationException("No active foreground waiters")
            beforeFormalRender?.invoke(pageId, revisionId)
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
        persistAsync(key, shared)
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
    internal suspend fun inFlightCountForTest(): Int = stateLock.withLock { inFlight.size }
    internal fun activeForegroundCountForTest(): Int = activeForegroundCount.value
    internal fun pendingWorkCountForTest(): Int = pendingWorkCount.value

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
        const val DEFAULT_MAINTENANCE_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000
    }
}
