package com.kitsunescan.core.imaging

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.graphics.Bitmap
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

internal data class PageThumbnailKey(
    val pageId: String,
    val revisionId: String,
    val spec: RenderSpec = PageThumbnailCache.DEFAULT_SPEC
)

internal data class ConfirmedPageHead(
    val revisionId: String,
    val generation: Long
)

/**
 * Indivisible thumbnail visual identity binding a Bitmap to its actual rendered revision.
 * A last-known visual carries [confirmed] == false and its own true [revisionId], preventing
 * an older bitmap from ever being mislabeled as a newer confirmed revision.
 */
internal data class ThumbnailVisual(
    val pageId: String,
    val revisionId: String,
    val generation: Long?,
    val spec: RenderSpec,
    val bitmap: Bitmap,
    val confirmed: Boolean
)

internal data class ThumbnailCacheStats(
    val hits: Long,
    val misses: Long,
    val renders: Long,
    val evictions: Long,
    val entries: Int,
    val bytes: Long
)

/**
 * Revision-aware, byte-budgeted LRU thumbnail store for committed page revisions only.
 *
 * Distinguishes:
 * - Confirmed formal revisions (recorded from live Room PageHead emissions or formal commits).
 * - Last-known revisions (temporary visual lookup before a new observeHead subscription emits).
 *
 * Guarantees:
 * - Concurrent requests for the same key coalesce onto a single render.
 * - Eviction only drops references; it never recycles a bitmap that UI or transitions may draw.
 * - Late render results for superseded or deleted pages are rejected and never overwrite newer heads.
 */
