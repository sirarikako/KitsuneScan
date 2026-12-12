package com.kitsunescan.engine.renderer

import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.restoration.BinaryReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

data class RenderSpec(val maxEdge: Int? = null, val maxPixels: Long = 16_000_000) {
    init { require(maxEdge == null || maxEdge > 0); require(maxPixels in 1..40_000_000) }
    fun size(w: Int,h: Int): Pair<Int,Int> {
        val scale = maxEdge?.let { minOf(1.0, it.toDouble()/maxOf(w,h)) } ?: 1.0
        val width = (w*scale).roundToInt().coerceAtLeast(1)
        val height = (h*scale).roundToInt().coerceAtLeast(1)
        require(width.toLong()*height <= maxPixels) { "Requested render exceeds pixel budget" }
        return width to height
    }
}

/** Identical layer ordering and coordinates for all output sizes. Caller owns returned bitmap. */
class PageRenderer internal constructor(private val store: AssetStore) {
    private val gate = Mutex()
    @Volatile internal var onLayerRender: ((RenderSpec) -> Unit)? = null

    /** Preserve cancellation while reclaiming a result dropped at the dispatcher boundary. */
    private suspend fun renderOwned(block: suspend () -> Bitmap): Bitmap {
        val pending = AtomicReference<Bitmap?>(null)
        try {
            withContext(Dispatchers.IO) { pending.set(block()) }
            currentCoroutineContext().ensureActive()
            return checkNotNull(pending.getAndSet(null))
        } finally { pending.getAndSet(null)?.recycle() }
    }
    suspend fun render(snapshot: RenderSnapshot, spec: RenderSpec): Bitmap = renderLayers(snapshot, spec, true)

    /** S06 only: a bounded full L0 cache, never a substitute for the formal L1 renderer. */
    internal suspend fun renderSourcePreview(snapshot: RenderSnapshot, maxEdge: Int): Bitmap = render(
        snapshot.copy(geometry = snapshot.geometry.copy(width = snapshot.sourceWidth,
            height = snapshot.sourceHeight, transformJson = Quad.IDENTITY.json()),
            restoration = null, mask = null, adjustment = null), RenderSpec(maxEdge = maxEdge))

    /** Transient preview is borrowed; never mutates or persists it. L3/L4 use the same renderer. */
    internal suspend fun renderComposedPreview(snapshot: RenderSnapshot, preview: Bitmap, maxEdge: Int): Bitmap =
        renderLayers(snapshot, RenderSpec(maxEdge = maxEdge), true, preview)

    /** KBR1 is read on the L1 grid and sampled directly into a bounded preview. */
    internal suspend fun renderBinaryPreview(snapshot: RenderSnapshot, maxEdge: Int = 1024): Bitmap =
        renderBinaryPreview(checkNotNull(loadBinary(snapshot)) { "Binary reference is missing or unreadable" }, maxEdge)

    internal suspend fun renderBinaryPreview(reference: BinaryReference, maxEdge: Int): Bitmap = renderOwned {
        val (w, h) = RenderSpec(maxEdge = maxEdge).size(reference.width, reference.height)
        // The bounded lens preview only contains opaque black and white. Keep KBR1 packed for editing.
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
        try {
            val pixels = IntArray(w)
            for (y in 0 until h) {
                coroutineContext.ensureActive()
                for (x in 0 until w) {
                    pixels[x] = if (BinaryPreviewGrid.isBlack(reference, x, y, w, h)) Color.BLACK else Color.WHITE
                }
                result.setPixels(pixels, 0, w, 0, y, w, 1)
            }
            result
        } catch (failure: Throwable) {
            result.recycle()
            throw failure
        }
    }

