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

    fun withoutCandidate(): PreviewPixels =
        if (candidate == null && candidateRevision == null) this
        else PreviewPixels(
            session, page, source, pdfPage, sourceWidth, sourceHeight, spec,
            grid, result, regions, strokes, adjustment, null, null
        )

    companion object {
        fun of(session: String, input: RenderSnapshot, spec: RenderSpec, sourceOnly: Boolean = false,
            candidate: CandidateSession? = null): PreviewPixels =
            of(session, input, spec, sourceOnly, candidate?.id, candidate?.revision)

        internal fun of(session: String, input: RenderSnapshot, spec: RenderSpec, sourceOnly: Boolean = false,
            candidateId: String?, candidateRevision: Long?): PreviewPixels {
            val geometry = input.geometry
            val result = input.restoration.takeUnless { sourceOnly }
            val mask = input.mask.takeUnless { sourceOnly }
            require(result == null || (result.aligned && result.geometryId == geometry.id))
            require(mask == null || mask.geometryId == geometry.id)
            require(candidateId == null || candidateId == result?.id)
            return PreviewPixels(session, input.page.id, input.page.sourceAssetId, input.page.pdfPageIndex,
                input.sourceWidth, input.sourceHeight, spec,
                if (sourceOnly) null else Grid(geometry.width, geometry.height, geometry.transformJson),
                result?.let { Result(it.outputAssetId, it.width, it.height, it.binaryReferenceAssetId, it.rgbReferenceAssetId, it.whiteBackground) },
                mask?.regionsJson, mask?.strokesJson, input.adjustment?.parametersJson.takeUnless { sourceOnly },
                candidateId, candidateRevision)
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
            trim()
        }
        return fresh
    }

    /**
     * Promotes verified pixel-equivalent candidate rasters to draft keys after S13 apply succeeds,
     * so returning to zoomed S05 reuses the live HD result without a redundant native re-render.
     */
    fun promoteCandidate(
        candidateId: String,
        candidateRevision: Long,
        targetSnapshot: RenderSnapshot,
        session: String
    ): Int {
        val matching = entries.entries
            .filter { (key, _) -> key.candidate == candidateId && key.candidateRevision == candidateRevision }
            .toList()
        var promoted = 0
        for ((key, entry) in matching) {
            val bitmap = entry.read() ?: continue
            val targetKey = PreviewPixels.of(session, targetSnapshot, key.spec, sourceOnly = false, candidate = null)
            if (key.withoutCandidate() == targetKey) {
                entries[targetKey] = Entry(bitmap, budget)
                promoted++
            }
        }
        if (promoted > 0) trim()
        return promoted
    }

    private fun trim() {
        while (entries.size > 12 || entries.values.sumOf { it.bytes.toLong() } > budget) {
            entries.remove(entries.keys.first())
        }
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