internal class RevisionThumbnailStore<T : Any>(
    private val maxBytes: Long,
    private val sizeOf: (T) -> Long,
    private val isAlive: (T) -> Boolean = { true },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val maxHeadIndexEntries: Int = 512
) {
    private class Entry<T : Any>(val value: T, val bytes: Long)

    private val lock = Any()
    private val entries = LinkedHashMap<PageThumbnailKey, Entry<T>>(32, 0.75f, true)
    private val inFlight = mutableMapOf<PageThumbnailKey, Deferred<T>>()
    private val confirmedHeads = LinkedHashMap<String, ConfirmedPageHead>(32, 0.75f, true)
    private val pageEpochs = mutableMapOf<String, Long>()
    private var currentBytes = 0L
    private var globalEpoch = 0L

    private val hitCount = AtomicLong(0)
    private val missCount = AtomicLong(0)
    private val renderCount = AtomicLong(0)
    private val evictionCount = AtomicLong(0)

    fun recordConfirmedHead(pageId: String, revisionId: String, generation: Long) {
        synchronized(lock) {
            val existing = confirmedHeads[pageId]
            if (existing == null || generation >= existing.generation) {
                confirmedHeads[pageId] = ConfirmedPageHead(revisionId, generation)
                pruneHeadIndexLocked()
            }
        }
    }

    fun confirmedHead(pageId: String): ConfirmedPageHead? = synchronized(lock) {
        confirmedHeads[pageId]
    }

    fun peek(key: PageThumbnailKey): T? = synchronized(lock) {
        val entry = entries[key] ?: return null
        if (!isAlive(entry.value)) {
            removeEntryLocked(key)
            return null
        }
        hitCount.incrementAndGet()
        entry.value
    }

    /**
     * Returns a cached thumbnail for the last-known confirmed revision of [pageId].
     * Intended as a temporary visual source while `observeHead` emits its initial live value.
     */
    fun peekLastKnown(pageId: String, spec: RenderSpec = PageThumbnailCache.DEFAULT_SPEC): Pair<String, T>? =
        synchronized(lock) {
            val head = confirmedHeads[pageId] ?: return null
            val key = PageThumbnailKey(pageId, head.revisionId, spec)
            val entry = entries[key] ?: return null
            if (!isAlive(entry.value)) {
                removeEntryLocked(key)
                return null
            }
            head.revisionId to entry.value
        }

    internal fun peekLastKnownWithHead(pageId: String, spec: RenderSpec = PageThumbnailCache.DEFAULT_SPEC): Pair<ConfirmedPageHead, T>? =
        synchronized(lock) {
            val head = confirmedHeads[pageId] ?: return null
            val key = PageThumbnailKey(pageId, head.revisionId, spec)
            val entry = entries[key] ?: return null
            if (!isAlive(entry.value)) {
                removeEntryLocked(key)
                return null
            }
            head to entry.value
        }

    private fun pruneHeadIndexLocked() {
        if (confirmedHeads.size <= maxHeadIndexEntries) return
        val activePages = buildSet {
            entries.keys.forEach { add(it.pageId) }
            inFlight.keys.forEach { add(it.pageId) }
        }
        val iterator = confirmedHeads.entries.iterator()
        while (confirmedHeads.size > maxHeadIndexEntries && iterator.hasNext()) {
            val eldest = iterator.next()
            if (eldest.key !in activePages) {
                iterator.remove()
                pageEpochs.remove(eldest.key)
            }
        }
    }

    /**
     * Inserts a verified formal-revision thumbnail directly into the cache (for example,
     * a full-page bitmap proven to match the newly committed head).
     */
    fun putConfirmed(key: PageThumbnailKey, value: T, generation: Long? = null): Boolean {
        if (!isAlive(value)) return false
        val bytes = sizeOf(value).coerceAtLeast(0L)
        synchronized(lock) {
            val head = confirmedHeads[key.pageId]
            if (generation != null) {
                if (head != null && generation < head.generation) return false
                confirmedHeads[key.pageId] = ConfirmedPageHead(key.revisionId, generation)
            } else if (head != null && head.revisionId != key.revisionId) {
                return false
            }
            if (bytes > maxBytes) return false
            insertLocked(key, value, bytes)
            return true
        }
    }

    suspend fun load(
        key: PageThumbnailKey,
        generation: Long? = null,
        render: suspend () -> T
    ): T {
        val deferred: Deferred<T>
        synchronized(lock) {
            if (generation != null) {
                val existing = confirmedHeads[key.pageId]
                if (existing == null || generation >= existing.generation) {
                    confirmedHeads[key.pageId] = ConfirmedPageHead(key.revisionId, generation)
                }
            }
            val cached = entries[key]
            if (cached != null && isAlive(cached.value)) {
                hitCount.incrementAndGet()
                return cached.value
            }
            if (cached != null) {
                removeEntryLocked(key)
            }
            missCount.incrementAndGet()
            val existingFlight = inFlight[key]
            if (existingFlight != null && existingFlight.isActive) {
                deferred = existingFlight
            } else {
                val startedGlobalEpoch = globalEpoch
                val startedPageEpoch = pageEpochs[key.pageId] ?: 0L
                renderCount.incrementAndGet()
                val created = kotlinx.coroutines.CompletableDeferred<T>()
                inFlight[key] = created
                val job = scope.launch {
                    try {
                        val result = render()
                        synchronized(lock) {
                            if (inFlight[key] === created) {
                                inFlight.remove(key)
                            }
                            if (isAlive(result)) {
                                val sameGlobal = startedGlobalEpoch == globalEpoch
                                val samePage = (pageEpochs[key.pageId] ?: 0L) == startedPageEpoch
                                val head = confirmedHeads[key.pageId]
                                val stillCurrent = head == null || head.revisionId == key.revisionId
                                val bytes = sizeOf(result).coerceAtLeast(0L)
                                if (sameGlobal && samePage && stillCurrent && bytes <= maxBytes) {
                                    insertLocked(key, result, bytes)
                                }
                            }
                        }
                        created.complete(result)
                    } catch (e: CancellationException) {
                        synchronized(lock) {
                            if (inFlight[key] === created) {
                                inFlight.remove(key)
                            }
                        }
                        created.cancel(e)
                        throw e
                    } catch (e: Throwable) {
                        synchronized(lock) {
                            if (inFlight[key] === created) {
                                inFlight.remove(key)
                            }
                        }
                        created.completeExceptionally(e)
                    }
                }
                created.invokeOnCompletion { cause ->
                    if (cause is CancellationException) job.cancel(cause)
                }
                deferred = created
            }
        }
        return try {
            deferred.await()
        } catch (e: CancellationException) {
            throw e
        }
    }

    fun evictPages(pageIds: Collection<String>) {
        if (pageIds.isEmpty()) return
        val targets = pageIds.toSet()
        synchronized(lock) {
            for (pageId in targets) {
                confirmedHeads.remove(pageId)
                pageEpochs[pageId] = (pageEpochs[pageId] ?: 0L) + 1L
            }
            val toRemove = entries.keys.filter { it.pageId in targets }
            for (key in toRemove) {
                removeEntryLocked(key)
            }
            val flights = inFlight.entries.filter { it.key.pageId in targets }.toList()
            for ((key, job) in flights) {
                inFlight.remove(key)
                job.cancel()
            }
        }
    }

    fun trimToBytes(targetBytes: Long) {
        val limit = targetBytes.coerceAtLeast(0L)
        synchronized(lock) {
            trimLocked(limit)
        }
    }

    fun clearBitmaps() {
        synchronized(lock) {
            globalEpoch++
            val count = entries.size
            entries.clear()
            currentBytes = 0L
            if (count > 0) evictionCount.addAndGet(count.toLong())
        }
    }

    fun clearAll() {
        synchronized(lock) {
            globalEpoch++
            val count = entries.size
            entries.clear()
            currentBytes = 0L
            confirmedHeads.clear()
            pageEpochs.clear()
            inFlight.values.forEach { it.cancel() }
            inFlight.clear()
            if (count > 0) evictionCount.addAndGet(count.toLong())
        }
    }

    fun stats(): ThumbnailCacheStats = synchronized(lock) {
        ThumbnailCacheStats(
            hits = hitCount.get(),
            misses = missCount.get(),
            renders = renderCount.get(),
            evictions = evictionCount.get(),
            entries = entries.size,
            bytes = currentBytes
        )
    }

    private fun insertLocked(key: PageThumbnailKey, value: T, bytes: Long) {
        removeEntryLocked(key)
        entries[key] = Entry(value, bytes)
        currentBytes += bytes
        trimLocked(maxBytes)
    }

    private fun removeEntryLocked(key: PageThumbnailKey) {
        val removed = entries.remove(key) ?: return
        currentBytes = (currentBytes - removed.bytes).coerceAtLeast(0L)
    }

    private fun trimLocked(limit: Long) {
        val iterator = entries.entries.iterator()
        while (currentBytes > limit && iterator.hasNext()) {
            val eldest = iterator.next()
            iterator.remove()
            currentBytes = (currentBytes - eldest.value.bytes).coerceAtLeast(0L)
            evictionCount.incrementAndGet()
        }
    }
}

