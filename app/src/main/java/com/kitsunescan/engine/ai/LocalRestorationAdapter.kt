package com.kitsunescan.engine.ai

import android.content.Context
import android.graphics.Bitmap
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.engine.renderer.PageRenderer
import com.kitsunescan.engine.renderer.RenderSpec
import com.kitsunescan.restoration.AndroidRestorationEngine
import com.kitsunescan.restoration.BinaryReference
import com.kitsunescan.restoration.Backend
import com.kitsunescan.restoration.BackendCapability
import com.kitsunescan.restoration.BackendSelection
import com.kitsunescan.restoration.LifecycleSignal
import com.kitsunescan.restoration.ModelCapabilities
import com.kitsunescan.restoration.ModelPackage
import com.kitsunescan.restoration.ModelValidationResult
import com.kitsunescan.restoration.OutputGrid
import com.kitsunescan.restoration.PaperMode
import com.kitsunescan.restoration.PreprocessingOptions
import com.kitsunescan.restoration.ProcessingProfile
import com.kitsunescan.restoration.RestorationOutput
import com.kitsunescan.restoration.EffectiveConfig
import com.kitsunescan.restoration.ExecutionMetadata
import com.kitsunescan.restoration.RuntimeConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

enum class LocalBackendChoice {
    AUTO,
    NPU,
    CPU
}

data class LocalModelDescriptor(
    val id: String,
    val version: String,
    val sha256: String,
    val file: File,
    val tile: Int,
    val supportsHtp: Boolean = true
) {
    fun toModelPackage(): ModelPackage = ModelPackage(
        id = id,
        version = version,
        sha256 = sha256,
        file = file,
        tile = tile,
        capabilities = ModelCapabilities(supportsHtp = supportsHtp)
    )
}

data class LocalRestorationParameters(
    val backend: LocalBackendChoice = LocalBackendChoice.AUTO,
    val threads: Int = 4,
    val strict: Boolean = false,
    val window: Int = 101,
    val offset: Int = 10,
    val reuseSession: Boolean = true,
    val preset: QualityPreset? = null,
    val quality: QualityPresetConfig? = null,
    val binarizationEnabled: Boolean = true,
    val preprocessing: PreprocessingOptions? = null
) {
    init {
        require(threads > 0) { "threads must be positive: $threads" }
        require(window in 11..151 && window % 2 == 1) { "window must be odd in 11..151: $window" }
        require(offset in 0..30) { "offset must be in 0..30: $offset" }
    }

    private val binary get() = preprocessing?.let { it.mode == PaperMode.GAUSSIAN_BINARY } ?: binarizationEnabled

    val effectiveQuality: QualityPresetConfig
        get() = (quality ?: QualityPresetConfig.legacy()).copy(window = window, offset = offset)

    fun withPreset(preset: QualityPreset, config: QualityPresetConfig): LocalRestorationParameters =
        copy(window = config.window, offset = config.offset, preset = preset, quality = config)

    fun toRestorationConfig(): RestorationConfig {
        val fields = linkedMapOf<String, Any>(
            "threads" to threads, "strict" to strict, "window" to window,
            "offset" to offset, "reuseSession" to reuseSession,
            "binarizationEnabled" to binary
        )
        preprocessing?.let { fields.putAll(PaperConfig.fields(it)) }
        preset?.let { fields["preset"] = it }
        if (quality != null) fields.putAll(QualityConfigCodec.fields(effectiveQuality))
        return RestorationConfig(backend = backend.name, serializedParameters = QualityConfigCodec.encode(fields))
    }

    // Kept for legacy callers; dimension-dependent production calls use resolveQuality.
    fun toProcessingProfile(): ProcessingProfile = ProcessingProfile(window = window, offset = offset)

    fun resolveQuality(width: Int, height: Int): ResolvedQuality =
        QualityPresetResolver.resolve(effectiveQuality, width, height, binary).let { resolved ->
            resolved.copy(options = resolved.options.copy(preprocessing = preprocessing))
        }

    fun toRuntimeConfig(nativeLibraryDir: String, cacheDir: File?): RuntimeConfig = when (backend) {
        LocalBackendChoice.AUTO -> RuntimeConfig(
            selection = BackendSelection.AUTO,
            backend = Backend.NPU,
            threads = threads,
            strict = strict,
            reuseSession = reuseSession,
            nativeLibraryDir = nativeLibraryDir,
            cacheDir = cacheDir
        )
        LocalBackendChoice.NPU -> RuntimeConfig(
            selection = BackendSelection.EXPLICIT,
            backend = Backend.NPU,
            threads = threads,
            strict = strict,
            reuseSession = reuseSession,
            nativeLibraryDir = nativeLibraryDir,
            cacheDir = cacheDir
        )
        LocalBackendChoice.CPU -> RuntimeConfig(
            selection = BackendSelection.EXPLICIT,
            backend = Backend.CPU,
            threads = threads,
            strict = strict,
            reuseSession = reuseSession,
            nativeLibraryDir = nativeLibraryDir,
            cacheDir = cacheDir
        )
    }

    companion object {
        fun parse(config: RestorationConfig): LocalRestorationParameters {
            val backendChoice = runCatching {
                LocalBackendChoice.valueOf(config.backend.trim().uppercase())
            }.getOrElse { throw IllegalArgumentException("Unsupported local restoration backend") }
            val fields = QualityConfigCodec.parse(config.serializedParameters.ifBlank { "{}" })
            val preset = fields["preset"]?.let {
                require(it.startsWith('"') && it.endsWith('"'))
                QualityPreset.valueOf(it.substring(1, it.lastIndex))
            }
            val window = fields["window"]?.toInt() ?: 101
            val offset = fields["offset"]?.toInt() ?: 10
            val quality = if (preset != null || fields.containsKey("scaleMode")) {
                QualityConfigCodec.decode(fields, QualityPresetConfig.legacy(window, offset))
            } else null
            val paper = PaperConfig.decode(fields)
            return LocalRestorationParameters(
                backend = backendChoice,
                threads = fields["threads"]?.toInt() ?: 4,
                strict = fields["strict"]?.toBooleanStrict() ?: false,
                window = window, offset = offset,
                reuseSession = fields["reuseSession"]?.toBooleanStrict() ?: true,
                preset = preset, quality = quality,
                preprocessing = paper,
                binarizationEnabled = paper?.let { it.mode == PaperMode.GAUSSIAN_BINARY }
                    ?: fields["binarizationEnabled"]?.toBooleanStrict() ?: true
            )
        }
    }
}

