package com.kitsunescan.core.data

import android.content.Context
import androidx.room.withTransaction
import com.kitsunescan.core.storage.ThumbnailStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.util.UUID

internal data class StorageReference(
    val pageId: String, val inputAssetId: String?, val outputAssetId: String?,
    val binaryReferenceAssetId: String?, val rgbReferenceAssetId: String?
)

internal data class DocumentUsage(
    val document: DocumentRow, val cover: PageRow?, val pages: Int,
    val assets: Set<String>, val thumbnails: Long, val bytes: Long
)

internal class StorageUsage(
    val rows: List<DocumentUsage>, private val sizes: Map<String, Long>,
    val models: Long, val total: Long
) {
    // A shared PDF belongs to each document that uses it, but only once to a selection.
    fun bytesFor(selection: Collection<DocumentUsage>): Long {
        val seen = hashSetOf<String>()
        return selection.sumOf { row ->
            row.thumbnails + row.assets.sumOf { if (seen.add(it)) sizes[it] ?: 0L else 0L }
        }
    }
    val documents = bytesFor(rows)
    val other = total - documents - models
}

internal suspend fun ScanData.storageUsage(context: Context) = withContext(Dispatchers.IO) {
    val dao = database.documents()
    val (docs, pages, references) = database.withTransaction {
        Triple(dao.savedForRestore(), dao.storagePages(), dao.storageReferences())
    }
    val byDocument = pages.groupBy { it.documentId }
    val byPage = references.groupBy { it.pageId }
    val root = File(context.filesDir, "scan-data")
    val assets = File(root, "assets")
    val models = File(root, "models")
    val thumbs = File(root, "thumbnails/v${ThumbnailStore.FORMAT_VERSION}")
    val sizes = mutableMapOf<String, Long>()
    val previews = mutableMapOf<String, Long>()
    var total = 0L
    var modelBytes = 0L
    // One pass over private data, including cache, databases and preferences. Never follow links.
    context.dataDir.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }.forEach { file ->
        ensureActive()
        if (Files.isSymbolicLink(file.toPath()) || !file.isFile) return@forEach
        val bytes = file.length()
        total += bytes
        val parent = file.parentFile ?: return@forEach
        when {
            parent == assets -> sizes[file.name] = bytes
            parent == models -> modelBytes += bytes
            parent.parentFile == thumbs && file.extension == "webp" ->
                previews[parent.name] = (previews[parent.name] ?: 0L) + bytes
        }
    }
    val rows = docs.map { doc ->
        val group = byDocument[doc.id].orEmpty()
        val ids = buildSet {
            group.forEach { page ->
                add(page.sourceAssetId)
                byPage[page.id].orEmpty().forEach { ref ->
                    addAll(listOfNotNull(ref.inputAssetId, ref.outputAssetId,
                        ref.binaryReferenceAssetId, ref.rgbReferenceAssetId))
                }
            }
        }
        val thumbnails = group.sumOf { previews[it.id] ?: 0L }
        DocumentUsage(doc, group.firstOrNull(), group.size, ids, thumbnails,
            thumbnails + ids.sumOf { sizes[it] ?: 0L })
    }
    StorageUsage(rows, sizes, modelBytes, total)
}

private val pdfTemp = Regex("""(?:print-|calibration-)\d+\.pdf|\.ks-pdf-\d+\.tmp""")
private val aiTemp = Regex("""local-(?:restoration|recomposition)-\d+\.png""")

internal fun recoverStorageTemps(cache: File, processStart: Long, now: Long) {
    fun removeOld(dir: File, pattern: Regex) {
        if (Files.isSymbolicLink(dir.toPath())) return
        dir.listFiles()?.forEach { file ->
            if (pattern.matches(file.name) && !Files.isSymbolicLink(file.toPath()) &&
                file.isFile && file.lastModified() in 1L until processStart) file.delete()
        }
    }
    removeOld(cache, pdfTemp)
    removeOld(File(cache, "restoration-engine"), aiTemp)
    val exports = File(cache, "exports")
    if (Files.isSymbolicLink(exports.toPath())) return
    val cutoff = minOf(processStart, now - 86_400_000L)
    exports.listFiles()?.forEach { dir ->
        if (runCatching { UUID.fromString(dir.name).toString() }.getOrNull() == dir.name &&
            !Files.isSymbolicLink(dir.toPath()) && dir.isDirectory && dir.lastModified() in 1L until cutoff) {
            // Export folders are flat. Never recurse into unknown subdirectories.
            dir.listFiles()?.filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }?.forEach { it.delete() }
            dir.delete()
        }
    }
}
