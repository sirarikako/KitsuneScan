package com.kitsunescan.core.imaging

import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class PageThumbnailCacheTest {

    private class FakeRaster(val label: String, val bytes: Long, val recycled: AtomicBoolean = AtomicBoolean(false))

    private fun store(maxBytes: Long, scope: kotlinx.coroutines.CoroutineScope) =
        RevisionThumbnailStore<FakeRaster>(
            maxBytes = maxBytes,
            sizeOf = { it.bytes },
            isAlive = { !it.recycled.get() },
            scope = scope
        )

    @Test
    fun cacheHitAvoidsReRenderAndUpdatesWhenRevisionChanges() = runTest {
        val cache = store(maxBytes = 1024, scope = backgroundScope)
        val renders = AtomicInteger(0)
        val keyV1 = PageThumbnailKey("p1", "rev-1", RenderSpec(512))
        val keyV2 = PageThumbnailKey("p1", "rev-2", RenderSpec(512))

        val first = cache.load(keyV1, generation = 1L) {
            renders.incrementAndGet()
            FakeRaster("v1", 256)
        }
        val second = cache.load(keyV1, generation = 1L) {
            renders.incrementAndGet()
            FakeRaster("v1-dup", 256)
        }
        assertSame(first, second)
        assertEquals(1, renders.get())
        assertEquals("rev-1" to first, cache.peekLastKnown("p1"))

        val updated = cache.load(keyV2, generation = 2L) {
            renders.incrementAndGet()
            FakeRaster("v2", 256)
        }
        assertEquals("v2", updated.label)
        assertEquals(2, renders.get())
        assertEquals("rev-2" to updated, cache.peekLastKnown("p1"))
    }

    @Test
    fun lruEvictsByByteBudgetWithoutRecyclingBitmaps() = runTest {
        val cache = store(maxBytes = 500, scope = backgroundScope)
        val a = FakeRaster("a", 200)
        val b = FakeRaster("b", 200)
        val c = FakeRaster("c", 200)

        cache.putConfirmed(PageThumbnailKey("p1", "r1"), a, generation = 1L)
        cache.putConfirmed(PageThumbnailKey("p2", "r2"), b, generation = 1L)
        // Touch p1 so p2 becomes least-recently-used.
        assertSame(a, cache.peek(PageThumbnailKey("p1", "r1")))
        cache.putConfirmed(PageThumbnailKey("p3", "r3"), c, generation = 1L)

        assertSame(a, cache.peek(PageThumbnailKey("p1", "r1")))
        assertNull(cache.peek(PageThumbnailKey("p2", "r2")))
        assertSame(c, cache.peek(PageThumbnailKey("p3", "r3")))
        assertFalse(b.recycled.get())
        assertEquals(400L, cache.stats().bytes)
        assertEquals(1L, cache.stats().evictions)
    }

    @Test
    fun concurrentRequestsForSameKeyCoalesceIntoSingleRender() = runTest {
        val cache = store(maxBytes = 2048, scope = backgroundScope)
        val gate = CompletableDeferred<Unit>()
        val renders = AtomicInteger(0)
        val key = PageThumbnailKey("p1", "rev-1")

        val d1 = async {
            cache.load(key, generation = 1L) {
                renders.incrementAndGet()
                gate.await()
                FakeRaster("shared", 128)
            }
        }
        val d2 = async {
            cache.load(key, generation = 1L) {
                renders.incrementAndGet()
                gate.await()
                FakeRaster("duplicate", 128)
            }
        }
        testScheduler.runCurrent()
        gate.complete(Unit)

        val r1 = d1.await()
        val r2 = d2.await()
        assertSame(r1, r2)
        assertEquals(1, renders.get())
    }

    @Test
    fun lateRenderResultDoesNotOverwriteNewerConfirmedRevision() = runTest {
        val cache = store(maxBytes = 2048, scope = backgroundScope)
        val slowGate = CompletableDeferred<Unit>()
        val keyOld = PageThumbnailKey("p1", "rev-1")
        val keyNew = PageThumbnailKey("p1", "rev-2")

        val oldJob = async {
            cache.load(keyOld, generation = 1L) {
                slowGate.await()
                FakeRaster("stale", 128)
            }
        }
        testScheduler.runCurrent()

        val newer = FakeRaster("fresh", 128)
        assertTrue(cache.putConfirmed(keyNew, newer, generation = 2L))
        assertEquals("rev-2", cache.confirmedHead("p1")?.revisionId)

        slowGate.complete(Unit)
        oldJob.await()
        testScheduler.runCurrent()

        assertNull("Stale late render must not be stored", cache.peek(keyOld))
        assertSame(newer, cache.peek(keyNew))
        assertEquals("rev-2" to newer, cache.peekLastKnown("p1"))
    }

    @Test
    fun evictPagesClearsBitmapsAndRevisionIndexAndRejectsInFlight() = runTest {
        val cache = store(maxBytes = 2048, scope = backgroundScope)
        val gate = CompletableDeferred<Unit>()
        val key = PageThumbnailKey("p1", "rev-1")
        cache.putConfirmed(PageThumbnailKey("p2", "rev-2"), FakeRaster("keep", 128), generation = 1L)

        val loading = async {
            runCatching {
                cache.load(key, generation = 1L) {
                    gate.await()
                    FakeRaster("deleted", 128)
                }
            }
        }
        testScheduler.runCurrent()

        cache.evictPages(listOf("p1"))
        gate.complete(Unit)
        loading.await()
        testScheduler.runCurrent()

        assertNull(cache.confirmedHead("p1"))
        assertNull(cache.peek(key))
        assertNull(cache.peekLastKnown("p1"))
        assertNotNull(cache.peek(PageThumbnailKey("p2", "rev-2")))
    }

    @Test
    fun lowMemoryAndTrimClearBitmapsWithoutRecycling() = runTest {
        val cache = store(maxBytes = 1024, scope = backgroundScope)
        val a = FakeRaster("a", 300)
        val b = FakeRaster("b", 300)
        cache.putConfirmed(PageThumbnailKey("p1", "r1"), a, generation = 1L)
        cache.putConfirmed(PageThumbnailKey("p2", "r2"), b, generation = 1L)

        cache.trimToBytes(350)
        assertNull(cache.peek(PageThumbnailKey("p1", "r1")))
        assertSame(b, cache.peek(PageThumbnailKey("p2", "r2")))

        cache.clearBitmaps()
        assertNull(cache.peek(PageThumbnailKey("p2", "r2")))
        assertEquals(0L, cache.stats().bytes)
        assertFalse(a.recycled.get())
        assertFalse(b.recycled.get())
    }

    @Test
    fun failedRenderIsNotCachedAndCanRetry() = runTest {
        val cache = store(maxBytes = 1024, scope = backgroundScope)
        val key = PageThumbnailKey("p1", "r1")
        val attempts = AtomicInteger(0)

        val first = runCatching {
            cache.load(key, generation = 1L) {
                if (attempts.incrementAndGet() == 1) throw IllegalStateException("boom")
                FakeRaster("ok", 128)
            }
        }
        assertTrue(first.isFailure)
        assertNull(cache.peek(key))

        val second = cache.load(key, generation = 1L) {
            attempts.incrementAndGet()
            FakeRaster("ok", 128)
        }
        assertEquals("ok", second.label)
        assertEquals(2, attempts.get())
    }

    @Test
    fun putConfirmedRejectsUnverifiedOrOlderGeneration() = runTest {
        val cache = store(maxBytes = 1024, scope = backgroundScope)
        cache.recordConfirmedHead("p1", "rev-2", generation = 2L)
        assertFalse(cache.putConfirmed(PageThumbnailKey("p1", "rev-1"), FakeRaster("old", 100), generation = 1L))
        assertFalse(cache.putConfirmed(PageThumbnailKey("p1", "draft-rev"), FakeRaster("draft", 100), generation = null))
        assertTrue(cache.putConfirmed(PageThumbnailKey("p1", "rev-2"), FakeRaster("formal", 100), generation = 2L))
    }

    @Test
    fun peekLastKnownWithHeadPreservesActualCachedRevisionIdentity() = runTest {
        val cache = store(maxBytes = 1024, scope = backgroundScope)
        val r1 = FakeRaster("rev-1-pixels", 100)
        cache.putConfirmed(PageThumbnailKey("p1", "rev-1"), r1, generation = 1L)

        val lastKnown = cache.peekLastKnownWithHead("p1")
        assertNotNull(lastKnown)
        assertEquals("rev-1", lastKnown?.first?.revisionId)
        assertEquals(1L, lastKnown?.first?.generation)
        assertSame(r1, lastKnown?.second)

        // When head advances to rev-2 (not yet cached), peekLastKnownWithHead does NOT mislabel r1 as rev-2.
        cache.recordConfirmedHead("p1", "rev-2", generation = 2L)
        assertNull(cache.peekLastKnownWithHead("p1"))
    }

    @Test
    fun headIndexPrunesInactiveEntriesBeyondCapacity() = runTest {
        val cache = RevisionThumbnailStore<FakeRaster>(
            maxBytes = 1024,
            sizeOf = { it.bytes },
            isAlive = { !it.recycled.get() },
            scope = backgroundScope,
            maxHeadIndexEntries = 4
        )
        for (i in 1..10) {
            cache.recordConfirmedHead("page-$i", "rev-$i", generation = 1L)
        }
        // Oldest inactive heads were pruned while most recent remain.
        assertNull(cache.confirmedHead("page-1"))
        assertNotNull(cache.confirmedHead("page-10"))
    }
}