@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class PageThumbnailCache internal constructor(
    private val maxBytes: Long = defaultBudgetBytes(),
    private val store: RevisionThumbnailStore<Bitmap> = RevisionThumbnailStore(
        maxBytes = maxBytes,
        sizeOf = { it.allocationByteCount.toLong() },
        isAlive = { !it.isRecycled }
    )
) : ComponentCallbacks2 {

    companion object {
        val DEFAULT_SPEC = RenderSpec(maxEdge = 512)

        fun defaultBudgetBytes(): Long =
            minOf(24L * 1024L * 1024L, Runtime.getRuntime().maxMemory() / 8L).coerceAtLeast(4L * 1024L * 1024L)
    }

    internal fun recordConfirmedHead(pageId: String, revisionId: String, generation: Long) =
        store.recordConfirmedHead(pageId, revisionId, generation)

    internal fun confirmedHead(pageId: String): ConfirmedPageHead? = store.confirmedHead(pageId)

    internal fun peek(pageId: String, revisionId: String, spec: RenderSpec = DEFAULT_SPEC): Bitmap? =
        store.peek(PageThumbnailKey(pageId, revisionId, spec))

    internal fun peekVisual(
        pageId: String,
        revisionId: String,
        generation: Long? = null,
        spec: RenderSpec = DEFAULT_SPEC
    ): ThumbnailVisual? {
        val bmp = peek(pageId, revisionId, spec) ?: return null
        return ThumbnailVisual(
            pageId = pageId,
            revisionId = revisionId,
            generation = generation ?: store.confirmedHead(pageId)?.takeIf { it.revisionId == revisionId }?.generation,
            spec = spec,
            bitmap = bmp,
            confirmed = true
        )
    }

    internal fun peekLastKnown(pageId: String, spec: RenderSpec = DEFAULT_SPEC): Pair<String, Bitmap>? =
        store.peekLastKnown(pageId, spec)

    internal fun peekLastKnownVisual(pageId: String, spec: RenderSpec = DEFAULT_SPEC): ThumbnailVisual? {
        val (head, bmp) = store.peekLastKnownWithHead(pageId, spec) ?: return null
        return ThumbnailVisual(
            pageId = pageId,
            revisionId = head.revisionId,
            generation = head.generation,
            spec = spec,
            bitmap = bmp,
            confirmed = false
        )
    }

    internal fun putConfirmed(
        pageId: String,
        revisionId: String,
        bitmap: Bitmap,
        generation: Long? = null,
        spec: RenderSpec = DEFAULT_SPEC
    ): Boolean = store.putConfirmed(PageThumbnailKey(pageId, revisionId, spec), bitmap, generation)

    /**
     * Seeds the 512px formal thumbnail cache from a verified complete formal bitmap (e.g., Editor commit),
     * downscaling to [spec.maxEdge] so oversized 1440px bitmaps are never stored under a 512px RenderSpec.
     */
    internal fun putFormalDownscaled(
        pageId: String,
        revisionId: String,
        formalBitmap: Bitmap,
        generation: Long? = null,
        spec: RenderSpec = DEFAULT_SPEC
    ): Bitmap? {
        if (formalBitmap.isRecycled || formalBitmap.width <= 0 || formalBitmap.height <= 0) return null
        val maxEdge = spec.maxEdge
        val longest = maxOf(formalBitmap.width, formalBitmap.height)
        val targetBitmap = if (maxEdge != null && longest > maxEdge) {
            val scale = maxEdge.toFloat() / longest.toFloat()
            val w = (formalBitmap.width * scale).toInt().coerceAtLeast(1)
            val h = (formalBitmap.height * scale).toInt().coerceAtLeast(1)
            runCatching { Bitmap.createScaledBitmap(formalBitmap, w, h, true) }.getOrNull() ?: return null
        } else {
            formalBitmap
        }
        return if (putConfirmed(pageId, revisionId, targetBitmap, generation, spec)) targetBitmap else null
    }

    internal suspend fun load(
        pageId: String,
        revisionId: String,
        generation: Long? = null,
        spec: RenderSpec = DEFAULT_SPEC,
        render: suspend () -> Bitmap
    ): Bitmap = store.load(PageThumbnailKey(pageId, revisionId, spec), generation, render)

    internal fun evictPages(pageIds: Collection<String>) = store.evictPages(pageIds)

    internal fun stats(): ThumbnailCacheStats = store.stats()

    fun clear() = store.clearBitmaps()

    override fun onTrimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> store.clearBitmaps()
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> store.trimToBytes(maxBytes / 2L)
        }
    }

    override fun onLowMemory() {
        store.clearBitmaps()
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit
}
