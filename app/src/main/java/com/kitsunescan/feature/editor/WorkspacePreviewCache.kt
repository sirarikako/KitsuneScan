package com.kitsunescan.feature.editor

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.graphics.Bitmap
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.engine.renderer.RenderSpec
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A content key, not a publication ticket. Physical size and immutable row IDs do not affect pixels. */
internal data class PreviewPixels private constructor(
    val session: String,
    val page: String,
    val source: String,
    val pdfPage: Int?,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val spec: RenderSpec,
    val grid: Grid?,
    val result: Result?,
    val regions: String?,
    val strokes: String?,
    val adjustment: String?,
    val candidate: String?,
    val candidateRevision: Long?
) {
    data class Grid(val width: Int, val height: Int, val transform: String)
    data class Result(val asset: String, val width: Int, val height: Int, val reference: String?, val rgbReference: String?, val white: Int?)

    companion object {
        fun of(session: String, input: RenderSnapshot, spec: RenderSpec, sourceOnly: Boolean = false,
            candidate: CandidateSession? = null): PreviewPixels {
            val geometry = input.geometry
            val result = input.restoration.takeUnless { sourceOnly }
            val mask = input.mask.takeUnless { sourceOnly }
            require(result == null || (result.aligned && result.geometryId == geometry.id))
            require(mask == null || mask.geometryId == geometry.id)
            require(candidate == null || candidate.id == result?.id)
            return PreviewPixels(session, input.page.id, input.page.sourceAssetId, input.page.pdfPageIndex,
                input.sourceWidth, input.sourceHeight, spec,
                if (sourceOnly) null else Grid(geometry.width, geometry.height, geometry.transformJson),
                result?.let { Result(it.outputAssetId, it.width, it.height, it.binaryReferenceAssetId, it.rgbReferenceAssetId, it.whiteBackground) },
                mask?.regionsJson, mask?.strokesJson, input.adjustment?.parametersJson.takeUnless { sourceOnly },
                candidate?.id, candidate?.revision)
        }
    }
}

/**
 * Main thread, one active page. Only immutable, non-leased display/compute rasters enter here.
 * After publication the last reader (including RenderNode or an outgoing visit) determines lifetime.
 * Never recycle a borrowed raster on eviction. Large native layers can be borrowed while still live,
 * but cannot pin a 3000 x 4000 allocation across visits.
 */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
internal class WorkspacePreviewCache(
    private val budget: Long = minOf(24L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 8)
) : ComponentCallbacks2 {
    private class Entry(bitmap: Bitmap, budget: Long) {
        private val weak = WeakReference(bitmap)
        private val held = bitmap.takeIf { it.allocationByteCount <= budget }
        val bytes = held?.allocationByteCount ?: 0
        fun read() = (held ?: weak.get())?.takeUnless { it.isRecycled }
    }

    private val entries = LinkedHashMap<PreviewPixels, Entry>(12, .75f, true)
    private var epoch = 0L

    suspend fun borrow(key: PreviewPixels, valid: () -> Boolean, render: suspend () -> Bitmap): Bitmap {
        currentCoroutineContext().ensureActive()
        if (!valid()) throw CancellationException("Obsolete preview request")
        entries[key]?.read()?.let { return it }
        val started = epoch
        val fresh = render()
        try {
            currentCoroutineContext().ensureActive()
            if (!valid()) throw CancellationException("Obsolete preview result")
        } catch (failure: Throwable) {
            fresh.recycle()
            throw failure
        }
        if (started == epoch) {
            entries[key] = Entry(fresh, budget)
            while (entries.size > 12 || entries.values.sumOf { it.bytes.toLong() } > budget) {
                entries.remove(entries.keys.first())
            }
        }
        return fresh
    }

    fun forgetCandidate(id: String) {
        entries.keys.removeAll { it.candidate == id }
    }

    fun clear() {
        epoch++
        entries.clear()
    }

    override fun onTrimMemory(level: Int) = clear()
    override fun onLowMemory() = clear()
    override fun onConfigurationChanged(newConfig: Configuration) = Unit
}
