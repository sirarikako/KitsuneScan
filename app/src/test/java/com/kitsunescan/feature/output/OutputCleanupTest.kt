package com.kitsunescan.feature.output

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OutputCleanupTest {
    @get:Rule val root = TemporaryFolder()

    @Test fun cancelledJobPublishesIdleAfterFileAndShareFolderCleanup() = runBlocking {
        val caller = Thread.currentThread()
        for (directory in listOf(false, true)) {
            val target = if (directory) root.newFolder().also {
                File(it, "partial.pdf").writeText("partial")
            } else root.newFile()
            var busy = true
            val task = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    finishOutputTask(target, directory) {
                        assertEquals(caller, Thread.currentThread())
                        assertFalse(target.exists())
                        busy = false
                    }
                }
            }
            task.cancelAndJoin()
            assertTrue(task.isCancelled)
            assertFalse(busy)
        }
    }
}