internal object LocalRestorationMetadata {
    const val CONFIG_JSON_SCHEMA_VERSION: Int = 1

    fun buildExecutionInfo(
        requested: RestorationConfig,
        output: RestorationOutput
    ): RestorationExecutionInfo {
        val cfg = output.effectiveConfig
        val exec = output.execution
        return RestorationExecutionInfo(
            actualBackend = exec.actualBackend.name,
            configJson = formatConfigJson(requested, output),
            engineId = output.engineId,
            engineVersion = output.engineVersion,
            pipelineVersion = output.pipelineVersion,
            pipelineVariant = output.pipelineVariant,
            experimental = output.experimental,
            profileId = cfg.profile.profileId,
            profileVersion = cfg.profile.profileVersion,
            fallbackOccurred = exec.fallbackOccurred,
            wholeRunFallbackReason = exec.wholeRunFallbackReason,
            mixedExecution = exec.mixedExecution,
            verificationScope = exec.verificationScope,
            totalMs = exec.totalMs
        )
    }

    internal fun formatConfigJson(requested: RestorationConfig, output: RestorationOutput): String =
        formatConfigJson(requested, output.effectiveConfig, output.execution, output.engineId,
            output.engineVersion, output.pipelineVersion, output.pipelineVariant, output.experimental,
            output.modelId, output.modelVersion, output.modelSha256, output.binaryReference)

