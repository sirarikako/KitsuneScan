package com.kitsunescan.engine.ai

import android.graphics.Bitmap
import com.kitsunescan.restoration.QualityComposition
import com.kitsunescan.restoration.RecomposableRestoration
import com.kitsunescan.restoration.RecompositionOutput
import com.kitsunescan.core.storage.AssetStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** One editor candidate, never a shared engine cache. Closing marks it unusable immediately;
 * native snapshot close runs away from the UI and waits for any cancelled reader to unwind. */
class RetainedQualitySession internal constructor(
    private val snapshot: RecomposableRestoration,
    val parameters: LocalRestorationParameters,
    private val width: Int,
    private val height: Int,
    private val assets: AssetStore
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val gate = Mutex()
    private val closedCompletion = CompletableDeferred<Unit>()
    internal suspend fun awaitClosed() = closedCompletion.await()
    val isClosed: Boolean get() = closed.get()
    private val ownedOutputs = linkedSetOf<String>()
    private var ownedReference: String? = null

    @Synchronized
    internal fun trackOutput(id: String) {
        if (isClosed) cleanupScope.launch { runCatching { assets.discardRestoration(id) } }
        else ownedOutputs.add(id)
    }

    @Synchronized
    internal fun trackReference(id: String) {
        if (isClosed) cleanupScope.launch { runCatching { assets.discardBinaryReference(id) } }
        else ownedReference = id
    }

    /** Retire only a superseded candidate asset, never the still-visible current output. */
    internal suspend fun retireOutput(id: String) {
        assets.discardRestoration(id)
        synchronized(this) { ownedOutputs.remove(id) }
    }

    /** The inference settings are frozen; only the base-grid composition may change. */
    fun effective(composition: QualityComposition): QualityComposition =
        snapshot.initialOutput.effectiveConfig.let { actual ->
            val mode = QualityScaleMode.entries.first { it.factor == actual.profile.scale }
            val resolved = QualityPresetResolver.resolve(
                parameters.effectiveQuality.copy(scaleMode = mode, composition = composition), width, height
            )
            check(resolved.scale.width == actual.inferenceWidth && resolved.scale.height == actual.inferenceHeight)
            resolved.options.composition
        }

    suspend fun preview(composition: QualityComposition): Bitmap =
        runOwned({ cancelled -> snapshot.copyComposedPreview(effective(composition), 1200, cancelled) }, Bitmap::recycle)

    suspend fun recompose(composition: QualityComposition): RecompositionOutput =
        runOwned({ cancelled -> snapshot.recompose(effective(composition), cancelled) }, { it.output.bitmap.recycle() })

    private suspend fun <T : Any> runOwned(
        run: (() -> Boolean) -> T,
        dispose: (T) -> Unit
    ): T = gate.withLock {
        val job = currentCoroutineContext().job
        val pending = AtomicReference<T?>(null)
        try {
            withContext(Dispatchers.Default) {
                check(!isClosed)
                pending.set(run { isClosed || !job.isActive })
            }
            job.ensureActive()
            check(!isClosed)
            checkNotNull(pending.getAndSet(null))
        } finally {
            pending.getAndSet(null)?.let(dispose)
        }
    }

    @Synchronized
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            val outputs = ownedOutputs.toList()
            val reference = ownedReference
            ownedOutputs.clear()
            ownedReference = null
            cleanup.execute {
                try { snapshot.close(); closedCompletion.complete(Unit) }
                catch (failure: Throwable) { closedCompletion.completeExceptionally(failure) }
            }
            // Atomic draft apply, if completed, protects the committed output/reference via the DAO.
            cleanupScope.launch {
                for (id in outputs) runCatching { assets.discardRestoration(id) }
                reference?.let { runCatching { assets.discardBinaryReference(it) } }
            }
        }
    }

    companion object {
        private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val cleanup = Executors.newSingleThreadExecutor { task ->
            Thread(task, "kitsunescan-snapshot-close").apply { isDaemon = true }
        }
    }
}
