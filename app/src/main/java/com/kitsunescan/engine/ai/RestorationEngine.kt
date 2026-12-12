package com.kitsunescan.engine.ai

import kotlinx.coroutines.flow.Flow

data class ModelReference(val id: String, val version: String, val sha256: String)
data class RestorationConfig(val backend: String, val serializedParameters: String)
data class RestorationRequest(
    val jobId: String,
    val pageId: String,
    val geometryRevisionId: String,
    val inputAssetId: String,
    val model: ModelReference,
    val config: RestorationConfig,
    val outputTargetId: String
)
data class RestorationExecutionInfo(
    val actualBackend: String,
    val configJson: String,
    val engineId: String,
    val engineVersion: String,
    val pipelineVersion: Int?,
    val pipelineVariant: String,
    val experimental: Boolean,
    val profileId: String,
    val profileVersion: Int,
    val fallbackOccurred: Boolean,
    val wholeRunFallbackReason: String?,
    val mixedExecution: Boolean,
    val verificationScope: String,
    val totalMs: Long
)

data class RestorationResult(
    val jobId: String,
    val geometryRevisionId: String,
    val outputTargetId: String,
    val aligned: Boolean,
    val outputAssetId: String? = null,
    val execution: RestorationExecutionInfo? = null,
    val binaryReferenceAssetId: String? = null,
    val whiteBackground: Int? = null,
    val rgbReferenceAssetId: String? = null
)

enum class EngineLifecycleEvent {
    BACKGROUND_IDLE,
    MEMORY_PRESSURE,
    MODEL_SWITCHED
}

sealed interface RestorationEvent {
    data object Preparing : RestorationEvent
    data object LoadingModel : RestorationEvent
    data class Progress(val completed: Int, val total: Int) : RestorationEvent {
        init { require(total > 0 && completed in 0..total) }
    }
    data object Saving : RestorationEvent
    data class Completed(val result: RestorationResult) : RestorationEvent
    data class Failed(val reason: String) : RestorationEvent
}

/**
 * Coordinator owns collection, serialized execution and persistence.
 * Cancellation of the collecting coroutine requests cancellation; engine must
 * stop at a safe boundary before releasing native resources.
 * Completed indicates a staged result, not a committed database record.
 * Engines that manage reusable sessions set [managesSessionLifecycle] = true and
 * release sessions via [onLifecycle], idle timeout, or explicit [release].
 */
interface RestorationEngine {
    val managesSessionLifecycle: Boolean get() = false
    fun process(request: RestorationRequest): Flow<RestorationEvent>
    suspend fun onLifecycle(event: EngineLifecycleEvent) {}
    suspend fun release()
}
