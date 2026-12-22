package com.kitsunescan.core.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class ThumbnailStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private fun store(
        version: Int = ThumbnailStore.FORMAT_VERSION,
        decoder: ThumbnailStore.ThumbnailDecoder = object : ThumbnailStore.ThumbnailDecoder {
            override fun decode(file: File) = null
        }
    ): ThumbnailStore = ThumbnailStore(
        root = File(temp.root, "thumbnails"),
        formatVersion = version,
        decoder = decoder
    )

    @Test fun pathLayoutUsesVersionedPageAndRevisionDirectory() {
        val pageId = UUID.randomUUID().toString()
        val revId = UUID.randomUUID().toString()
        val s = store()
        val file = s.fileFor(pageId, revId)
        assertEquals("v${ThumbnailStore.FORMAT_VERSION}", file.parentFile?.parentFile?.name)
        assertEquals(pageId, file.parentFile?.name)
        assertEquals("$revId.webp", file.name)
    }

    @Test fun rejectsNonUuidIdentifiers() {
        val s = store()
        val valid = UUID.randomUUID().toString()
        assertThrowsIllegalArgument { s.fileFor("../escape", valid) }
        assertThrowsIllegalArgument { s.fileFor(valid, "../escape") }
        assertThrowsIllegalArgument { s.pageDir("not-a-uuid") }
    }

    @Test fun readHandlesMissingEmptyAndCorruptFilesSafely() = runBlocking {
        val pageId = UUID.randomUUID().toString()
        val revId = UUID.randomUUID().toString()
        val s = store()

        // 1. Missing file -> Miss
        assertEquals(ThumbnailStore.ReadResult.Miss, s.read(pageId, revId, 100, 100))

        // 2. Empty file -> Invalid + file deleted
        val target = s.fileFor(pageId, revId)
        target.parentFile!!.mkdirs()
        target.writeBytes(ByteArray(0))
        val emptyResult = s.read(pageId, revId, 100, 100)
        assertTrue(emptyResult is ThumbnailStore.ReadResult.Invalid)
        assertFalse(target.exists())

        // 3. Corrupt file (decoder returns null) -> Invalid + file deleted
        target.writeBytes(byteArrayOf(1, 2, 3, 4))
        val corruptResult = s.read(pageId, revId, 100, 100)
        assertTrue(corruptResult is ThumbnailStore.ReadResult.Invalid)
        assertFalse(target.exists())

        // 4. Decoder throws -> Invalid + file deleted
        val throwingStore = store(decoder = object : ThumbnailStore.ThumbnailDecoder {
            override fun decode(file: File) = throw IllegalStateException("corrupt stream")
        })
        target.writeBytes(byteArrayOf(9, 8, 7))
        val throwResult = throwingStore.read(pageId, revId, 100, 100)
        assertTrue(throwResult is ThumbnailStore.ReadResult.Invalid)
        assertFalse(target.exists())
    }

    @Test fun pruneSupersededKeepsCurrentRevisionAndDeletesOlderWebpFiles() = runBlocking {
        val pageId = UUID.randomUUID().toString()
        val oldRev = UUID.randomUUID().toString()
        val currentRev = UUID.randomUUID().toString()
        val s = store()

        val oldFile = s.fileFor(pageId, oldRev).apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2)) }
        val currentFile = s.fileFor(pageId, currentRev).apply { writeBytes(byteArrayOf(3, 4, 5)) }
        val tempFile = File(s.pageDir(pageId), ".$currentRev.temp.tmp").apply { writeBytes(byteArrayOf(6)) }

        s.pruneSuperseded(pageId, currentRev)

        assertFalse(oldFile.exists())
        assertTrue(currentFile.exists())
        assertTrue(tempFile.exists())
    }

    @Test fun cleanupObsoleteFormatVersionsRemovesOldVersionsOnly() = runBlocking {
        val root = File(temp.root, "thumbnails")
        val v0 = File(root, "v0/page").apply { mkdirs() }
        File(v0, "old.webp").writeBytes(byteArrayOf(1))
        val v1 = File(root, "v1/${UUID.randomUUID()}").apply { mkdirs() }
        val kept = File(v1, "${UUID.randomUUID()}.webp").apply { writeBytes(byteArrayOf(2, 3)) }
        val v2 = File(root, "v2/page").apply { mkdirs() }
        File(v2, "future.webp").writeBytes(byteArrayOf(4))

        val s = store(version = 1)
        val removed = s.cleanupObsoleteFormatVersions()

        assertEquals(2, removed)
        assertFalse(File(root, "v0").exists())
        assertFalse(File(root, "v2").exists())
        assertTrue(kept.exists())
    }

    @Test fun deletePageAndStaleTempCleanupAndDiskUsageWorkAsExpected() = runBlocking {
        val pageA = UUID.randomUUID().toString()
        val pageB = UUID.randomUUID().toString()
        val revA = UUID.randomUUID().toString()
        val revB = UUID.randomUUID().toString()
        val s = store()

        s.fileFor(pageA, revA).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(120)) }
        s.fileFor(pageB, revB).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(240)) }
        val staleTemp = File(s.pageDir(pageA), ".$revA.stale.tmp").apply { writeBytes(ByteArray(50)) }

        val usageBefore = s.diskUsage()
        assertEquals(2, usageBefore.fileCount)
        assertEquals(360L, usageBefore.totalBytes)
        assertEquals(180L, usageBefore.averageBytes)

        assertEquals(1, s.cleanupStaleTempFilesForPage(pageA))
        assertFalse(staleTemp.exists())

        s.deletePage(pageA)
        assertFalse(s.pageDir(pageA).exists())
        assertTrue(s.fileFor(pageB, revB).exists())
        assertEquals(listOf(pageB), s.storedPageIds())
    }

    @Test fun needsPageCleanupDetectsCleanVersusDirtyDirectories() = runBlocking {
        val pageId = UUID.randomUUID().toString()
        val currentRev = UUID.randomUUID().toString()
        val oldRev = UUID.randomUUID().toString()
        val s = store()

        val currentFile = s.fileFor(pageId, currentRev).apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }
        assertFalse("Clean single-revision directory must not need cleanup", s.needsPageCleanup(pageId, currentRev))

        val oldFile = s.fileFor(pageId, oldRev).apply { writeBytes(byteArrayOf(4, 5)) }
        assertTrue("Superseded webp must trigger cleanup", s.needsPageCleanup(pageId, currentRev))
        oldFile.delete()
        assertFalse(s.needsPageCleanup(pageId, currentRev))

        val staleTemp = File(s.pageDir(pageId), ".$currentRev.stale.tmp").apply { writeBytes(byteArrayOf(6)) }
        assertTrue("Stale temp file must trigger cleanup", s.needsPageCleanup(pageId, currentRev))
        staleTemp.delete()
        currentFile.delete()
        assertTrue("Empty page directory must trigger cleanup", s.needsPageCleanup(pageId, currentRev))
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
