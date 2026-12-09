package com.kitsunescan.engine.ai

import android.graphics.Bitmap
import com.kitsunescan.restoration.QualityComposition
import com.kitsunescan.restoration.RecomposableRestoration
import com.kitsunescan.restoration.RecompositionOutput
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
    private val height: Int
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    val isClosed: Boolean get() = closed.get()

    /** The inference settings are frozen; only the base-grid composition may change. */
    fun effective(composition: QualityComposition): QualityComposition =
        parameters.resolveQuality(width, height).let { original ->
            // Use the original explicit scale, not the selected preset's preprocessing.
            val mode = QualityScaleMode.entries.first { it.factor == original.scale.scale }
            QualityPresetResolver.resolve(
                parameters.effectiveQuality.copy(scaleMode = mode, composition = composition),
                width, height
            ).options.composition
        }

    suspend fun preview(composition: QualityComposition): Bitmap =
        runOwned({ cancelled -> snapshot.copyComposedPreview(effective(composition), 1200, cancelled) }, Bitmap::recycle)

    suspend fun recompose(composition: QualityComposition): RecompositionOutput =
        runOwned({ cancelled -> snapshot.recompose(effective(composition), cancelled) }, { it.output.bitmap.recycle() })

    private suspend fun <T : Any> runOwned(
        run: (() -> Boolean) -> T,
        dispose: (T) -> Unit
    ): T {
        val job = currentCoroutineContext().job
        val pending = AtomicReference<T?>(null)
        try {
            withContext(Dispatchers.Default) {
                check(!isClosed)
                pending.set(run { isClosed || !job.isActive })
            }
            job.ensureActive()
            check(!isClosed)
            return checkNotNull(pending.getAndSet(null))
        } finally {
            pending.getAndSet(null)?.let(dispose)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            cleanup.execute { snapshot.close() }
        }
    }

    companion object {
        private val cleanup = Executors.newSingleThreadExecutor { task ->
            Thread(task, "kitsunescan-snapshot-close").apply { isDaemon = true }
        }
    }
}
