package com.kitsunescan.feature.importing

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kitsunescan.R
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ExternalImportQueueTest {
    @Test fun startupRecoversReadyInOrderAndClearsInterruptedAndConsumedJournals() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val root = File(app.cacheDir, "external-recovery-${UUID.randomUUID()}").apply { check(mkdir()) }
        try {
            fun journal(sequence: String, state: String) =
                File(root, "${sequence}_${UUID.randomUUID()}.$state").apply { check(mkdir()) }
            val later = journal("004", "ready")
            val interrupted = journal("001", "receiving")
            val earlier = journal("003", "ready")
            val consumed = journal("002", "done")
            for (journal in listOf(later, earlier, consumed)) {
                File(journal, "request").writeText("IMAGE\n200\n1\n")
                File(journal, "0").writeText(journal.name)
            }
            val queue = ExternalImportQueue(app, root)
            val requests = withTimeout(5_000) { queue.ready.first { it.size == 2 } }
            assertEquals(listOf(earlier, later), requests.map { it.directory })
            assertEquals(earlier.name, requests.first().file(0).readText())
            assertEquals(R.string.external_import_failed, queue.notice.value)
            assertFalse(consumed.exists())
            assertFalse(interrupted.exists())
            queue.finish(requests.first())
            assertFalse(earlier.exists())
            assertTrue(later.exists())
            val restarted = ExternalImportQueue(app, root)
            assertEquals(later, withTimeout(5_000) { restarted.ready.first { it.isNotEmpty() } }.single().directory)
        } finally { root.deleteRecursively() }
    }

    @Test fun failedHeadCanBeRetriedWithoutBlockingFifoOrSpinning() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val root = File(app.cacheDir, "external-fifo-${UUID.randomUUID()}").apply { check(mkdir()) }
        try {
            val (a, b, c) = (1..3).map { journal(root, it) }
            val queue = ExternalImportQueue(app, root)
            withTimeout(5_000) { queue.ready.first { it.size == 3 } }
            val handled = mutableListOf<String>()
            var attempts = 0
            suspend fun failA() {
                assertTrue(queue.claim(a))
                assertNull(queue.process(a) { attempts++; error("temporary import failure") })
                assertEquals(listOf(a), queue.paused.value)
                assertEquals(a, queue.retryNotice.value)
                queue.acknowledgeRetryNotice(a)
                assertFalse(queue.claim(a))
                assertNull(queue.retryNotice.value)
            }
            failA()
            assertEquals(1, attempts)
            assertTrue(a.file(0).isFile)
            assertEquals(listOf(b, c), queue.ready.value)
            queue.retry(a)
            assertEquals(listOf(b, c, a), queue.ready.value)
            for (request in listOf(b, c)) {
                assertTrue(queue.claim(request))
                queue.process(request) {
                    handled += request.id
                    result(request)
                }
            }
            assertEquals(listOf(b.id, c.id), handled)
            failA()
            assertEquals(2, attempts)
            assertTrue(queue.ready.value.isEmpty())
            assertEquals(1, queue.waiting.value)

            val restarted = ExternalImportQueue(app, root)
            assertEquals(listOf(a), withTimeout(5_000) { restarted.paused.first { it.isNotEmpty() } })
            assertTrue(restarted.ready.value.isEmpty())
            restarted.retry(a)
            assertTrue(restarted.claim(a))
            assertEquals(result(a), restarted.process(a) { attempts++; result(a) })
            assertEquals(3, attempts)
            assertTrue(root.listFiles().orEmpty().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun committedCleanupRetryAfterRenameFailureAndRestartSkipsImporter() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val root = File(app.cacheDir, "external-cleanup-${UUID.randomUUID()}").apply { check(mkdir()) }
        try {
            val a = journal(root, 1)
            val b = journal(root, 2)
            val queue = ExternalImportQueue(app, root)
            withTimeout(5_000) { queue.ready.first { it.size == 2 } }
            val collision = File(root, a.directory.nameWithoutExtension + ".done").apply { check(mkdir()) }
            File(collision, "block-rename").writeText("non-empty")
            var imports = 0
            assertTrue(queue.claim(a))
            assertEquals(result(a), queue.process(a) { imports++; result(a) })
            assertTrue(File(a.directory, "committed").isFile)
            assertEquals(listOf(a), queue.paused.value)
            assertEquals(listOf(b), queue.ready.value)

            val restarted = ExternalImportQueue(app, root)
            withTimeout(5_000) { restarted.ready.first { it == listOf(b) } }
            assertEquals(listOf(a), restarted.paused.value)
            restarted.retry(a)
            assertEquals(listOf(b, a), restarted.ready.value)
            assertTrue(b.file(0).isFile)
            assertTrue(restarted.claim(b))
            assertEquals(result(b), restarted.process(b) { imports++; result(b) })
            assertTrue(restarted.claim(a))
            assertNull(restarted.process(a) { error("committed import must not run again") })
            assertEquals(2, imports)
            assertTrue(root.listFiles().orEmpty().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun journal(root: File, number: Int): StagedImport {
        val directory = File(root, "00${number}_${UUID.randomUUID()}.ready").apply { check(mkdir()) }
        File(directory, "request").writeText("IMAGE\n200\n1\n")
        File(directory, "0").writeText("staged bytes")
        return StagedImport(directory, "IMAGE", 200, 1)
    }

    private fun result(request: StagedImport) = ExternalImportResult(request.id, listOf("page"), true)

}
