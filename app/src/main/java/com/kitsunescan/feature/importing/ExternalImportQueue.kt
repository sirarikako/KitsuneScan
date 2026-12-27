package com.kitsunescan.feature.importing

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Process
import com.kitsunescan.core.data.WorkingImage
import com.kitsunescan.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID
import kotlin.coroutines.coroutineContext

internal data class StagedImport(val directory: File, val kind: String, val dpi: Int, val count: Int) {
    val id: String get() = directory.name.substringAfter('_').removeSuffix(".ready")
    fun file(index: Int) = File(directory, index.toString())
}

internal data class ExternalImportResult(val documentId: String, val pageIds: List<String>, val complete: Boolean)

/** One process-wide receiver. Only private staged bytes are used once UI navigation is safe. */
internal class ExternalImportQueue(
    private val app: Application,
    private val root: File = journalRoot(app.filesDir)
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val incoming = Channel<Incoming>(MAX_REQUESTS)
    private val _ready = MutableStateFlow<List<StagedImport>>(emptyList())
    val ready = _ready.asStateFlow()
    // Snapshot only the journal names on initialization. All content I/O is on Dispatchers.IO.
    private val startup = root.listFiles().orEmpty().sortedBy { it.name }
    private var sequence = startup.maxOfOrNull { it.name.substringBefore('_').toLongOrNull() ?: 0L } ?: 0L
    private val _waiting = MutableStateFlow(startup.count { it.extension == "ready" })
    val waiting = _waiting.asStateFlow()
    private val _notice = MutableStateFlow<Int?>(null)
    val notice = _notice.asStateFlow()
    private var claimed: StagedImport? = null
    private val results = mutableMapOf<String, ExternalImportResult>()
    private val _paused = MutableStateFlow<List<StagedImport>>(emptyList())
    val paused = _paused.asStateFlow()
    private val _retryNotice = MutableStateFlow<StagedImport?>(null)
    val retryNotice = _retryNotice.asStateFlow()

    private data class Incoming(
        val directory: File, val document: ExternalDocumentIntent, val dpi: Int,
        val staged: CompletableDeferred<Unit>
    )
    private class UnsupportedType : IllegalArgumentException()
    private class StagingFull : IllegalStateException()

    init {
        scope.launch {
            try {
                load()
            } catch (_: Exception) {
                _notice.value = R.string.external_import_failed
            }
            for (request in incoming) {
                try {
                    val staged = stage(request)
                    _ready.update { it + staged }
                } catch (_: Exception) {
                    _notice.value = R.string.external_import_failed
                    _waiting.update { it - 1 }
                } finally {
                    request.staged.complete(Unit)
                }
            }
        }
    }

    fun receive(intent: Intent, dpi: Int): Deferred<Unit>? {
        val document = try {
            ExternalDocumentIntent.parse(intent)
        } catch (_: RuntimeException) {
            _notice.value = R.string.external_import_failed
            return null
        }
        // Reserve a journal entry before relinquishing the launch Intent. If the process
        // stops before any bytes are published, startup can report the interrupted receipt.
        return try {
            require(_waiting.value < MAX_REQUESTS)
            check(root.isDirectory || root.mkdirs())
            sequence = maxOf(System.currentTimeMillis(), sequence + 1)
            val prefix = sequence.toString().padStart(19, '0')
            val directory = File(root, "${prefix}_${UUID.randomUUID()}.receiving")
            check(directory.mkdir())
            _waiting.update { it + 1 }
            val staged = CompletableDeferred<Unit>()
            if (incoming.trySend(Incoming(directory, document, dpi, staged)).isFailure) {
                directory.delete()
                _waiting.update { it - 1 }
                error("Unable to queue request")
            }
            staged
        } catch (_: Exception) {
            _notice.value = R.string.external_import_failed
            null
        }
    }

    fun acknowledgeNotice(notice: Int) { _notice.compareAndSet(notice, null) }

    // Claims and explicit retries are owned by the main-thread scheduler.
    fun claim(request: StagedImport): Boolean {
        if (claimed != null || _ready.value.firstOrNull() != request) return false
        claimed = request
        return true
    }

    fun retry(request: StagedImport) {
        if (request !in _paused.value) return
        _retryNotice.compareAndSet(request, null)
        _paused.update { it - request }
        // A retry joins the tail of eligible requests. The disk pause marker stays
        // until completion so a restart cannot silently retrigger a failed attempt.
        _ready.update { it + request }
    }

    fun acknowledgeRetryNotice(request: StagedImport) {
        _retryNotice.compareAndSet(request, null)
    }

    suspend fun process(
        request: StagedImport,
        deliver: suspend (ExternalImportResult, acknowledge: () -> Unit) -> Unit,
        import: suspend () -> ExternalImportResult
    ) {
        check(claimed == request)
        try {
            val resultFile = File(request.directory, RESULT)
            val result = results[request.id] ?: withContext(Dispatchers.IO) { readResult(request, resultFile) }
                ?: if (withContext(Dispatchers.IO) { File(request.directory, COMMITTED).isFile }) {
                    // Older journals only have a completion marker; never replay their UI.
                    null
                } else {
                    import().also { results[request.id] = it }
                }
            if (result != null) {
                val consumed = withContext(NonCancellable + Dispatchers.IO) {
                    if (!resultFile.isFile) writeResult(resultFile, result)
                    mark(request.directory, COMMITTED)
                    File(request.directory, CONSUMED).isFile
                }
                if (!consumed) {
                    // The UI acknowledges at the point of use. This is a synchronous
                    // empty marker so acknowledgment and navigation share one UI turn.
                    deliver(result) { mark(request.directory, CONSUMED) }
                    check(withContext(Dispatchers.IO) { File(request.directory, CONSUMED).isFile })
                }
            }
            withContext(NonCancellable) { finish(request) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            withContext(NonCancellable) { pause(request) }
        } finally {
            claimed = null
        }
    }

    private fun readResult(request: StagedImport, file: File): ExternalImportResult? {
        if (!file.exists()) return null
        val fields = file.readLines()
        return ExternalImportResult(request.id, fields.drop(1), fields.first().toBooleanStrict())
    }

    private fun writeResult(file: File, result: ExternalImportResult) {
        val temporary = File(file.parentFile, "result.tmp")
        FileOutputStream(temporary).use { output ->
            output.write((listOf(result.complete.toString()) + result.pageIds).joinToString("\n").toByteArray())
            output.fd.sync()
        }
        Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE)
    }

    private suspend fun pause(request: StagedImport) {
        withContext(Dispatchers.IO) {
            // Even if storage cannot write the marker, detach the request in this process.
            runCatching { mark(request.directory, PAUSED) }
        }
        _ready.update { it - request }
        _paused.update { (it + request).sortedBy { entry -> entry.directory.name } }
        _retryNotice.value = request
    }

    private suspend fun finish(request: StagedImport) {
        withContext(Dispatchers.IO) {
            // The completion and UI markers are already in place before touching bytes.
            val done = File(root, request.directory.nameWithoutExtension + ".done")
            if (request.directory.exists() || !done.isDirectory) {
                for (index in 0 until request.count) Files.deleteIfExists(request.file(index).toPath())
                Files.move(request.directory.toPath(), done.toPath(), ATOMIC_MOVE)
            }
            // Only the small journal files remain. Startup can reap a leftover .done.
            runCatching { done.deleteRecursively() }
        }
        results.remove(request.id)
        _ready.update { it - request }
        _waiting.update { it - 1 }
    }

    private fun mark(directory: File, name: String) {
        val marker = File(directory, name)
        if (!marker.isFile) Files.createFile(marker.toPath())
    }

    private fun load() {
        check(root.isDirectory || root.mkdirs())
        val requests = startup.mapNotNull { directory ->
            when (directory.extension) {
                "ready" -> try {
                    val parts = File(directory, "request").readLines()
                    val request = StagedImport(directory, parts[0], parts[1].toInt(), parts[2].toInt())
                    require(UUID.fromString(request.id).toString() == request.id)
                    require(request.dpi in setOf(150, 200, 300, 600))
                    require((request.kind == "PDF" && request.count == 1) ||
                        (request.kind == "IMAGE" && request.count in 1..MAX_EXTERNAL_IMAGES))
                    request
                } catch (_: Exception) {
                    directory.deleteRecursively()
                    _notice.value = R.string.external_import_failed
                    null
                }
                "receiving", "done" -> {
                    if (directory.extension == "receiving") _notice.value = R.string.external_import_failed
                    directory.deleteRecursively()
                    null
                }
                else -> null
            }
        }
        _waiting.update { it + requests.size - startup.count { dir -> dir.extension == "ready" } }
        val (paused, ready) = requests.partition { File(it.directory, PAUSED).isFile }
        _paused.value = paused
        _ready.value = ready
    }

    private suspend fun stage(incoming: Incoming): StagedImport {
        val receiving = incoming.directory
        val existing = root.listFiles().orEmpty()
        var used = existing.sumOf { dir -> dir.listFiles().orEmpty().sumOf { it.length() } }
        var kind = incoming.document.kind
        try {
            incoming.document.uris.forEachIndexed { index, uri ->
                val file = File(receiving, index.toString())
                try {
                    val authority = uri.authority.orEmpty().substringAfter('@')
                    val provider = app.packageManager.resolveContentProvider(authority, 0)
                    require(authority != app.packageName && authority != app.packageName + ".camera")
                    require(provider?.applicationInfo?.uid != Process.myUid())
                    require(app.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
                        PackageManager.PERMISSION_GRANTED)
                    val providerType = app.contentResolver.getType(uri)
                    val providerKind = ExternalDocumentIntent.kindOf(providerType)
                    val resourceKind = kind ?: providerKind ?: throw UnsupportedType()
                    if (providerType != null && providerType != "application/octet-stream" &&
                        providerKind != resourceKind
                    ) throw UnsupportedType()
                    val copied = checkNotNull(app.contentResolver.openInputStream(uri)).use { input ->
                        FileOutputStream(file).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var size = 0L
                            while (true) {
                                coroutineContext.ensureActive()
                                val length = input.read(buffer)
                                if (length < 0) break
                                size += length
                                if (used + size > MAX_STAGED_BYTES) throw StagingFull()
                                require(size <= MAX_RESOURCE_BYTES)
                                output.write(buffer, 0, length)
                            }
                            require(size > 0)
                            output.fd.sync()
                            size
                        }
                    }
                    val pdf = file.inputStream().use { input ->
                        val magic = ByteArray(5)
                        input.read(magic) == magic.size && magic.contentEquals("%PDF-".toByteArray())
                    }
                    if (pdf != (resourceKind == "PDF")) throw UnsupportedType()
                    if (!pdf) validateImageHeader(file, incoming.document.mimeType, providerType)
                    kind = resourceKind
                    used += copied
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: UnsupportedType) {
                    throw e
                } catch (e: StagingFull) {
                    throw e
                } catch (_: Exception) {
                    Files.deleteIfExists(file.toPath())
                }
            }
            require(receiving.listFiles().orEmpty().isNotEmpty())
            val count = incoming.document.uris.size
            val stagedKind = checkNotNull(kind)
            FileOutputStream(File(receiving, "request")).use { output ->
                output.write("$stagedKind\n${incoming.dpi}\n$count\n".toByteArray())
                output.fd.sync()
            }
            val destination = File(root, receiving.nameWithoutExtension + ".ready")
            Files.move(receiving.toPath(), destination.toPath(), ATOMIC_MOVE)
            return StagedImport(destination, stagedKind, incoming.dpi, count)
        } finally {
            receiving.deleteRecursively()
        }
    }

    private fun validateImageHeader(file: File, intentType: String?, providerType: String?) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0 &&
            bounds.outWidth.toLong() * bounds.outHeight <= WorkingImage.MAX_SOURCE_PIXELS)
        val actual = canonicalImageType(bounds.outMimeType)
        if (listOf(intentType, providerType).any { declared ->
                declared != null && declared.startsWith("image/") &&
                    declared != "image/*" && canonicalImageType(declared) != actual
            }) throw UnsupportedType()
    }

    private fun canonicalImageType(mimeType: String?) = when (mimeType) {
        "image/jpg", "image/pjpeg" -> "image/jpeg"
        "image/x-png" -> "image/png"
        else -> mimeType
    }

    companion object {
        private const val PAUSED = "paused"
        private const val RESULT = "result"
        private const val COMMITTED = "committed"
        private const val CONSUMED = "ui-consumed"
        private const val MAX_REQUESTS = 8

        private fun journalRoot(filesDir: File) = File(filesDir, "external-imports")

        /** Legacy requests without a live journal still use Room startup recovery. */
        internal fun managedDocumentIds(filesDir: File, requireListing: Boolean = false): Set<String> {
            val root = journalRoot(filesDir)
            val entries = root.listFiles()
            // Cleanup must defer if a live replay journal cannot be enumerated.
            if (requireListing && entries == null) check(java.nio.file.Files.notExists(root.toPath()))
            return entries.orEmpty().filter { it.extension == "ready" }
                .map { it.nameWithoutExtension.substringAfter('_') }.toSet()
        }

        private const val MAX_RESOURCE_BYTES = 512L * 1024 * 1024
        private const val MAX_STAGED_BYTES = 1024L * 1024 * 1024
        private var instance: ExternalImportQueue? = null

        @Synchronized
        fun get(app: Application) = instance ?: ExternalImportQueue(app).also { instance = it }
    }
}
