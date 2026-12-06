package com.kitsunescan.core.data

import androidx.room.withTransaction
import com.kitsunescan.engine.ai.LocalModelDescriptor
import com.kitsunescan.engine.ai.ModelReference
import com.kitsunescan.restoration.ModelValidationFailure
import com.kitsunescan.restoration.ModelValidationResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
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
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

enum class ModelImportFailure {
    EMPTY_OR_TOO_LARGE,
    DUPLICATE,
    SESSION_LOAD_FAILED,
    INCOMPATIBLE_CONTRACT,
    IO_ERROR
}

class ModelImportException(
    val failure: ModelImportFailure,
    message: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause)

/**
 * Manages locally imported ONNX model packages: validates integrity and STRnet2 tensor
 * contract in staging before atomic promotion; failures never disturb existing models,
 * and deletion never removes historical restoration outputs.
 */
class ModelRepository internal constructor(
    private val db: ScanDatabase,
    private val modelsDir: File,
    private val onDefaultModelChanged: suspend () -> Unit = {},
    private val validator: suspend (LocalModelDescriptor) -> ModelValidationResult
) {
    private val dao = db.models()
    private val stagingDir = File(modelsDir, ".staging")
    private val lock = Mutex()

    fun observeModels(): Flow<List<ModelPackageRow>> = dao.observeAll()

    suspend fun listModels(): List<ModelPackageRow> = withContext(Dispatchers.IO) {
        dao.all()
    }

    suspend fun defaultModel(): ModelPackageRow? = withContext(Dispatchers.IO) {
        dao.defaultModel()
    }

    suspend fun modelById(id: String): ModelPackageRow? = withContext(Dispatchers.IO) {
        dao.get(id)
    }

    fun modelFile(row: ModelPackageRow): File = File(modelsDir, row.fileName)

    suspend fun recoverStaging(): Unit = withContext(Dispatchers.IO) {
        lock.withLock {
            modelsDir.mkdirs()
            if (stagingDir.isDirectory) {
                stagingDir.listFiles()?.forEach { it.deleteRecursively() }
            }
            val registered = dao.all().mapTo(HashSet()) { it.fileName }
            modelsDir.listFiles()?.forEach { entry ->
                if (entry.isFile && entry.name.endsWith(".onnx", ignoreCase = true) && entry.name !in registered) {
                    entry.delete()
                }
            }
        }
    }

    /**
     * Imports a user-selected ONNX file: copies to staging, computes SHA-256, auto-detects
     * compatible STRnet2 tile size (512 or 256) via engine validation, and commits atomically.
     */
    suspend fun importModel(
        rawDisplayName: String,
        open: () -> InputStream
    ): ModelPackageRow = withContext(Dispatchers.IO) {
        lock.withLock {
            modelsDir.mkdirs()
            stagingDir.mkdirs()
            val id = UUID.randomUUID().toString()
            val staged = File(stagingDir, "import-$id.pending")
            val targetName = "$id.onnx"
            val target = File(modelsDir, targetName)
            var moved = false
            try {
                val (byteCount, sha256) = try {
                    copyAndHash(open, staged)
                } catch (e: ModelImportException) {
                    throw e
                } catch (e: Exception) {
                    throw ModelImportException(ModelImportFailure.IO_ERROR, e.message ?: "Failed to read model file", e)
                }

                val displayName = sanitizeDisplayName(rawDisplayName)
                val detectedTile = detectAndValidateTile(id, sha256, staged)

                if (dao.bySha256AndTile(sha256, detectedTile) != null) {
                    throw ModelImportException(
                        ModelImportFailure.DUPLICATE,
                        "This model is already installed."
                    )
                }

                Files.move(
                    staged.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE
                )
                moved = true

                val now = System.currentTimeMillis()
                db.withTransaction {
                    val makeDefault = dao.defaultModel() == null
                    val row = ModelPackageRow(
                        id = id,
                        displayName = displayName,
                        version = "1",
                        sha256 = sha256,
                        fileName = targetName,
                        byteCount = byteCount,
                        tile = detectedTile,
                        format = "ONNX",
                        precision = "FP32",
                        source = "LOCAL_IMPORT",
                        licenseSummary = "USER_IMPORTED_UNVERIFIED",
                        supportsHtp = true,
                        isDefault = makeDefault,
                        installedAt = now
                    )
                    dao.insert(row)
                    row
                }
            } catch (t: Throwable) {
                if (moved) {
                    target.delete()
                }
                throw t
            } finally {
                if (staged.exists()) {
                    staged.delete()
                }
            }
        }
    }

    suspend fun setSupportsHtp(id: String, supportsHtp: Boolean): ModelPackageRow = withContext(Dispatchers.IO) {
        val (updated, shouldResetSession) = lock.withLock {
            val existing = requireNotNull(dao.get(id)) { "Model not found: $id" }
            val changed = existing.supportsHtp != supportsHtp
            val saved = if (changed) {
                check(dao.updateSupportsHtp(id, supportsHtp) == 1)
                checkNotNull(dao.get(id))
            } else {
                existing
            }
            saved to (changed && saved.isDefault)
        }
        if (shouldResetSession) {
            onDefaultModelChanged()
        }
        updated
    }

    /**
     * One-time fixup for models imported while raw ONNX imports defaulted to supportsHtp = false.
     * Actual QNN HTP execution is still strictly verified at runtime on the first tile.
     */
    suspend fun enableHtpForLegacyLocalImports(): Int = withContext(Dispatchers.IO) {
        lock.withLock {
            dao.enableHtpForLocalImports()
        }
    }

    suspend fun setDefault(id: String): ModelPackageRow = withContext(Dispatchers.IO) {
        val (updated, changed) = lock.withLock {
            val row = requireNotNull(dao.get(id)) { "Model not found: $id" }
            require(modelFile(row).isFile) { "Model file missing on disk: ${row.displayName}" }
            val wasDefault = row.isDefault
            val saved = db.withTransaction {
                dao.clearDefault()
                check(dao.markDefault(id) == 1)
                checkNotNull(dao.get(id))
            }
            saved to !wasDefault
        }
        if (changed) {
            onDefaultModelChanged()
        }
        updated
    }

    /**
     * Deletes the installed model package metadata and binary file without affecting
     * any historical RestorationRow records or committed restoration output assets.
     */
    suspend fun deleteModel(id: String): Unit = withContext(Dispatchers.IO) {
        val removedWasDefault = lock.withLock {
            val removed = db.withTransaction {
                val target = dao.get(id) ?: return@withTransaction null
                check(dao.delete(id) == 1)
                if (target.isDefault) {
                    val replacement = dao.all().firstOrNull()
                    if (replacement != null) {
                        dao.clearDefault()
                        dao.markDefault(replacement.id)
                    }
                }
                target
            }
            if (removed != null) {
                modelFile(removed).delete()
            }
            removed?.isDefault == true
        }
        if (removedWasDefault) {
            onDefaultModelChanged()
        }
    }

    suspend fun resolveDescriptor(ref: ModelReference): LocalModelDescriptor = withContext(Dispatchers.IO) {
        val row = dao.get(ref.id) ?: dao.bySha256(ref.sha256)
            ?: error("Installed model not found: ${ref.id}")
        require(row.sha256 == ref.sha256) { "Installed model SHA-256 mismatch for ${ref.id}" }
        val file = modelFile(row)
        require(file.isFile) { "Installed model file is missing: ${row.displayName}" }
        LocalModelDescriptor(
            id = row.id,
            version = row.version,
            sha256 = row.sha256,
            file = file,
            tile = row.tile,
            supportsHtp = row.supportsHtp
        )
    }

    private suspend fun detectAndValidateTile(
        id: String,
        sha256: String,
        stagedFile: File
    ): Int {
        var lastFailure: ModelValidationResult.Invalid? = null
        for (tile in SUPPORTED_TILES) {
            val candidate = LocalModelDescriptor(
                id = id,
                version = "1",
                sha256 = sha256,
                file = stagedFile,
                tile = tile,
                supportsHtp = false
            )
            when (val result = validator(candidate)) {
                is ModelValidationResult.Valid -> return result.tile
                is ModelValidationResult.Invalid -> {
                    lastFailure = result
                    if (result.reason != ModelValidationFailure.INCOMPATIBLE_CONTRACT) {
                        break
                    }
                }
            }
        }
        val failure = checkNotNull(lastFailure)
        val reason = when (failure.reason) {
            ModelValidationFailure.INCOMPATIBLE_CONTRACT -> ModelImportFailure.INCOMPATIBLE_CONTRACT
            ModelValidationFailure.SESSION_LOAD_FAILED -> ModelImportFailure.SESSION_LOAD_FAILED
            ModelValidationFailure.FILE_MISSING, ModelValidationFailure.SHA256_MISMATCH -> ModelImportFailure.IO_ERROR
        }
        throw ModelImportException(reason, failure.message)
    }

    private suspend fun copyAndHash(open: () -> InputStream, destination: File): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        open().use { input ->
            FileOutputStream(destination).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    coroutineContext.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    total += count
                    if (total > MAX_MODEL_BYTES) {
                        throw ModelImportException(
                            ModelImportFailure.EMPTY_OR_TOO_LARGE,
                            "Model file exceeds 512 MiB limit."
                        )
                    }
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
                if (total <= 0L) {
                    throw ModelImportException(
                        ModelImportFailure.EMPTY_OR_TOO_LARGE,
                        "Model file is empty."
                    )
                }
                output.fd.sync()
            }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return total to sha
    }

    companion object {
        const val MAX_MODEL_BYTES: Long = 512L * 1024L * 1024L
        val SUPPORTED_TILES: List<Int> = listOf(512, 256)

        internal fun sanitizeDisplayName(raw: String): String {
            val base = raw
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .trim()
            val cleaned = when {
                base.endsWith(".onnx", ignoreCase = true) -> base.dropLast(5)
                else -> base
            }.trim()
            return if (cleaned.isBlank()) "STRnet2" else cleaned.take(80)
        }
    }
}