    private suspend fun renderLayers(snapshot: RenderSnapshot, spec: RenderSpec, applyAdjustment: Boolean, restorationOverride: Bitmap? = null): Bitmap = renderOwned {
        gate.withLock {
            onLayerRender?.invoke(spec)
            val g = snapshot.geometry
            val (w,h) = spec.size(g.width,g.height)
            val quad = Quad.parse(g.transformJson)
            // Decode enough source pixels for the crop. Limit working allocation explicitly.
            val xSpan = quad.points.filterIndexed { i,_ -> i%2==0 }.let { it.max()-it.min() }
            val ySpan = quad.points.filterIndexed { i,_ -> i%2==1 }.let { it.max()-it.min() }
            val neededEdge = maxOf(w/xSpan,h/ySpan).toInt().coerceAtLeast(maxOf(w,h))
            val source = decode(store.verifiedFile(snapshot.page.sourceAssetId),snapshot.page.pdfPageIndex,
                neededEdge, spec.maxEdge != null, spec.maxPixels,
                pdfSourceSize=snapshot.sourceWidth to snapshot.sourceHeight)
            val out = try { Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888) } catch (e: Throwable) { source.recycle(); throw e }
            var ownedReference: Bitmap? = null
            try {
                val canvas = Canvas(out)
                canvas.drawColor(Color.WHITE)
                val matrix = Matrix().apply {
                    setScale(1f/source.width,1f/source.height)
                    postConcat(quad.matrixTo(w.toFloat(),h.toFloat()))
                }
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                canvas.drawBitmap(source,matrix,paint)
                val restored = snapshot.restoration
                val strokes = BrushStrokes.parse(snapshot.mask?.strokesJson)
                val needsRestore = strokes.any { it.tool == BrushTool.RESTORE }
                if (restored != null) {
                    require(restored.width == g.width && restored.height == g.height)
                    // Already under gate. Preserve the exact L1 raster before drawing L2, never re-enter render.
                    if (needsRestore && restored.referenceSource == ReferenceSource.L1) {
                        ownedReference = checkNotNull(out.copy(Bitmap.Config.ARGB_8888, false))
                    }
                    require(restored.aligned && restored.geometryId == g.id) { "Unaligned restoration is not renderable" }
                    val bitmap = restorationOverride ?: decode(store.verifiedFile(restored.outputAssetId),null,maxOf(w,h),spec.maxEdge != null,spec.maxPixels,restored.width to restored.height)
                    try {
                        canvas.drawBitmap(bitmap,null,Rect(0,0,w,h),paint)
                        snapshot.mask?.let { mask ->
                            require(mask.geometryId == g.id)
                            val regions = JSONArray(mask.regionsJson)
                            for (i in 0 until regions.length()) {
                                val r = regions.getJSONArray(i)
                                require(r.length()==4)
                                val a = FloatArray(4) { r.getDouble(it).toFloat() }
                                require(a.all { it.isFinite() && it in 0f..1f } && a[0]<a[2] && a[1]<a[3])
                                canvas.save()
                                canvas.clipRect(a[0]*w,a[1]*h,a[2]*w,a[3]*h)
                                canvas.drawColor(Color.WHITE)
                                canvas.drawBitmap(source,matrix,paint)
                                canvas.restore()
                            }
                        }
                    } finally { if (restorationOverride == null) bitmap.recycle() }
                }
                if (strokes.isNotEmpty()) {
                    val reference = if (needsRestore) {
                        val ref = checkNotNull(reference(snapshot, out, ownedReference)) { "Brush reference unavailable" }
                        if (ref is BrushReference.Raster) ownedReference = ref.bitmap
                        ref
                    } else null
                    BrushStrokes.paint(out, Rect(0, 0, w, h), w, h, strokes, reference, restored?.whiteBackground)
                }
                if (applyAdjustment) adjust(out, Adjustment.parse(snapshot.adjustment?.parametersJson))
                out
            } catch (e: Throwable) {
                out.recycle(); throw e
            } finally { ownedReference?.recycle(); source.recycle() }
        }
    }

    private suspend fun loadBinary(snapshot: RenderSnapshot): BinaryReference? {
        val row = snapshot.restoration ?: return null
        val id = row.binaryReferenceAssetId ?: return null
        if (!row.aligned || row.geometryId != snapshot.geometry.id ||
            row.width != snapshot.geometry.width || row.height != snapshot.geometry.height) return null
        return try {
            withContext(Dispatchers.IO) {
                store.verifiedFile(id).inputStream().buffered().use { BinaryReference.read(it, row.width, row.height) }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun reference(snapshot: RenderSnapshot, base: Bitmap, original: Bitmap?): BrushReference? {
        val row = snapshot.restoration ?: return null
        val g = snapshot.geometry
        require(row.aligned && row.geometryId == g.id && row.width == g.width && row.height == g.height)
        require(row.binaryReferenceAssetId == null || row.rgbReferenceAssetId == null)
        return when (row.referenceSource) {
            ReferenceSource.KBR1 -> loadBinary(snapshot)?.let { BrushReference.Packed(it) }
            ReferenceSource.MISSING_BINARY -> null
            ReferenceSource.RGB -> {
                val file = store.verifiedFile(checkNotNull(row.rgbReferenceAssetId))
                val bitmap = renderOwned {
                    decode(file, null, maxOf(base.width, base.height), true, 40_000_000, g.width to g.height)
                }
                check(bitmap.width == base.width && bitmap.height == base.height)
                BrushReference.Raster(bitmap)
            }
            ReferenceSource.L1 -> {
                val bitmap = checkNotNull(original)
                require(bitmap.width == base.width && bitmap.height == base.height)
                BrushReference.Raster(bitmap)
            }
        }
    }

    internal suspend fun hasReadableBrushReference(snapshot: RenderSnapshot): Boolean = withContext(Dispatchers.IO) {
        val row = snapshot.restoration ?: return@withContext false
        val g = snapshot.geometry
        if (!row.aligned || row.geometryId != g.id || row.width != g.width || row.height != g.height) return@withContext false
        try {
            when (row.referenceSource) {
                ReferenceSource.KBR1 -> loadBinary(snapshot) != null
                ReferenceSource.MISSING_BINARY -> false
                ReferenceSource.RGB -> {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(store.verifiedFile(checkNotNull(row.rgbReferenceAssetId)).path, bounds)
                    bounds.outMimeType == "image/png" && bounds.outWidth == g.width && bounds.outHeight == g.height
                }
                ReferenceSource.L1 -> store.verifiedFile(snapshot.page.sourceAssetId).isFile
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    internal class BrushPreview(
        val base: Bitmap,
        val reference: BrushReference?,
        val white: Int?,
        val adjustment: Adjustment,
        val fill: EraseFill = EraseFill.RECORDED
    ) {
        val canRestore get() = reference != null
        val canErase get() = white != null || fill == EraseFill.OPAQUE_WHITE
    }

    internal suspend fun prepareBrushPreview(snapshot: RenderSnapshot, maxEdge: Int?): BrushPreview {
        val base = renderLayers(snapshot, RenderSpec(maxEdge = maxEdge), false)
        return try {
            val original = if (snapshot.restoration?.referenceSource == ReferenceSource.L1) {
                render(snapshot.copy(restoration = null, mask = null, adjustment = null), RenderSpec(maxEdge))
            } else null
            brushInputs(snapshot, base, original)
        } catch (failure: Throwable) {
            base.recycle()
            throw failure
        }
    }

    /** The editor shares its immutable L1 comparison image. L3 is always unadjusted. */
    internal suspend fun brushInputs(snapshot: RenderSnapshot, base: Bitmap, original: Bitmap?) =
        BrushPreview(base, reference(snapshot, base, original), snapshot.restoration?.whiteBackground?.takeIf { it in 0..255 },
            Adjustment.parse(snapshot.adjustment?.parametersJson),
            if (snapshot.restoration?.rgbErase == true) EraseFill.OPAQUE_WHITE else EraseFill.RECORDED)

    internal suspend fun brushPreviewPatch(
        preview: BrushPreview,
        strokes: List<BrushStroke>,
        area: Rect
    ): Bitmap = withContext(Dispatchers.IO) {
        val base = preview.base
        // Sharpen only samples direct neighbors. Include its halo, then return the requested area.
        val padding = if (preview.adjustment.sharpen > 0) 1 else 0
        val padded = Rect(maxOf(0, area.left - padding), maxOf(0, area.top - padding),
            minOf(base.width, area.right + padding), minOf(base.height, area.bottom + padding))
        val patch = Bitmap.createBitmap(padded.width(), padded.height(), Bitmap.Config.ARGB_8888)
        try {
            Canvas(patch).drawBitmap(base, padded, Rect(0, 0, patch.width, patch.height), null)
            BrushStrokes.paint(patch, padded, base.width, base.height, strokes, preview.reference, preview.white)
            adjust(patch, preview.adjustment)
            if (padded == area) patch else {
                val cropped = Bitmap.createBitmap(patch, area.left - padded.left, area.top - padded.top, area.width(), area.height())
                patch.recycle()
                cropped
            }
        } catch (failure: Throwable) {
            patch.recycle()
            throw failure
        }
    }

    private fun decode(file: File,pdfIndex: Int?,edge: Int,preview: Boolean,budget: Long,expectedSize: Pair<Int,Int>? = null,pdfSourceSize:Pair<Int,Int>?=null): Bitmap {
        if (pdfIndex == null) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, header,_ ->
                val w=header.size.width; val h=header.size.height
                require(expectedSize == null || expectedSize == (w to h)) { "Restoration dimensions do not match its geometry" }
                val scale = if (preview) minOf(1.0,edge.toDouble()/maxOf(w,h),kotlin.math.sqrt(budget.toDouble()/(w.toDouble()*h))) else 1.0
                val dw=(w*scale).roundToInt().coerceAtLeast(1); val dh=(h*scale).roundToInt().coerceAtLeast(1)
                require(dw.toLong()*dh <= budget) { "Source exceeds render budget; tiled output required" }
                decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSize(dw,dh)
            }
        }
        val fd=ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer=try { PdfRenderer(fd) } catch(e:Exception) { fd.close(); throw e }
        return renderer.use { pdf -> pdf.openPage(pdfIndex).use { page ->
            val (sourceW,sourceH)=checkNotNull(pdfSourceSize)
            // Original import DPI is immutable. Rotating/cropping must not lower the source sampling density.
            val scale=if(preview) minOf(1.0,edge.toDouble()/maxOf(sourceW,sourceH),
                kotlin.math.sqrt(budget.toDouble()/(sourceW.toDouble()*sourceH))) else 1.0
            val w=(sourceW*scale).roundToInt().coerceAtLeast(1); val h=(sourceH*scale).roundToInt().coerceAtLeast(1)
            require(w.toLong()*h<=budget) { "PDF exceeds render budget" }
            val bitmap=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.WHITE)
                val matrix=Matrix().apply{setScale(w.toFloat()/page.width,h.toFloat()/page.height)}
                page.render(bitmap,null,matrix,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY); bitmap
            }
            catch(e:Throwable) { bitmap.recycle(); throw e }
        } }
    }

    private suspend fun adjust(bitmap: Bitmap,a: Adjustment) {
        if(a==Adjustment()) return
        val w=bitmap.width; val h=bitmap.height
        val row=IntArray(w)
        val factor=1.0+a.contrast/100.0+(if(a.filter==PageFilter.ENHANCE) .2 else 0.0)
        fun channel(v:Int)=((v-128)*factor+128+a.brightness*2.55).roundToInt().coerceIn(0,255)
        for(y in 0 until h) {
            coroutineContext.ensureActive()
            bitmap.getPixels(row,0,w,0,y,w,1)
            for(x in 0 until w) {
                val v=row[x]; val r=channel(Color.red(v)); val g=channel(Color.green(v)); val b=channel(Color.blue(v))
                val l=(r*299+g*587+b*114)/1000
                row[x]=when(a.filter) {
                    PageFilter.GRAYSCALE -> Color.rgb(l,l,l)
                    PageFilter.BLACK_WHITE -> if(l>=128) Color.WHITE else Color.BLACK
                    else -> Color.rgb(r,g,b)
                }
            }
            bitmap.setPixels(row,0,w,0,y,w,1)
        }
        if(a.sharpen>0 && w>2 && h>2) {
            var prev=IntArray(w); var cur=IntArray(w); var next=IntArray(w); val result=IntArray(w)
            bitmap.getPixels(prev,0,w,0,0,w,1); bitmap.getPixels(cur,0,w,0,1,w,1)
            val strength=a.sharpen/200.0
            for(y in 1 until h-1) {
                coroutineContext.ensureActive()
                bitmap.getPixels(next,0,w,0,y+1,w,1)
                cur.copyInto(result)
                for(x in 1 until w-1) {
                    fun sharpen(get:(Int)->Int):Int {
                        val center=get(cur[x])
                        return (center+strength*(4*center-get(cur[x-1])-get(cur[x+1])-get(prev[x])-get(next[x]))).roundToInt().coerceIn(0,255)
                    }
                    result[x]=Color.rgb(sharpen(Color::red),sharpen(Color::green),sharpen(Color::blue))
                }
                bitmap.setPixels(result,0,w,0,y,w,1)
                val old=prev; prev=cur; cur=next; next=old
            }
        }
    }
}
