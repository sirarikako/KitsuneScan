package com.kitsunescan.feature.output

import java.io.File
import java.util.UUID

internal const val SHARE_INCOMPLETE = ".share-incomplete"

private val unsafeOutputCharacters = Regex("[^\\p{L}\\p{N}._-]")

internal fun safeOutputName(name: String): String =
    name.replace(unsafeOutputCharacters, "_").take(64).ifBlank { "KitsuneScan" }

internal fun pageImageName(documentName: String, pageNumber: Int, documentPageCount: Int): String {
    val width = if (documentPageCount > 999) 4 else 3
    return "${safeOutputName(documentName)}_${pageNumber.toString().padStart(width, '0')}.png"
}

/** Keep handed-off files available to recipient apps for 24 hours. */
internal fun createExportFolder(cache: File): File {
    val exports = File(cache, "exports")
    check(exports.isDirectory || exports.mkdirs() || exports.isDirectory)
    val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
    exports.listFiles()?.filter { it.isDirectory && it.lastModified() < cutoff }
        ?.forEach { it.deleteRecursively() }
    return File(exports, UUID.randomUUID().toString()).also { check(it.mkdirs()) }
}

/** A process restart can leave an unfinished shared file; completed handoffs keep their TTL. */
internal fun removeInterruptedShareExports(cache: File) {
    File(cache, "exports").listFiles()?.filter { it.isDirectory && File(it, SHARE_INCOMPLETE).isFile }
        ?.forEach { check(it.deleteRecursively()) }
}

private var recoveredShareExports = false

@Synchronized
internal fun recoverShareExportsOnce(cache: File) {
    if (recoveredShareExports) return
    removeInterruptedShareExports(cache)
    recoveredShareExports = true
}
