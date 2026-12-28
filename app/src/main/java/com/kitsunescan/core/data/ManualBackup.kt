package com.kitsunescan.core.data

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.*
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

private const val SETTINGS_LIMIT = 8L * 1024 * 1024
private const val GRAPH_LIMIT = 512L * 1024 * 1024
private const val MANIFEST = "kitsunescan-v1.json"
private const val SETTINGS = "settings.json"
private const val GRAPH = "documents.bin"

private fun InputStream.transferChecked(out: OutputStream, limit: Long): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65536)
    var count = 0L
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        count += n
        require(count <= limit)
        digest.update(buffer, 0, n)
        out.write(buffer, 0, n)
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

/** Call on IO. No Room lock is held during provider access or large asset transfers. */
internal enum class RestoreMode { APPEND, REPLACE }

internal class ManualBackup(
    private val context: Context,
    private val db: ScanDatabase,
    private val root: File = File(context.filesDir, "scan-data"),
    private val repository: DocumentRepository = DocumentRepository(db),
    private val progress: (Int, Int) -> Unit = { _, _ -> }
) {
    private val preferences = BackupSettings(context)
    private val assets = File(root, "assets")

    private fun workspace(): File {
        val base = File(root, "backup-work")
        check(base.isDirectory || base.mkdirs())
        return Files.createTempDirectory(base.toPath(), "job").toFile()
    }

    suspend fun export(full: Boolean, target: OutputStream) {
        if (full) assetExportLock.withLock { writeArchive(true, target) }
        else writeArchive(false, target)
    }

    private suspend fun writeArchive(full: Boolean, target: OutputStream) {
        val dir = workspace()
        try {
            val metadata = File(dir, GRAPH)
            val graph = BackupGraph(metadata)
            if (full) {
                db.withTransaction { writeGraph(db.openHelper.writableDatabase, metadata) }
                require(metadata.length() <= GRAPH_LIMIT)
                graph.inspect()
            }
            val settings = preferences.capture(graph.documents).toString().toByteArray()
            val manifest = JSONObject().put("format", "KitsuneScan/1").put("full", full)
                .put("settings", settings.inputStream().transferChecked(OutputStream.nullOutputStream(), SETTINGS_LIMIT))
            if (full) manifest.put("documents", metadata.inputStream().use {
                it.transferChecked(OutputStream.nullOutputStream(), GRAPH_LIMIT)
            })
            ZipOutputStream(target.buffered()).use { zip ->
                fun entry(name: String, body: () -> Unit) {
                    zip.putNextEntry(ZipEntry(name))
                    body()
                    zip.closeEntry()
                }
                entry(MANIFEST) { zip.write(manifest.toString().toByteArray()) }
                entry(SETTINGS) { zip.write(settings) }
                if (full) entry(GRAPH) { metadata.inputStream().use { it.copyTo(zip) } }
                zip.setLevel(0)
                graph.assets.entries.forEachIndexed { index, (id, asset) ->
                    entry("assets/$id") {
                        val source = File(assets, id)
                        check(source.length() == asset.size)
                        check(source.inputStream().use { it.transferChecked(zip, asset.size) } == asset.hash)
                    }
                    progress(index + 1, graph.assets.size)
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /** A private copy binds confirmation to the exact bytes verified, even for a remote provider. */
    suspend fun prepare(input: InputStream): Pending {
        val dir = workspace()
        try {
            val archive = File(dir, "incoming.zip")
            archive.outputStream().use { input.copyTo(it, 65536) }
            val metadata = File(dir, GRAPH)
            val graph = BackupGraph(metadata)
            val pending = ZipFile(archive).use { zip ->
                fun read(name: String, limit: Long, output: OutputStream): String {
                    val entry = requireNotNull(zip.getEntry(name))
                    require(entry.size in 0..limit)
                    return zip.getInputStream(entry).use { it.transferChecked(output, limit) }
                }
                val buffer = ByteArrayOutputStream()
                read(MANIFEST, 4096, buffer)
                val manifest = JSONObject(buffer.toString("UTF-8"))
                require(manifest.getString("format") == "KitsuneScan/1")
                val full = manifest.getBoolean("full")
                buffer.reset()
                require(read(SETTINGS, SETTINGS_LIMIT, buffer) == manifest.getString("settings"))
                val settings = JSONObject(buffer.toString("UTF-8"))
                if (full) {
                    metadata.outputStream().use {
                        require(read(GRAPH, GRAPH_LIMIT, it) == manifest.getString("documents"))
                    }
                    graph.inspect()
                }
                preferences.validate(settings, graph.documents)
                require(zip.size() == graph.assets.size + if (full) 3 else 2)
                graph.assets.entries.forEachIndexed { index, (id, asset) ->
                    val staged = File(dir, graph.ids.getValue(id))
                    staged.outputStream().use {
                        require(read("assets/$id", asset.size, it) == asset.hash)
                    }
                    require(staged.length() == asset.size)
                    progress(index + 1, graph.assets.size)
                }
                Pending(dir, full, graph, settings, if (full) db.documents().savedForRestore() else emptyList())
            }
            check(archive.delete())
            return pending
        } catch (e: Throwable) {
            dir.deleteRecursively()
            throw e
        }
    }

    // The IDs are freshly generated locally by BackupGraph, never archive paths.
    // Commit the entire journal before the first move, outside the graph transaction.
    internal suspend fun reserveDestinations(ids: List<String>) {
        check(assets.isDirectory || assets.mkdirs())
        check(!Files.isSymbolicLink(assets.toPath()))
        for (id in ids) {
            require(java.util.UUID.fromString(id).toString() == id)
            check(Files.notExists(File(assets, id).toPath(), LinkOption.NOFOLLOW_LINKS))
        }
        val now = System.currentTimeMillis()
        db.withTransaction {
            for (batch in ids.chunked(500)) {
                db.assets().reserveRestore(batch.map { AssetRow(it, "RESTORE", "RESTORE_PENDING", createdAt = now) })
            }
        }
    }

    inner class Pending(
        private val dir: File,
        val full: Boolean,
        private val graph: BackupGraph,
        private val settings: JSONObject,
        private val originals: List<DocumentRow>
    ) : Closeable {
        val localCount get() = originals.size
        val count get() = graph.documents.size
        val language get() = settings.getString("language")

        suspend fun install(mode: RestoreMode = RestoreMode.APPEND): List<Pair<String, String>> = withContext(NonCancellable) {
            var removedPages = emptySet<String>()
            var reserved = emptyList<String>()
            var rollback: (() -> Unit)? = null
            try {
                require(full || mode == RestoreMode.APPEND)
                if (full) {
                    val ids = graph.assets.keys.map { graph.ids.getValue(it) }
                    reserveDestinations(ids)
                    reserved = ids
                    for (id in ids) {
                        Files.move(File(dir, id).toPath(), File(assets, id).toPath())
                    }
                    db.withTransaction {
                        val replaced: Set<String> = if (mode == RestoreMode.REPLACE) {
                            if (db.documents().savedForRestore() != originals ||
                                db.imports().pending().isNotEmpty() || db.jobs().activeJobs().isNotEmpty()
                            ) throw EditConflictException()
                            originals.mapTo(mutableSetOf()) { it.id }
                        } else emptySet()
                        if (replaced.isNotEmpty()) {
                            removedPages = repository.deleteDocumentsInTransaction(replaced)
                        }
                        // Restore READY rows and retire their reservations atomically.
                        for (batch in ids.chunked(500)) {
                            check(db.assets().consumeRestoreReservations(batch) == batch.size)
                        }
                        graph.insert(db.openHelper.writableDatabase)
                        rollback = preferences.install(settings, graph.ids, replaced)
                    }
                } else preferences.install(settings, emptyMap())
            } catch (e: Throwable) {
                rollback?.invoke()
                if (reserved.isNotEmpty()) try {
                    for (batch in reserved.chunked(500)) db.assets().abandonRestore(batch)
                    repository.requestAssetCleanup()
                } catch (cleanup: Exception) {
                    // Remaining reservations are retried at cold start.
                    e.addSuppressed(cleanup)
                }
                throw e
            } finally {
                close()
            }
            runCatching { repository.notifyPagesDeleted(removedPages) }
            graph.heads
        }

        override fun close() { dir.deleteRecursively() }
    }
}
