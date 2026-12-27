package com.kitsunescan.feature.idcard

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.engine.renderer.RenderSpec
import kotlinx.coroutines.*
import kotlin.math.roundToInt

@Composable
internal fun LightingPage(data: ScanData?, options: LightingOptions, update: (LightingOptions) -> Unit) {
    val context = LocalContext.current
    var advanced by rememberSaveable { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var image by remember { mutableStateOf<Bitmap?>(null) }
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
    val scroll = rememberScrollState()
    @Composable
    fun Preview(modifier: Modifier) {
        Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { album.launch("image/*") }, enabled = !loading,
                    modifier = Modifier.weight(1f).testTag("lighting-album")) {
                    Text(stringResource(R.string.photos))
                }
                OutlinedButton(onClick = { picking = true }, enabled = !loading && data != null,
                    modifier = Modifier.weight(1f).testTag("lighting-documents")) {
                    Text(stringResource(R.string.light_doc))
                }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (failed) Text(stringResource(R.string.preview_failed), color = MaterialTheme.colorScheme.error)
            val source = image
            if (source != null) {
                LightSample(source, options, Modifier.weight(1f).fillMaxWidth())
            } else {
                Text(stringResource(R.string.light_pick), Modifier.padding(vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    @Composable
    fun Controls(modifier: Modifier) {
        Column(modifier.testTag("lighting-controls").verticalScroll(scroll).padding(bottom = 16.dp)) {
            for (control in LightControl.entries) {
                if (control == LightControl.GRID) {
                    OutlinedButton(onClick = { advanced = !advanced }, modifier = Modifier.fillMaxWidth().testTag("lighting-advanced")) {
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
    BoxWithConstraints(Modifier.fillMaxSize().testTag("lighting-page")) {
        if (maxWidth >= 560.dp && maxWidth > maxHeight) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Preview(Modifier.weight(1f).fillMaxHeight())
                Controls(Modifier.weight(1f).fillMaxHeight())
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                Preview(if (image == null) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().fillMaxHeight(.42f))
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Controls(Modifier.weight(1f).fillMaxWidth())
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
private fun LightSample(source: Bitmap, options: LightingOptions, modifier: Modifier) {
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
        val picture = if (compare || failed) source else corrected ?: source
        Image(bitmap = picture.asImageBitmap(), contentDescription = null,
            modifier = Modifier.weight(1f).fillMaxWidth().testTag("lighting-preview").pointerInput(source) {
                detectTapGestures(onPress = {
                    compare = true
                    try { tryAwaitRelease() } finally { compare = false }
                })
            })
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
