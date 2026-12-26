package com.kitsunescan.feature.idcard

import android.graphics.Bitmap
import android.graphics.RectF
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.*
import kotlin.math.roundToInt

@Composable
internal fun LightingDialog(data: ScanData?, original: Bitmap? = null, face: Face? = null,
                            spec: CardSpec? = null, close: () -> Unit) {
    val context = LocalContext.current
    var options by remember { mutableStateOf(LightingOptions.read(context)) }
    var advanced by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var image by remember { mutableStateOf(original) }
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun load(read: suspend () -> Bitmap) {
        loading = true
        failed = false
        scope.launch {
            try { image = withContext(Dispatchers.IO) { read() } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            catch (_: OutOfMemoryError) { failed = true }
            finally { loading = false }
        }
    }
    val album = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) load {
            checkNotNull(context.contentResolver.openInputStream(uri)).use { CardPhoto.read(it) }.decode(1024)
        }
    }
    fun update(next: LightingOptions) {
        if (options != next) {
            options = next
            next.save(context)
        }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(12.dp).widthIn(max = 540.dp).fillMaxWidth().fillMaxHeight(.94f),
            shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.light_title), Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = close, modifier = Modifier.testTag("lighting-done")) {
                        Text(stringResource(R.string.light_close))
                    }
                }
                if (original == null) {
                    Row {
                        TextButton(onClick = { album.launch("image/*") }, enabled = !loading) {
                            Text(stringResource(R.string.photos))
                        }
                        TextButton(onClick = { picking = true }, enabled = !loading && data != null,
                            modifier = Modifier.testTag("lighting-documents")) {
                            Text(stringResource(R.string.light_doc))
                        }
                    }
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (failed) Text(stringResource(R.string.preview_failed), color = MaterialTheme.colorScheme.error)
                val source = image
                if (source != null) {
                    LightSample(source, options, face, spec, Modifier.weight(1f).fillMaxWidth())
                } else Text(stringResource(R.string.light_pick), style = MaterialTheme.typography.bodySmall)
                Column(Modifier.weight(2f).verticalScroll(rememberScrollState())) {
                    TextButton(onClick = { update(LightingOptions()) }, modifier = Modifier.align(Alignment.End)) {
                        Text(stringResource(R.string.light_all))
                    }
                    for (control in LightControl.entries) {
                        if (control == LightControl.GRID) {
                            OutlinedButton(onClick = { advanced = !advanced }, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.light_advanced) + if (advanced) " −" else " +")
                            }
                            if (!advanced) break
                        }
                        val value = options[control]
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(control.label), Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium)
                            Text(value.toString() + if (control.percent) "%" else "",
                                color = MaterialTheme.colorScheme.primary)
                            TextButton(onClick = { update(options.change(control, control.initial)) },
                                enabled = value != control.initial) { Text(stringResource(R.string.light_reset)) }
                        }
                        Slider(value.toFloat(), { update(options.change(control, it.roundToInt())) },
                            modifier = Modifier.testTag("lighting-${control.name}"),
                            valueRange = control.range.first.toFloat()..control.range.last.toFloat())
                    }
                }
            }
        }
    }
    if (picking && data != null) {
        CardPicker(data, null, Faces(), dismiss = { picking = false }, capture = null) { page ->
            picking = false
            load { data.renderer.render(data.documents.renderSnapshot(page.id), RenderSpec(maxEdge = 1024)) }
        }
    }
}

@Composable
private fun LightSample(source: Bitmap, options: LightingOptions, face: Face?, spec: CardSpec?, modifier: Modifier) {
    var corrected by remember(source) { mutableStateOf<Bitmap?>(null) }
    var pending by remember(source) { mutableStateOf(true) }
    var failed by remember(source) { mutableStateOf(false) }
    var compare by remember(source) { mutableStateOf(false) }
    LaunchedEffect(source, options) {
        pending = true
        failed = false
        try {
            delay(80)
            corrected = withContext(Dispatchers.Default) {
                CardLighting.estimate(source, options)?.corrected(source)
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
        catch (_: OutOfMemoryError) { failed = true }
        finally { pending = false }
    }
    Column(modifier) {
        Canvas(Modifier.weight(1f).fillMaxWidth().testTag("lighting-preview").pointerInput(source) {
            detectTapGestures(onPress = {
                compare = true
                try { tryAwaitRelease() } finally { compare = false }
            })
        }) {
            val aspect = spec?.size?.aspect?.toFloat() ?: (source.width.toFloat() / source.height)
            val w = minOf(size.width, size.height * aspect)
            val h = w / aspect
            val x = (size.width - w) / 2
            val y = (size.height - h) / 2
            val picture = if (compare || failed) source else corrected ?: source
            drawFace(drawContext.canvas.nativeCanvas, picture, face ?: Face("sample", source.width, source.height, 0),
                RectF(x, y, x + w, y + h), emptyList(), spec?.type?.cornerFraction ?: 0f)
        }
        Box(Modifier.fillMaxWidth().height(4.dp)) {
            if (pending) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        Text(stringResource(when {
            failed -> R.string.preview_failed
            !pending && corrected == null -> R.string.light_idle
            else -> R.string.light_hint
        }), style = MaterialTheme.typography.bodySmall)
    }
}
