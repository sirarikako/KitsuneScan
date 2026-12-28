package com.kitsunescan.core.data

import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class StorageUsageTest {
    @Test fun sharedPdfCountsOnceForSelectionAndTotal() {
        fun row(id: String) = DocumentUsage(DocumentRow(id, id, 0, 0), null, 2,
            setOf("pdf", id), 3L, 113L)
        val rows = listOf(row("a"), row("b"))
        val usage = StorageUsage(rows, mapOf("pdf" to 100L, "a" to 10L, "b" to 10L), 40L, 200L)
        assertEquals(113L, usage.bytesFor(rows.take(1)))
        assertEquals(126L, usage.documents)
        assertEquals(34L, usage.other)
        assertEquals(0L, usage.bytesFor(emptyList()))
    }

    @Test fun recoveryOnlyRemovesRecognizedOldTempsAndExpiredExports() {
        val cache = Files.createTempDirectory("storage").toFile()
        try {
            val now = 1_800_000_000_000L
            val start = now - 60_000L
            fun temp(name: String, time: Long = start - 1000L) = File(cache, name).apply {
                parentFile.mkdirs()
                writeText("test")
                check(setLastModified(time))
            }
            fun share(age: Long) = temp("exports/${UUID.randomUUID()}/file.pdf").apply {
                check(parentFile.setLastModified(now - age))
            }
            val gone = listOf(temp("print-1.pdf"), temp("calibration-2.pdf"), temp(".ks-pdf-123.tmp"),
                temp("restoration-engine/local-restoration-3.png"),
                temp("restoration-engine/local-recomposition-4.png"), share(86_401_000L))
            val kept = listOf(temp("print-1.png"), temp("print-3.pdf", start),
                temp("restoration-engine/local-restoration-4.png", now),
                temp("restoration-engine/model.bin"), temp("print-user.pdf"), share(86_400_000L))
            repeat(2) { recoverStorageTemps(cache, start, now) }
            gone.forEach { assertFalse(it.name, it.exists()) }
            kept.forEach { assertTrue(it.name, it.exists()) }
        } finally {
            cache.deleteRecursively()
        }
    }
}
