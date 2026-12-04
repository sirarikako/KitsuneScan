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
data class RestorationResult(
    val jobId: String,
    val geometryRevisionId: String,
    val outputTargetId: String,
    val aligned: Boolean,
    val outputAssetId: String? = null
)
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
 * Release is called only after all active collections have terminated.
 */
interface RestorationEngine {
    fun process(request: RestorationRequest): Flow<RestorationEvent>
    suspend fun release()
}