    // Pure metadata serialization, independent of the Android Bitmap carried by RestorationOutput.
    internal fun formatConfigJson(
        requested: RestorationConfig, cfg: EffectiveConfig, exec: ExecutionMetadata,
        engineId: String, engineVersion: String, pipelineVersion: Int?, pipelineVariant: String,
        experimental: Boolean, modelId: String, modelVersion: String, modelSha256: String,
        binaryReference: BinaryReference?
    ): String {
        val parameters = LocalRestorationParameters.parse(requested)
        val quality = parameters.resolveQuality(cfg.inputWidth, cfg.inputHeight)
        val providersJson = exec.actualProviders.entries
            .sortedBy { it.key }
            .joinToString(prefix = "{", postfix = "}") { (provider, stats) ->
                "${quote(provider)}:{\"calls\":${stats.calls},\"micros\":${stats.micros}}"
            }
        return buildString {
            append('{')
            append("\"schemaVersion\":").append(CONFIG_JSON_SCHEMA_VERSION)
            append(",\"requestedConfig\":{")
            append("\"backend\":").append(quote(requested.backend))
            append(",\"serializedParameters\":").append(quote(requested.serializedParameters))
            append('}')
            append(",\"engine\":{")
            append("\"engineId\":").append(quote(engineId))
            append(",\"engineVersion\":").append(quote(engineVersion))
            append(",\"pipelineVersion\":").append(pipelineVersion?.toString() ?: "null")
            append(",\"pipelineVariant\":").append(quote(pipelineVariant))
            append(",\"experimental\":").append(experimental)
            append('}')
            binaryReference?.let { reference ->
                append(",\"binaryReference\":{")
                append("\"formatVersion\":").append(BinaryReference.FORMAT_VERSION)
                append(",\"gridMapping\":").append(quote(BinaryReference.GRID_MAPPING))
                append(",\"width\":").append(reference.width)
                append(",\"height\":").append(reference.height)
                append('}')
            }
            append(",\"model\":{")
            append("\"id\":").append(quote(modelId))
            append(",\"version\":").append(quote(modelVersion))
            append(",\"sha256\":").append(quote(modelSha256))
            append(",\"tile\":").append(cfg.tile)
            append('}')
            append(",\"effectiveConfig\":{")
            append("\"schemaVersion\":").append(cfg.schemaVersion)
            append(",\"profileId\":").append(quote(cfg.profile.profileId))
            append(",\"profileVersion\":").append(cfg.profile.profileVersion)
            append(",\"profileSchemaVersion\":").append(cfg.profile.schemaVersion)
            append(",\"runtimeSchemaVersion\":").append(cfg.runtime.schemaVersion)
            append(",\"window\":").append(cfg.profile.window)
            append(",\"effectiveWindow\":").append(cfg.effectiveWindow)
            append(",\"offset\":").append(cfg.profile.offset)
            append(",\"scale\":").append(cfg.profile.scale)
            append(",\"interpolation\":").append(quote(cfg.profile.interpolation.name))
            append(",\"scaleWindow\":").append(cfg.profile.scaleWindow)
            append(",\"binarizationEnabled\":").append(cfg.binarizationEnabled)
            cfg.preprocessing?.let { report ->
                append(",\"requestedPaperMode\":").append(quote(report.requested.mode.name))
                append(",\"actualPaperMode\":").append(quote(report.actual.name))
                append(",\"analysisVersion\":").append(report.analyzerVersion)
                append(",\"paperState\":").append(quote(report.state.name))
                append(",\"analysisReasons\":").append(report.reasons.joinToString(",", "[", "]") { quote(it.name) })
                append(",\"edgeChanged\":").append(report.edgeChanged)
                append(",\"borderSkip\":").append(report.borderSkip?.let(::quote) ?: "null")
                append(",\"shadowSkip\":").append(report.shadowSkip?.let(::quote) ?: "null")
                append(",\"inkPixels\":").append(report.inkPixels)
            }
            append(",\"preset\":").append(parameters.preset?.name?.let(::quote) ?: "null")
            append(",\"mirror\":").append(quote(quality.options.mirror.name))
            append(",\"composition\":").append(QualityConfigCodec.encode(QualityConfigCodec.compositionFields(quality.options.composition)))
            append(",\"contentProtection\":").append(quote(cfg.profile.contentProtection.name))
            append(",\"inputWidth\":").append(cfg.inputWidth)
            append(",\"inputHeight\":").append(cfg.inputHeight)
            append(",\"inferenceWidth\":").append(cfg.inferenceWidth)
            append(",\"inferenceHeight\":").append(cfg.inferenceHeight)
            append(",\"outputWidth\":").append(cfg.outputWidth)
            append(",\"outputHeight\":").append(cfg.outputHeight)
            append(",\"outputInterpolation\":").append(quote(cfg.outputInterpolation.name))
            append(",\"mapping\":{")
            append("\"inferenceScaleX\":").append(cfg.mapping.inferenceScaleX)
            append(",\"inferenceScaleY\":").append(cfg.mapping.inferenceScaleY)
            append(",\"pixelCenterConvention\":").append(quote(cfg.mapping.pixelCenterConvention))
            append(",\"alignment\":").append(quote(cfg.mapping.alignment.name))
            append('}')
            append(",\"threads\":").append(cfg.runtime.threads)
            append(",\"strict\":").append(cfg.runtime.strict)
            append(",\"reuseSession\":").append(cfg.runtime.reuseSession)
            append('}')
            append(",\"execution\":{")
            append("\"requestedBackend\":").append(quote(exec.requestedBackend.name))
            append(",\"actualBackend\":").append(quote(exec.actualBackend.name))
            append(",\"actualProviders\":").append(providersJson)
            append(",\"sessionHit\":").append(exec.sessionHit)
            append(",\"fallbackOccurred\":").append(exec.fallbackOccurred)
            append(",\"wholeRunFallbackReason\":").append(exec.wholeRunFallbackReason?.let(::quote) ?: "null")
            append(",\"mixedExecution\":").append(exec.mixedExecution)
            append(",\"verificationScope\":").append(quote(exec.verificationScope))
            append(",\"totalMs\":").append(exec.totalMs)
            append(",\"ortRunMs\":").append(exec.ortRunMs)
            append(",\"loadMs\":").append(exec.loadMs)
            append(",\"prepMs\":").append(exec.prepMs)
            append(",\"inferMs\":").append(exec.inferMs)
            append(",\"scaleMs\":").append(exec.scaleMs)
            append(",\"restoreGridMs\":").append(exec.restoreGridMs)
            append(",\"tileCount\":").append(exec.tileCount)
            append(",\"modelRunCount\":").append(exec.modelRunCount)
            append(",\"peakSampledPssMiB\":").append(exec.peakSampledPssMiB)
            append('}')
            append('}')
        }
    }

