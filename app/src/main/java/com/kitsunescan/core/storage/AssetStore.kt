package com.kitsunescan.core.storage

import androidx.room.withTransaction
import com.kitsunescan.core.data.AssetRow
import com.kitsunescan.core.data.PendingImportRow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlin.coroutines.coroutineContext
import com.kitsunescan.core.data.ScanDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

/**
 * One owner in the application process. Journal entries precede any file creation.
 * Staging and final paths are on the same private filesystem. Unknown assets are
 * retained. Binary references exclusively owned by restoration rows can be reclaimed.
 */
class AssetStore internal constructor(private val db: ScanDatabase, private val root: File) {
    private val lock = Mutex()
    private val dao = db.assets()
    private val staging = File(root, "staging")
    private val assets = File(root, "assets")

    private fun ensureDirectories() {
        check(staging.isDirectory || staging.mkdirs())
        check(assets.isDirectory || assets.mkdirs())
    }

    private fun path(directory: File, id: String): File {
        require(UUID.fromString(id).toString() == id)
        return File(directory, id)
    }

    private fun stage(id: String) = path(staging, id)
    private fun finalFile(id: String) = path(assets, id)

    /** The caller owns the source stream; it is closed here even on failure. */
    suspend fun ingest(kind: String, open: () -> InputStream): AssetRow =
        ingestInternal(kind, null, 300, open)

    internal suspend fun ingestForDocument(kind: String, documentId: String, dpi: Int,
        id: String = UUID.randomUUID().toString(), retryWrite: Boolean = false, open: () -> InputStream
    ): AssetRow = ingestInternal(kind, documentId, dpi, open, id, retryWrite)

