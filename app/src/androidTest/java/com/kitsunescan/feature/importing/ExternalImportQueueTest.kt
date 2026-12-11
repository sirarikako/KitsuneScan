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
}
