package com.kitsunescan.engine.ai

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.coroutineContext

/** Debug-only simulator. It does not remove handwriting and never uses a model or network. */
object DevelopmentRestoration {
    val available = true

    fun create(context: Context, data: ScanData, snapshot: RenderSnapshot, fail: Boolean): RestorationEngine =
        object : RestorationEngine {
            override fun process(request: RestorationRequest) = flow<RestorationEvent> {
                require(request.geometryRevisionId == snapshot.geometry.id)
                emit(RestorationEvent.Preparing)
                delay(150)
                emit(RestorationEvent.LoadingModel)
                delay(250)
                for (index in 1..12) {
                    delay(100)
                    emit(RestorationEvent.Progress(index, 12))
                    if (fail && index == 6) {
                        emit(RestorationEvent.Failed("Requested mock failure"))
                        return@flow
                    }
                }
                emit(RestorationEvent.Saving)
                val temp = File.createTempFile("mock-restoration-", ".png", context.cacheDir)
                try {
                    // Render L1 only; global adjustment and old restoration must not become baked in.
                    val bitmap = data.renderer.render(snapshot.copy(restoration = null, mask = null, adjustment = null), RenderSpec())
                    try {
                        val canvas = Canvas(bitmap)
                        val size = (minOf(bitmap.width, bitmap.height) * .07f).coerceAtLeast(1f)
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.MAGENTA; textSize = size }
                        val text = "MOCK - NOT AI"
                        val width = paint.measureText(text)
                        val y = (bitmap.height * .12f).coerceAtLeast(size)
                        canvas.drawRect(0f, (y-size).coerceAtLeast(0f), minOf(bitmap.width.toFloat(), width+size), y+size*.25f,
                            Paint().apply { color = Color.WHITE })
                        canvas.drawText(text, size*.2f, y, paint)
                        FileOutputStream(temp).use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
                    } finally { bitmap.recycle() }
                    coroutineContext.ensureActive()
                    val asset = data.assets.ingest("RESTORATION") { temp.inputStream() }
                    emit(RestorationEvent.Completed(RestorationResult(request.jobId,
                        request.geometryRevisionId, request.outputTargetId, true, asset.id)))
                } finally { temp.delete() }
            }.flowOn(Dispatchers.IO)

            override suspend fun release() = Unit
        }
}