    private suspend fun ingestInternal(kind: String, documentId: String?, dpi: Int, open: () -> InputStream,
        id: String = UUID.randomUUID().toString(), retryWrite: Boolean = false
    ): AssetRow = withContext(Dispatchers.IO) {
            lock.withLock {
                ensureDirectories()
                require(kind in setOf("IMAGE", "PDF", "RESTORATION", "BINARY_REFERENCE", "RGB_REFERENCE"))
                db.withTransaction {
                    val now = System.currentTimeMillis()
                    dao.insert(AssetRow(id, kind, "WRITING", createdAt = now))
                    if (documentId != null) db.imports().insert(PendingImportRow(id, documentId, dpi, now))
                }
                val temp = stage(id)
                val digest = MessageDigest.getInstance("SHA-256")
                var size = 0L
                try {
                open().use { input ->
                    FileOutputStream(temp).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            output.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            size += count
                            require(size <= 512L * 1024 * 1024) { "Asset exceeds 512 MiB" }
                        }
                        require(size > 0) { "Empty asset" }
                        output.fd.sync()
                    }
                }
                val hash = digest.digest().hex()
                check(dao.prepare(id, size, hash) == 1)
                publish(temp, finalFile(id))
                check(dao.ready(id) == 1)
                checkNotNull(dao.get(id))
                } catch (failure: Throwable) {
                    // Only unvalidated writes are abandoned. PREPARED remains recoverable.
                    withContext(NonCancellable) {
                        try {
                            if (dao.get(id)?.state == "WRITING") {
                                db.withTransaction {
                                    val resumable = retryWrite && failure !is IllegalArgumentException
                                    val reason = if (resumable) INTERRUPTED_WRITE else "Asset write interrupted or failed"
                                    dao.broken(id, reason)
                                    if (documentId != null && !resumable) db.imports().fail(id, reason)
                                }
                                if (temp.exists()) temp.delete()
                            }
                        } catch (cleanupFailure: Exception) { failure.addSuppressed(cleanupFailure) }
                    }
                    throw failure
                }
            }
        }

    private fun publish(from: File, to: File) {
        check(!to.exists()) { "Refusing to overwrite an existing asset" }
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun matches(file: File, row: AssetRow): Boolean {
        if (!file.isFile || file.length() != row.byteCount) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest().hex() == row.sha256
    }

    /** Run before enabling document operations, and after interrupted writes. */
    suspend fun recover(): Unit = withContext(Dispatchers.IO) {
        lock.withLock {
            ensureDirectories()
            for (id in dao.orphanedBrushReferences()) deleteUnreferencedBrushReference(id)
            for (row in dao.recoverable()) {
                val final = finalFile(row.id)
                when (row.state) {
                    "WRITING" -> {
                        // No validated hash was committed. Never promote this data.
                        discardInterruptedWrite(row.id)
                    }
                    "PREPARED" -> recoverPrepared(row)
                    "READY" -> if (!final.isFile || final.length() != row.byteCount) {
                        dao.broken(row.id, "Committed file missing or wrong size")
                    }
                }
            }
        }
    }

    internal suspend fun recoverExternalWrite(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val asset = dao.get(id) ?: return@withLock
            when (asset.state) {
                "PREPARED" -> recoverPrepared(asset)
                "WRITING" -> discardInterruptedWrite(id)
                else -> Unit
            }
        }
    }

    private suspend fun discardInterruptedWrite(id: String) {
        Files.deleteIfExists(stage(id).toPath())
        dao.broken(id, INTERRUPTED_WRITE)
    }

    private suspend fun recoverPrepared(row: AssetRow) {
        val temp = stage(row.id)
        val final = finalFile(row.id)
        when {
            final.exists() && matches(final, row) -> {
                check(dao.ready(row.id) == 1)
                if (temp.exists()) Files.delete(temp.toPath())
            }
            !final.exists() && matches(temp, row) -> {
                publish(temp, final)
                check(dao.ready(row.id) == 1)
            }
            else -> dao.broken(row.id, "Prepared file missing or invalid")
        }
    }

    /** Restricted to a staged external request's own failed reservation. */
    internal suspend fun resetInterruptedImport(id: String, documentId: String): Boolean =
        withContext(Dispatchers.IO) {
            lock.withLock {
                db.withTransaction {
                    val pending = db.imports().get(id)
                    if (pending?.documentId != documentId || dao.get(id)?.error != INTERRUPTED_WRITE ||
                        dao.hasSourcePages(id)) return@withTransaction false
                    check(!finalFile(id).exists())
                    Files.deleteIfExists(stage(id).toPath())
                    check(db.imports().complete(id) == 1)
                    check(dao.removeBrokenImport(id) == 1)
                    true
                }
            }
        }

    /** Terminal local imports and old failures whose external replay journal has retired. */
    internal suspend fun retireFailedImport(id: String, documentId: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            db.withTransaction {
                val pending = db.imports().get(id) ?: return@withTransaction
                if (pending.documentId != documentId || pending.error == null) return@withTransaction
                check(db.imports().complete(id) == 1)
                // Roll back the reservation too if references remain or unlink fails.
                check(dao.removeFailedSource(id) == 1)
                for (file in listOf(stage(id), finalFile(id))) {
                    check(!file.isDirectory)
                    Files.deleteIfExists(file.toPath())
                }
            }
        }
    }

    /** Preserve the failure record while removing only its unpublished bytes. */
    internal suspend fun discardFailedImportBytes(id: String, documentId: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val pending = db.imports().get(id)
            if (pending?.documentId == documentId && pending.error != null && !dao.hasSourcePages(id)) {
                dao.broken(id, pending.error)
                Files.deleteIfExists(stage(id).toPath())
                Files.deleteIfExists(finalFile(id).toPath())
            }
        }
    }

    /** Only call for explicitly owned, unpublished candidate assets; never sweep unknown files. */
    internal suspend fun discardRestoration(id: String) = withContext(Dispatchers.IO + NonCancellable) {
        lock.withLock {
            db.withTransaction {
                if (dao.removeUnreferencedRestoration(id) == 1) {
                    Files.deleteIfExists(stage(id).toPath())
                    Files.deleteIfExists(finalFile(id).toPath())
                }
            }
        }
    }

    internal suspend fun discardBrushReference(id: String) = withContext(Dispatchers.IO + NonCancellable) {
        lock.withLock { deleteUnreferencedBrushReference(id) }
    }

    private suspend fun deleteUnreferencedBrushReference(id: String) {
        // Keep the row until file removal succeeds. The DB transaction prevents a concurrent
        // finalization from binding the reference while it is being discarded.
        db.withTransaction {
            if (dao.removeUnreferencedBrushReference(id) == 1) {
                Files.deleteIfExists(stage(id).toPath())
                Files.deleteIfExists(finalFile(id).toPath())
            }
        }
    }

    // GC_PENDING was committed before unlink. A crash or rollback leaves a retryable
    // marker, never a READY row pointing to a file removed by an aborted user edit.
    internal suspend fun collectGarbage(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            db.withTransaction {
                if (dao.removeGarbage(id) == 1) {
                    val file = finalFile(id)
                    check(!file.isDirectory)
                    Files.deleteIfExists(file.toPath())
                }
            }
        }
    }

    /** Internal readers only: immutable private file, verified before decoding. */
    internal suspend fun verifiedFile(id: String): File = withContext(Dispatchers.IO) {
        lock.withLock {
            val row = checkNotNull(dao.get(id))
            check(row.state == "READY")
            val file = finalFile(id)
            if (!matches(file, row)) {
                dao.broken(id, "Asset checksum mismatch")
                error("Asset checksum mismatch")
            }
            file
        }
    }

    /** Integrity-check on use; does not expose mutable storage to the UI. */
    suspend fun openVerified(id: String): InputStream = withContext(Dispatchers.IO) {
        lock.withLock {
            val row = checkNotNull(dao.get(id))
            check(row.state == "READY")
            val file = finalFile(id)
            if (!matches(file, row)) {
                dao.broken(id, "Asset checksum mismatch")
                error("Asset checksum mismatch")
            }
            file.inputStream()
        }
    }
    private companion object {
        const val INTERRUPTED_WRITE = "Interrupted before validation"
    }
}
