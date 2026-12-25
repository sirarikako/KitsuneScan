package com.kitsunescan.feature.idcard

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.net.Uri
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.runtime.*
import androidx.compose.material3.Text
import androidx.compose.ui.res.stringResource
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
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
        private const val MAX_BYTES = 32 * 1024 * 1024

        fun read(file: File): CardPhoto = file.inputStream().use { read(it) }

        fun read(stream: java.io.InputStream): CardPhoto {
            val bytes = stream.readNBytes(MAX_BYTES + 1)
            require(bytes.size in 1..MAX_BYTES)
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

internal enum class PhotoSource { CAMERA, SCANNER, ALBUM }

internal data class PhotoRequest(val side: Side, val source: PhotoSource, val file: File? = null)

@Composable
internal fun rememberCardCapture(
    activity: Activity, session: CardSession, failed: () -> Unit, received: (Side, File?, Uri?) -> Unit
): (Side, PhotoSource) -> Unit {
    val prefs = LocalUiPreferences.current
    val scope = rememberCoroutineScope()
    var fallback by remember { mutableStateOf<Side?>(null) }

    fun finish(source: PhotoSource, success: Boolean, uri: Uri? = null) {
        val request = session.request?.takeIf { it.source == source } ?: return
        session.request = null
        if (success) received(request.side, request.file, uri) else request.file?.delete()
    }

    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        finish(PhotoSource.CAMERA, ok)
    }
    val album = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        finish(PhotoSource.ALBUM, uri != null, uri)
    }
    val scanner = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val side = session.request?.side
        val ok = result.resultCode == Activity.RESULT_OK
        val uri = if (ok) runCatching {
            GmsDocumentScanningResult.fromActivityResultIntent(result.data)?.pages?.singleOrNull()?.imageUri
        }.getOrNull() else null
        finish(PhotoSource.SCANNER, uri != null, uri)
        if (uri == null && (ok || result.data?.hasExtra(
                ActivityResultContracts.StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION) == true)) {
            fallback = side
        }
    }

    fun start(side: Side, source: PhotoSource) {
        if (session.request != null) return
        session.request = PhotoRequest(side, source)
        scope.launch {
            try {
                when (source) {
                    PhotoSource.CAMERA -> {
                        val directory = File(activity.cacheDir, "card-camera")
                        check(directory.isDirectory || directory.mkdirs())
                        val file = File.createTempFile("capture-", ".jpg", directory)
                        session.request = PhotoRequest(side, source, file)
                        camera.launch(FileProvider.getUriForFile(activity, activity.packageName + ".camera", file))
                    }
                    PhotoSource.ALBUM -> album.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    PhotoSource.SCANNER -> {
                        val options = prefs.createMlKitScannerOptions(singlePage = true)
                        val sender = suspendCancellableCoroutine<android.content.IntentSender> { cont ->
                            GmsDocumentScanning.getClient(options).getStartScanIntent(activity)
                                .addOnSuccessListener { cont.resume(it) }
                                .addOnFailureListener { cont.resumeWithException(it) }
                                .addOnCanceledListener { cont.cancel() }
                        }
                        scanner.launch(IntentSenderRequest.Builder(sender).build())
                    }
                }
            } catch (e: CancellationException) {
                finish(source, false)
                throw e
            } catch (_: Exception) {
                finish(source, false)
                if (source == PhotoSource.SCANNER) fallback = side else failed()
            }
        }
    }

    fallback?.let { side ->
        ScanDialog(onDismissRequest = { fallback = null },
            title = { Text(stringResource(R.string.scan_unavailable)) },
            text = { Text(stringResource(R.string.scan_fallback_notice)) },
            confirmButton = {
                ScanDialogAction(ScanDialogActionRole.Primary, onClick = {
                    fallback = null
                    start(side, PhotoSource.CAMERA)
                }) { Text(stringResource(R.string.system_camera)) }
            },
            dismissButton = {
                ScanDialogAction(ScanDialogActionRole.Neutral, onClick = { fallback = null }) {
                    Text(stringResource(R.string.cancel))
                }
            })
    }
    return ::start
}
