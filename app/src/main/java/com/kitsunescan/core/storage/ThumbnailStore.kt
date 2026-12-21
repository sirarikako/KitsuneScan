package com.kitsunescan.core.storage

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Private persistent storage for regenerable page thumbnails:
 * `thumbnails/v{FORMAT_VERSION}/{pageId}/{revisionId}.webp`.
 *
 * Writes go through a unique temporary file in the same directory and publish atomically.
 * Callers retain ownership of any [Bitmap] passed to [write]; this store never recycles it.
 */
internal class ThumbnailStore(
    private val root: File,
    internal val formatVersion: Int = FORMAT_VERSION,
    private val quality: Int = WEBP_QUALITY,
    private val encoder: ThumbnailEncoder = AndroidWebpThumbnailEncoder,
    private val decoder: ThumbnailDecoder = AndroidBitmapThumbnailDecoder
) {
    private val versionDirName = "v$formatVersion"
    private val versionDir = File(root, versionDirName)
    private val activeTempFiles = ConcurrentHashMap.newKeySet<File>()

    init {
        require(formatVersion > 0)
        require(quality in 1..100)
    }

    internal sealed class ReadResult {
        data class Hit(val bitmap: Bitmap) : ReadResult()
        data object Miss : ReadResult()
        data class Invalid(val reason: String) : ReadResult()
    }

    internal interface ThumbnailEncoder {
        fun encode(bitmap: Bitmap, quality: Int, output: FileOutputStream): Boolean
    }

    internal interface ThumbnailDecoder {
        fun decode(file: File): Bitmap?
    }

    internal fun fileFor(pageId: String, revisionId: String): File =
        File(pageDir(pageId), "${validateUuid(revisionId)}$WEBP_EXTENSION")

    internal fun pageDir(pageId: String): File = File(versionDir, validateUuid(pageId))

    internal fun exists(pageId: String, revisionId: String): Boolean {
        val file = runCatching { fileFor(pageId, revisionId) }.getOrNull() ?: return false
        return file.isFile && file.length() > 0L
    }

    /**
     * Decode and validate a persisted thumbnail against expected pixel dimensions.
     * Invalid or corrupt files are deleted safely before returning [ReadResult.Invalid].
     */
    suspend fun read(
        pageId: String,
        revisionId: String,
        expectedWidth: Int,
        expectedHeight: Int
    ): ReadResult = withContext(Dispatchers.IO) {
        require(expectedWidth > 0 && expectedHeight > 0)
        val file = fileFor(pageId, revisionId)
        if (!file.isFile) return@withContext ReadResult.Miss
        val size = file.length()
        if (size <= 0L) {
            deleteQuietly(file)
            return@withContext ReadResult.Invalid("Empty thumbnail file")
        }
        val bitmap = try {
            decoder.decode(file)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            deleteQuietly(file)
            return@withContext ReadResult.Invalid("Decode failed: ${e.message ?: e.javaClass.simpleName}")
        }
        if (bitmap == null) {
            deleteQuietly(file)
            return@withContext ReadResult.Invalid("Decoder returned null")
        }
        if (bitmap.width != expectedWidth || bitmap.height != expectedHeight) {
            bitmap.recycle()
            deleteQuietly(file)
            return@withContext ReadResult.Invalid(
                "Dimension mismatch: expected ${expectedWidth}x${expectedHeight}"
            )
        }
        ReadResult.Hit(bitmap)
    }

    /**
     * Encode [bitmap] to a temporary file and atomically publish it to `{pageId}/{revisionId}.webp`.
     *
     * [beforePublish] is invoked immediately before the atomic rename so the caller can re-verify
     * that the page still exists and [revisionId] is still the current committed head.
     * Returns `true` if published, `false` if aborted by [beforePublish] or if write failed.
     */
    suspend fun write(
        pageId: String,
        revisionId: String,
        bitmap: Bitmap,
        beforePublish: suspend () -> Boolean = { true }
    ): WriteOutcome = withContext(Dispatchers.IO) {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return@withContext WriteOutcome.Failed("Invalid bitmap")
        }
        val validPageId = validateUuid(pageId)
        val validRevisionId = validateUuid(revisionId)
        val dir = File(versionDir, validPageId)
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            return@withContext WriteOutcome.Failed("Unable to create thumbnail directory")
        }
        val target = File(dir, "$validRevisionId$WEBP_EXTENSION")
        val temp = File(dir, ".$validRevisionId.${UUID.randomUUID()}$TEMP_EXTENSION")
        activeTempFiles.add(temp)
        var published = false
        try {
            val encoded = FileOutputStream(temp).use { out ->
                val ok = encoder.encode(bitmap, quality, out)
                if (ok) out.flush()
                ok
            }
            if (!encoded || !temp.isFile || temp.length() <= 0L) {
                return@withContext WriteOutcome.Failed("WebP compression produced empty output")
            }
            if (!beforePublish()) {
                return@withContext WriteOutcome.Aborted
            }
            atomicPublish(temp, target)
            published = true
            WriteOutcome.Published(target.length())
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            WriteOutcome.Failed(e.message ?: e.javaClass.simpleName)
        } catch (e: SecurityException) {
            WriteOutcome.Failed(e.message ?: e.javaClass.simpleName)
        } catch (e: RuntimeException) {
            WriteOutcome.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            withContext(NonCancellable) {
                if (temp.exists()) deleteQuietly(temp)
                activeTempFiles.remove(temp)
                if (!published && dir.listFiles()?.isEmpty() == true) {
                    deleteQuietly(dir)
                }
            }
        }
    }

    internal sealed class WriteOutcome {
        data class Published(val byteCount: Long) : WriteOutcome()
        data object Aborted : WriteOutcome()
        data class Failed(val reason: String) : WriteOutcome()
    }

    /** Remove obsolete revision thumbnails for [pageId], preserving [keepRevisionId] and active writes. */
    suspend fun pruneSuperseded(pageId: String, keepRevisionId: String) = withContext(Dispatchers.IO) {
        val dir = pageDir(pageId)
        if (!dir.isDirectory) return@withContext
        val keepName = "${validateUuid(keepRevisionId)}$WEBP_EXTENSION"
        dir.listFiles()?.forEach { child ->
            if (child.isFile && child.name.endsWith(WEBP_EXTENSION) && child.name != keepName) {
                deleteQuietly(child)
            }
        }
    }

    /** Delete all persisted thumbnails for a permanently deleted page. */
    suspend fun deletePage(pageId: String) = withContext(Dispatchers.IO) {
        val dir = runCatching { pageDir(pageId) }.getOrNull() ?: return@withContext
        if (dir.exists()) deleteRecursivelyQuietly(dir)
    }

    /** Delete format directories from older/other schema versions (e.g. `v0` when current is `v1`). */
    suspend fun cleanupObsoleteFormatVersions(): Int = withContext(Dispatchers.IO) {
        if (!root.isDirectory) return@withContext 0
        var removed = 0
        root.listFiles()?.forEach { child ->
            if (child.isDirectory && VERSION_DIR_REGEX.matches(child.name) && child.name != versionDirName) {
                if (deleteRecursivelyQuietly(child)) removed++
            }
        }
        removed
    }

    /**
     * List page directory names currently present under `v{FORMAT_VERSION}`.
     * Callers should verify deletion eligibility under per-page locks before removing orphans.
     */
    suspend fun storedPageIds(): List<String> = withContext(Dispatchers.IO) {
        if (!versionDir.isDirectory) return@withContext emptyList()
        versionDir.listFiles()
            ?.filter { it.isDirectory }
            ?.map { it.name }
            .orEmpty()
    }

    /** Remove any leftover `.tmp` files inside [pageId]'s directory that are not actively being written. */
    suspend fun cleanupStaleTempFilesForPage(pageId: String): Int = withContext(Dispatchers.IO) {
        val dir = runCatching { pageDir(pageId) }.getOrNull() ?: return@withContext 0
        if (!dir.isDirectory) return@withContext 0
        var removed = 0
        dir.listFiles()?.forEach { child ->
            if (child.isFile && child.name.endsWith(TEMP_EXTENSION) && child !in activeTempFiles) {
                if (deleteQuietly(child)) removed++
            }
        }
        if (dir.listFiles()?.isEmpty() == true) {
            deleteQuietly(dir)
        }
        removed
    }

    /** Cheaply check whether [pageId]'s directory has any stale `.tmp`, superseded `.webp`, or is empty. */
    suspend fun needsPageCleanup(pageId: String, expectedRevisionId: String): Boolean = withContext(Dispatchers.IO) {
        val dir = runCatching { pageDir(pageId) }.getOrNull() ?: return@withContext false
        if (!dir.isDirectory) return@withContext false
        val files = dir.listFiles() ?: return@withContext false
        if (files.isEmpty()) return@withContext true
        val keepName = "${validateUuid(expectedRevisionId)}$WEBP_EXTENSION"
        files.any { child ->
            child.isFile && (
                (child.name.endsWith(TEMP_EXTENSION) && child !in activeTempFiles) ||
                    (child.name.endsWith(WEBP_EXTENSION) && child.name != keepName)
                )
        }
    }

    /** Compute total WebP bytes and file count under the current format version (for diagnostics/tests). */
    suspend fun diskUsage(): DiskUsage = withContext(Dispatchers.IO) {
        if (!versionDir.isDirectory) return@withContext DiskUsage(0, 0L)
        var count = 0
        var bytes = 0L
        versionDir.listFiles()?.forEach { pageDir ->
            if (!pageDir.isDirectory) return@forEach
            pageDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.endsWith(WEBP_EXTENSION)) {
                    count++
                    bytes += file.length()
                }
            }
        }
        DiskUsage(count, bytes)
    }

    internal data class DiskUsage(val fileCount: Int, val totalBytes: Long) {
        val averageBytes: Long get() = if (fileCount == 0) 0L else totalBytes / fileCount
    }

    private fun atomicPublish(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun validateUuid(id: String): String {
        require(UUID.fromString(id).toString() == id) { "Invalid thumbnail identifier" }
        return id
    }

    private fun deleteQuietly(file: File): Boolean = runCatching { Files.deleteIfExists(file.toPath()) }.getOrDefault(false)

    private fun deleteRecursivelyQuietly(dir: File): Boolean = runCatching {
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) deleteRecursivelyQuietly(child) else deleteQuietly(child)
        }
        deleteQuietly(dir)
    }.getOrDefault(false)

    internal object AndroidWebpThumbnailEncoder : ThumbnailEncoder {
        override fun encode(bitmap: Bitmap, quality: Int, output: FileOutputStream): Boolean =
            bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, quality, output)
    }

    internal object AndroidBitmapThumbnailDecoder : ThumbnailDecoder {
        override fun decode(file: File): Bitmap? = BitmapFactory.decodeFile(
            file.path,
            BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
                inMutable = false
            }
        )
    }

    internal companion object {
        const val FORMAT_VERSION = 1
        const val MAX_EDGE = 512
        const val WEBP_QUALITY = 85
        const val WEBP_EXTENSION = ".webp"
        const val TEMP_EXTENSION = ".tmp"
        private val VERSION_DIR_REGEX = Regex("^v\\d+$")
    }
}
