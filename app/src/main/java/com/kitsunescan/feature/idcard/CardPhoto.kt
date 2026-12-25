package com.kitsunescan.feature.idcard

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.core.content.FileProvider
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.math.roundToInt

// Keep encoded bytes for the lifetime of the layout and any active print job.
// Every output gets a fresh, independently sized bitmap, never the UI preview.
internal class CardPhoto private constructor(private val bytes: ByteArray, val width: Int, val height: Int) {
    val id = "photo-" + UUID.randomUUID()

    fun decode(edge: Int): Bitmap = decode(bytes, edge)

    companion object {
        fun read(file: File): CardPhoto {
            require(file.length() in 1L..32L * 1024 * 1024)
            val bytes = file.readBytes()
            var width = 0
            var height = 0
            decode(bytes, 1) { w, h -> width = w; height = h }.recycle()
            return CardPhoto(bytes, width, height)
        }

        private fun decode(bytes: ByteArray, edge: Int, dimensions: (Int, Int) -> Unit = { _, _ -> }) =
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, header, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = header.size.width
                val h = header.size.height
                dimensions(w, h)
                val scale = (edge.toDouble() / maxOf(w, h)).coerceAtMost(1.0)
                decoder.setTargetSize((w * scale).roundToInt().coerceAtLeast(1),
                    (h * scale).roundToInt().coerceAtLeast(1))
            }
    }
}

@Composable
internal fun rememberCardCapture(
    activity: Activity, session: CardSession, failed: () -> Unit, received: (Side, File) -> Unit
): (Side) -> Unit {
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val request = session.cameraRequest
        session.cameraRequest = null
        if (request != null) {
            val (side, file) = request
            if (ok) received(side, file) else file.delete()
        }
    }
    return { side ->
        if (session.cameraRequest == null) {
            try {
                val directory = File(activity.cacheDir, "card-camera")
                check(directory.isDirectory || directory.mkdirs())
                val file = File.createTempFile("capture-", ".jpg", directory)
                session.cameraRequest = side to file
                camera.launch(FileProvider.getUriForFile(activity, activity.packageName + ".camera", file))
            } catch (_: Exception) {
                session.cameraRequest?.second?.delete()
                session.cameraRequest = null
                failed()
            }
        }
    }
}