    internal fun quote(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u%04x".format(ch.code))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }
}

/**
 * Thin production adapter bridging KitsuneScan's business [RestorationEngine] Flow contract
 * onto `:engine`'s blocking [AndroidRestorationEngine] API without opting into experimental knobs.
 *
 * Blocking inference runs on a dedicated single-thread worker; progress callbacks never reenter
 * or release the engine; cancellation signals safe tile boundaries and never publishes cancelled output.
 */
class LocalRestorationAdapter(
    context: Context,
    private val assets: AssetStore,
    private val renderer: PageRenderer,
    private val snapshotResolver: suspend (pageId: String, geometryRevisionId: String) -> RenderSnapshot,
    private val modelResolver: suspend (ModelReference) -> LocalModelDescriptor,
    idleTimeoutMs: Long = 120_000L,
    private val isAppInBackground: () -> Boolean = { false }
) : RestorationEngine, Closeable {
    private val appContext = context.applicationContext
    private val nativeLibraryDir: String = appContext.applicationInfo.nativeLibraryDir.orEmpty()
    private val engineCacheDir: File = File(appContext.cacheDir, "restoration-engine")
    private val engine = AndroidRestorationEngine(idleTimeoutMs = idleTimeoutMs)
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "kitsunescan-local-ai").apply { isDaemon = true }
    }
    private val workerDispatcher = executor.asCoroutineDispatcher()
    private val lifecycleLock = Any()
    private var activeSingleCount = 0
    private var activeBatchCount = 0
    private var pendingLifecycleEvent: EngineLifecycleEvent? = null

    val isProcessing: Boolean
        get() = synchronized(lifecycleLock) { activeSingleCount > 0 || activeBatchCount > 0 }

    override val managesSessionLifecycle: Boolean = true

    override fun process(request: RestorationRequest): Flow<RestorationEvent> =
        processInternal(request, null)

    /** Only the interactive editor coordinator may request retained inference. */
    internal fun processRetained(
        request: RestorationRequest,
        onSnapshot: (RetainedQualitySession) -> Unit
    ): Flow<RestorationEvent> = processInternal(request, onSnapshot)

    private fun processInternal(
        request: RestorationRequest,
        onSnapshot: ((RetainedQualitySession) -> Unit)?
    ): Flow<RestorationEvent> = flow {
        // A queued progress event may suspend the collector while staging finishes.
        // Transfer the assets synchronously only after the consumer accepts Completed.
        val pending = AtomicReference<RestorationResult?>(null)
        try {
            stageEvents(request, onSnapshot, pending).collect { emit(it) }
            pending.get()?.let { result ->
                currentCoroutineContext().ensureActive()
                emit(RestorationEvent.Completed(result))
                pending.set(null)
            }
        } finally {
            pending.getAndSet(null)?.let {
                discardCandidateAssets(it.outputAssetId, it.binaryReferenceAssetId ?: it.rgbReferenceAssetId)
            }
        }
    }

    private fun stageEvents(
        request: RestorationRequest,
        onSnapshot: ((RetainedQualitySession) -> Unit)?,
        pending: AtomicReference<RestorationResult?>
    ): Flow<RestorationEvent> = channelFlow {
        val flowJob = coroutineContext.job
        fun isCancelled(): Boolean = !flowJob.isActive
        synchronized(lifecycleLock) { activeSingleCount++ }
        try {
            send(RestorationEvent.Preparing)
            val params = LocalRestorationParameters.parse(request.config)
            val snapshot = snapshotResolver(request.pageId, request.geometryRevisionId)
            require(snapshot.page.id == request.pageId) { "Snapshot page mismatch" }
            require(snapshot.geometry.id == request.geometryRevisionId) { "Snapshot geometry revision mismatch" }
            require(snapshot.page.sourceAssetId == request.inputAssetId) { "Snapshot source asset mismatch" }

            val width = snapshot.geometry.width
            val height = snapshot.geometry.height
            val resolved = params.resolveQuality(width, height)

            val descriptor = modelResolver(request.model)
            require(
                descriptor.id == request.model.id &&
                    descriptor.version == request.model.version &&
                    descriptor.sha256 == request.model.sha256
            ) { "Resolved model identity mismatch" }
            val modelPackage = descriptor.toModelPackage()

            // Render strictly L1 geometry baseline; never feed old restoration, mask, or L4 filters into the model.
            val l1Baseline = snapshot.copy(restoration = null, mask = null, adjustment = null)
            val sourceBitmap = renderer.render(
                l1Baseline,
                RenderSpec(maxEdge = null, maxPixels = OutputGrid.MAX_INFERENCE_PIXELS)
            )
            try {
                require(sourceBitmap.width == width && sourceBitmap.height == height) {
                    "L1 input bitmap dimensions ${sourceBitmap.width}×${sourceBitmap.height} do not match geometry ${width}×${height}"
                }
                currentCoroutineContext().ensureActive()
                send(RestorationEvent.LoadingModel)

                val profile = resolved.profile
                val runtime = params.toRuntimeConfig(nativeLibraryDir, engineCacheDir)
                val outputRef = AtomicReference<RestorationOutput?>(null)
                val retainedRef = AtomicReference<RetainedQualitySession?>(null)
                var unpublishedReference: String? = null
                var unpublishedOutput: String? = null
                try {
                    withContext(workerDispatcher) {
                        val workerJob = coroutineContext.job
                        val cancelled = { isCancelled() || !workerJob.isActive }
                        val trace = BatchTrace.active
                        trace?.worker("restore")
                        val progress: (Int, Int) -> Unit = { done, total ->
                            if (!isCancelled() && workerJob.isActive) {
                                trace?.worker("$done/$total")
                                trySend(RestorationEvent.Progress(done, total))
                            }
                        }
                        val produced = if (onSnapshot == null) engine.restore(
                            model = modelPackage,
                            source = sourceBitmap,
                            profile = profile,
                            runtime = runtime,
                            options = resolved.options,
                            cancelled = cancelled, progress = progress
                        ) else {
                            val snapshot = engine.restoreRecomposable(
                                model = modelPackage, source = sourceBitmap, profile = profile,
                                runtime = runtime, options = resolved.options,
                                cancelled = cancelled, progress = progress
                            )
                            val retained = RetainedQualitySession(snapshot, params, width, height, assets)
                            try {
                                retainedRef.set(retained)
                                onSnapshot(retained)
                            } catch (failure: Throwable) {
                                retained.close()
                                snapshot.initialOutput.bitmap.recycle()
                                throw failure
                            }
                            snapshot.initialOutput
                        }
                        if (isCancelled() || !workerJob.isActive) {
                            produced.rgbReference?.recycle()
                            if (!produced.bitmap.isRecycled) {
                                produced.bitmap.recycle()
                            }
                            throw CancellationException("Restoration cancelled before publishing output")
                        }
                        trace?.worker("returned")
                        outputRef.set(produced)
                    }
                    if (isCancelled() || !currentCoroutineContext().isActive) {
                        throw CancellationException("Restoration cancelled before publishing output")
                    }
                    val output = checkNotNull(outputRef.get())
                    check(output.bitmap.width == width && output.bitmap.height == height) {
                        "Engine output dimensions ${output.bitmap.width}×${output.bitmap.height} do not match geometry ${width}×${height}"
                    }
                    send(RestorationEvent.Saving)
                    check(output.effectiveConfig.binarizationEnabled == resolved.options.binarizationEnabled) {
                        "Engine effective binarization does not match request"
                    }
                    val report = output.effectiveConfig.preprocessing
                    check(report?.requested == params.preprocessing)
                    val expectRgb = report != null && !output.effectiveConfig.binarizationEnabled &&
                        (report.actual == PaperMode.COLOR_ENHANCEMENT || report.edgeChanged || report.inkPixels > 0)
                    check((output.rgbReference != null) == expectRgb)
                    val white = output.whiteBackground
                    val referenceAssetId = if (output.effectiveConfig.binarizationEnabled) {
                        val reference = checkNotNull(output.binaryReference)
                        checkNotNull(white)
                        check(reference.width == width && reference.height == height)
                        withContext(Dispatchers.IO + NonCancellable) {
                            val asset = assets.ingest("BINARY_REFERENCE") { reference.openStream() }
                            unpublishedReference = asset.id
                            retainedRef.get()?.trackReference(asset.id)
                            assets.verifiedFile(asset.id).inputStream().buffered().use {
                                BinaryReference.read(it, width, height)
                            }
                            asset.id
                        }
                    } else {
                        check(output.binaryReference == null && white == null)
                        null
                    }

                    // Establish ownership before a dispatcher return can drop the staged ID on cancellation.
                    suspend fun stage(bitmap: Bitmap, kind: String) = withContext(Dispatchers.IO) {
                        engineCacheDir.mkdirs()
                        val temp = File.createTempFile("local-restoration-", ".png", engineCacheDir)
                        try {
                            FileOutputStream(temp).use { stream ->
                                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
                                stream.fd.sync()
                            }
                            currentCoroutineContext().ensureActive()
                            withContext(NonCancellable) {
                                val staged = assets.ingest(kind) { temp.inputStream() }
                                if (kind == "RESTORATION") unpublishedOutput = staged.id
                                else unpublishedReference = staged.id
                                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                android.graphics.BitmapFactory.decodeFile(assets.verifiedFile(staged.id).path, bounds)
                                check(bounds.outMimeType == "image/png" && bounds.outWidth == width && bounds.outHeight == height)
                                staged
                            }
                        } finally {
                            temp.delete()
                        }
                    }
                    val rgbId = output.rgbReference?.let { bitmap ->
                        try { stage(bitmap, "RGB_REFERENCE").id } finally { bitmap.recycle() }
                    }
                    currentCoroutineContext().ensureActive()
                    val asset = stage(output.bitmap, "RESTORATION")
                    retainedRef.get()?.trackOutput(asset.id)
                    if (isCancelled() || !currentCoroutineContext().isActive) {
                        throw CancellationException("Restoration cancelled before emitting completion")
                    }
                    val executionInfo = LocalRestorationMetadata.buildExecutionInfo(request.config, output)
                    pending.set(RestorationResult(
                        jobId = request.jobId,
                        geometryRevisionId = request.geometryRevisionId,
                        outputTargetId = request.outputTargetId,
                        aligned = true,
                        outputAssetId = asset.id,
                        execution = executionInfo,
                        binaryReferenceAssetId = referenceAssetId,
                        whiteBackground = white,
                        rgbReferenceAssetId = rgbId
                    ))
                    unpublishedReference = null
                    unpublishedOutput = null
                } finally {
                    unpublishedOutput?.let { id -> runCatching { assets.discardRestoration(id) } }
                    unpublishedReference?.let { id -> runCatching { assets.discardBrushReference(id) } }
                    outputRef.get()?.rgbReference?.takeUnless { it.isRecycled }?.recycle()
                    outputRef.getAndSet(null)?.bitmap?.let { bitmap ->
                        if (!bitmap.isRecycled) {
                            bitmap.recycle()
                        }
                    }
                }
            } finally {
                if (!sourceBitmap.isRecycled) {
                    sourceBitmap.recycle()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            send(RestorationEvent.Failed(error.message ?: error.javaClass.simpleName))
        } finally {
            val shouldFlush = synchronized(lifecycleLock) {
                activeSingleCount = (activeSingleCount - 1).coerceAtLeast(0)
                val idle = activeSingleCount == 0 && activeBatchCount == 0
                if (idle && isAppInBackground()) {
                    pendingLifecycleEvent = mergeEvent(pendingLifecycleEvent, EngineLifecycleEvent.BACKGROUND_IDLE)
                }
                idle && pendingLifecycleEvent != null
            }
            if (shouldFlush) {
                withContext(NonCancellable) {
                    runCatching { flushPendingLifecycle() }
                }
            }
        }
    }

    /** Stage an exact L1 result for S36 and eventual atomic draft apply. No ORT or KBR1 rewrite. */
    internal suspend fun stageRecomposition(
        candidate: com.kitsunescan.core.data.RestorationRow,
        result: com.kitsunescan.restoration.RecompositionOutput,
        preset: QualityPreset,
        base: com.kitsunescan.restoration.QualityComposition
    ): com.kitsunescan.core.data.RestorationRow {
        val output = result.output
        check(output.bitmap.width == candidate.width && output.bitmap.height == candidate.height)
        check(output.whiteBackground == candidate.whiteBackground)
        if (candidate.binaryReferenceAssetId == null) {
            check(candidate.whiteBackground == null && output.binaryReference == null)
        } else {
            checkNotNull(candidate.whiteBackground)
            check(output.binaryReference?.width == candidate.width && output.binaryReference?.height == candidate.height)
        }
        val json = org.json.JSONObject(candidate.configJson)
        val effective = json.getJSONObject("effectiveConfig")
        effective.put("preset", preset.name)
        effective.put("composition", org.json.JSONObject(QualityConfigCodec.encode(QualityConfigCodec.compositionFields(result.composition))))
        effective.put("compositionBase1x", org.json.JSONObject(QualityConfigCodec.encode(QualityConfigCodec.compositionFields(base))))
        json.put("recompositionMs", result.recompositionMs)
        json.put("recomposed", true)
        // Preserve the original requestedConfig and execution (including modelRunCount).
        val job = currentCoroutineContext().job
        val staged = AtomicReference<String?>(null)
        try {
            // Keep the asset ID even if the caller is cancelled at the dispatcher boundary.
            withContext(kotlinx.coroutines.Dispatchers.IO + NonCancellable) {
                job.ensureActive()
                engineCacheDir.mkdirs()
                val temp = File.createTempFile("local-recomposition-", ".png", engineCacheDir)
                try {
                    FileOutputStream(temp).use { stream ->
                        check(output.bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
                        stream.fd.sync()
                    }
                    job.ensureActive()
                    staged.set(assets.ingest("RESTORATION") { temp.inputStream() }.id)
                } finally { temp.delete() }
            }
            job.ensureActive()
            val row = candidate.copy(outputAssetId = checkNotNull(staged.get()), configJson = json.toString())
            staged.set(null)
            return row
        } finally {
            staged.getAndSet(null)?.let { id ->
                withContext(NonCancellable) { runCatching { assets.discardRestoration(id) } }
            }
        }
    }

    internal suspend fun discardCandidateAssets(outputId: String?, referenceId: String?) {
        outputId?.let { runCatching { assets.discardRestoration(it) } }
        referenceId?.let { runCatching { assets.discardBrushReference(it) } }
    }

    suspend fun validateModel(descriptor: LocalModelDescriptor): ModelValidationResult =
        withContext(workerDispatcher) {
            engine.validateModel(descriptor.toModelPackage())
        }

    suspend fun availableBackends(): List<BackendCapability> =
        withContext(workerDispatcher) {
            engine.capabilities(nativeLibraryDir)
        }

    suspend fun hasCachedSession(): Boolean =
        withContext(workerDispatcher) {
            engine.hasCachedSession()
        }

    private fun priorityOf(event: EngineLifecycleEvent): Int = when (event) {
        EngineLifecycleEvent.BACKGROUND_IDLE -> 1
        EngineLifecycleEvent.MODEL_SWITCHED -> 2
        EngineLifecycleEvent.MEMORY_PRESSURE -> 3
    }

    private fun mergeEvent(current: EngineLifecycleEvent?, incoming: EngineLifecycleEvent): EngineLifecycleEvent =
        if (current == null || priorityOf(incoming) >= priorityOf(current)) incoming else current

    /**
     * Record a lifecycle signal. Returns true if the engine is currently idle and ready to flush via
     * [flushPendingLifecycle]; returns false when single-page or batch inference is active so the
     * signal is preserved and flushed immediately once idle.
     */
    fun scheduleLifecycle(event: EngineLifecycleEvent): Boolean = synchronized(lifecycleLock) {
        pendingLifecycleEvent = mergeEvent(pendingLifecycleEvent, event)
        activeSingleCount == 0 && activeBatchCount == 0
    }

    /**
     * Clear a deferred [EngineLifecycleEvent.BACKGROUND_IDLE] when returning to the foreground so a
     * running batch keeps its warm session if it finishes in the foreground. Higher-priority signals
     * ([EngineLifecycleEvent.MODEL_SWITCHED], [EngineLifecycleEvent.MEMORY_PRESSURE]) are retained.
     */
    fun clearPendingBackgroundIdle() {
        synchronized(lifecycleLock) {
            if (pendingLifecycleEvent == EngineLifecycleEvent.BACKGROUND_IDLE) {
                pendingLifecycleEvent = null
            }
        }
    }

    /** Mark the start of a multi-page batch session so mid-batch lifecycle signals are deferred. */
    fun beginBatch() {
        synchronized(lifecycleLock) {
            activeBatchCount++
        }
    }

    /** Mark the end of a multi-page batch session and immediately flush any pending or background-idle release. */
    suspend fun endBatch() {
        val shouldFlush = synchronized(lifecycleLock) {
            activeBatchCount = (activeBatchCount - 1).coerceAtLeast(0)
            val idle = activeSingleCount == 0 && activeBatchCount == 0
            if (idle && isAppInBackground()) {
                pendingLifecycleEvent = mergeEvent(pendingLifecycleEvent, EngineLifecycleEvent.BACKGROUND_IDLE)
            }
            idle && pendingLifecycleEvent != null
        }
        if (shouldFlush) {
            withContext(NonCancellable) {
                runCatching { flushPendingLifecycle() }
            }
        }
    }

    suspend fun flushPendingLifecycle() {
        withContext(workerDispatcher) {
            val event = synchronized(lifecycleLock) {
                if (activeSingleCount > 0 || activeBatchCount > 0) {
                    return@withContext
                }
                val next = pendingLifecycleEvent ?: return@withContext
                pendingLifecycleEvent = null
                next
            }
            val signal = when (event) {
                EngineLifecycleEvent.BACKGROUND_IDLE -> LifecycleSignal.BACKGROUND_IDLE
                EngineLifecycleEvent.MEMORY_PRESSURE -> LifecycleSignal.MEMORY_PRESSURE
                EngineLifecycleEvent.MODEL_SWITCHED -> LifecycleSignal.MODEL_SWITCHED
            }
            engine.signal(signal)
        }
    }

    override suspend fun onLifecycle(event: EngineLifecycleEvent) {
        if (scheduleLifecycle(event)) {
            flushPendingLifecycle()
        }
    }

    /** User-initiated cache release must not break a running batch between two pages. */
    internal suspend fun releaseSettingsSession(): Boolean {
        if (isProcessing) return false
        return withContext(workerDispatcher) {
            // Recheck after dispatch, on the same serial worker as inference and lifecycle releases.
            if (isProcessing) return@withContext false
            engine.releaseSession()
            !engine.hasCachedSession()
        }
    }

    override suspend fun release() {
        withContext(workerDispatcher) {
            engine.releaseSession()
        }
    }

    override fun close() {
        try {
            executor.submit { engine.close() }.get(10, TimeUnit.SECONDS)
        } finally {
            workerDispatcher.close()
            executor.shutdownNow()
        }
    }
}
