package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.data.GeometryRow
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.renderer.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.hypot

@Composable
internal fun GeometryScreen(snapshot: RenderSnapshot, initial: Bitmap, vm: EditorViewModel,
    onClose: () -> Unit, onApply: (GeometryRow) -> Unit) {
    val original = snapshot.geometry
    var geometry by remember(original.id) { mutableStateOf(original) }
    var points by remember(original.id) { mutableStateOf(Quad.IDENTITY.points) }
    var perspective by remember(original.id) { mutableStateOf(false) }
    var ratio by remember(original.id) { mutableStateOf<Float?>(null) }
    var angle by remember(original.id) { mutableFloatStateOf(0f) }
    var ask by remember { mutableStateOf(false) }
    val aspect = geometry.width.toFloat() / geometry.height
    val valid = runCatching { Quad(points) }.isSuccess &&
        (perspective || (points[2] - points[0] >= .04999f && points[5] - points[1] >= .04999f))
    fun pending(): GeometryRow {
        val cropped = if (perspective) GeometryEdits.perspective(geometry, points)
            else GeometryEdits.crop(geometry, points[0], points[1], points[2], points[5])
        return GeometryEdits.straighten(cropped, angle)
    }
    fun resetFrame() { points = Quad.IDENTITY.points; ratio = null; angle = 0f }
    fun transform(action: (GeometryRow) -> GeometryRow) {
        runCatching { action(pending()) }.getOrNull()?.let { geometry = it; resetFrame() }
    }
    // The original editor preview is already valid for an un-restored page.
    // Key each staged render to its geometry so a previous result cannot enable confirmation.
    val canReuseInitial = geometry == original && snapshot.restoration == null
    var preview by remember(geometry.id) { mutableStateOf(if (canReuseInitial) initial else null) }
    var previewFailed by remember(geometry.id) { mutableStateOf(false) }
    LaunchedEffect(geometry.id) {
        if (!canReuseInitial) {
            try { preview = vm.renderGeometry(snapshot, geometry) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                android.util.Log.e("GeometryScreen", "Unable to render staged geometry", e)
                previewFailed = true
            }
        }
    }
    val pendingGeometry = remember(geometry, points, perspective, angle, valid) {
        if (valid) runCatching { pending() }.getOrNull() else null
    }
    val anglePreview by produceState<Bitmap?>(null, pendingGeometry, angle) {
        value = null
        if (angle != 0f && pendingGeometry != null) {
            try {
                delay(80)
                value = vm.renderGeometry(snapshot, pendingGeometry, 960)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { value = null }
        }
    }
    val confirm: () -> Unit = { pendingGeometry?.let { next -> if (snapshot.restoration != null && next != original) ask = true else onApply(next) }; Unit }
    BackHandler { onClose() }
    if (ask) ScanDialog(onDismissRequest = { ask = false },
        title = { Text(stringResource(R.string.editor_geometry)) },
        text = { Text(stringResource(R.string.editor_geometry_invalidates_ai)) },
        confirmButton = { TextButton(onClick = { ask = false; pendingGeometry?.let(onApply) }, modifier = Modifier.testTag("geometry-confirm-invalidate")) { Text(stringResource(R.string.editor_apply)) } },
        dismissButton = { TextButton(onClick = { ask = false }) { Text(stringResource(R.string.cancel)) } })
    Scaffold(topBar = { ScanTopBar(title = { Text(stringResource(R.string.editor_crop)) },
        navigationIcon = { ScanIconButton(ScanIcon.CLOSE, stringResource(R.string.close), onClose, Modifier.testTag("geometry-cancel")) },
        actions = {
            ScanIconButton(ScanIcon.UNDO, stringResource(R.string.editor_reset), { geometry = original; perspective = false; resetFrame() })
            ScanIconButton(ScanIcon.CHECK, stringResource(R.string.editor_apply), confirm, Modifier.testTag("geometry-apply"), pendingGeometry != null && preview != null && (angle == 0f || anglePreview != null))
        }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().background(LocalCanvasTone.current.color).padding(24.dp),
                contentAlignment = Alignment.Center) {
                val w = minOf(maxWidth, maxHeight * aspect)
                val h = w / aspect
                if (angle != 0f) {
                    val corrected = anglePreview
                    if (corrected != null) {
                        val correctedAspect = corrected.width.toFloat() / corrected.height
                        val correctedWidth = minOf(maxWidth, maxHeight * correctedAspect)
                        Box(Modifier.size(correctedWidth, correctedWidth / correctedAspect).testTag("straighten-preview")) {
                            Image(corrected.asImageBitmap(), stringResource(R.string.preview), Modifier.fillMaxSize(),
                                contentScale = ContentScale.Fit)
                            Canvas(Modifier.fillMaxSize()) {
                                for (i in 1..2) {
                                    val x = size.width * i / 3
                                    val y = size.height * i / 3
                                    drawLine(Color.White.copy(alpha = .8f), Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                                    drawLine(Color.White.copy(alpha = .8f), Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
                                }
                            }
                        }
                    } else Surface { Text(stringResource(R.string.editor_geometry_preview), Modifier.padding(8.dp)) }
                } else if (preview != null && w > 0.dp && h > 0.dp) {
                    Box(Modifier.size(w, h)) {
                        Image(checkNotNull(preview).asImageBitmap(), stringResource(R.string.preview),
                            Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                        Canvas(Modifier.fillMaxSize().pointerInput(geometry.id, perspective, ratio, aspect) {
                            var active = -1
                            detectDragGestures(onDragStart = { pos ->
                                val nearest = (0..3).minBy { i ->
                                    hypot((pos.x - points[2*i]*size.width).toDouble(), (pos.y - points[2*i+1]*size.height).toDouble())
                                }
                                val distance = hypot((pos.x - points[2*nearest]*size.width).toDouble(),
                                    (pos.y - points[2*nearest+1]*size.height).toDouble())
                                active = if (distance <= 48.dp.toPx()) nearest else -1
                            }, onDragEnd = { active = -1 }, onDragCancel = { active = -1 }) { change, delta ->
                                if (active >= 0) {
                                    change.consume()
                                    val next = points.toMutableList()
                                    val x = (next[2*active] + delta.x/size.width).coerceIn(0f, 1f)
                                    val y = (next[2*active+1] + delta.y/size.height).coerceIn(0f, 1f)
                                    if (!perspective) points = CropFrame(next[0], next[1], next[2], next[5]).drag(active, x, y, aspect, ratio).points()
                                    else { next[2*active] = x; next[2*active+1] = y; points = next }
                                }
                            }
                        }.testTag("geometry-canvas")) {
                            val corners = (0..3).map { Offset(points[2*it]*size.width, points[2*it+1]*size.height) }
                            val path = Path().apply {
                                moveTo(corners[0].x, corners[0].y)
                                corners.drop(1).forEach { lineTo(it.x, it.y) }
                                // Explicit receiver: drawing must never invoke a screen callback.
                                this.close()
                            }
                            clipPath(path, clipOp = ClipOp.Difference) { drawRect(Color.Black.copy(alpha = .55f)) }
                            val color = if (valid) Color(0xFF78E3B0) else Color.Red
                            drawPath(path, color, style = Stroke(2.dp.toPx()))
                            for (i in 1..2) {
                                val f = i / 3f
                                fun between(a: Offset, b: Offset) = a + (b-a)*f
                                drawLine(Color.White.copy(alpha = .8f), between(corners[0], corners[1]),
                                    between(corners[3], corners[2]), 1.dp.toPx())
                                drawLine(Color.White.copy(alpha = .8f), between(corners[0], corners[3]),
                                    between(corners[1], corners[2]), 1.dp.toPx())
                            }
                            corners.forEach { drawCircle(color, 7.dp.toPx(), it) }
                        }
                    }
                } else Surface { Text(stringResource(if (previewFailed) R.string.preview_failed else R.string.editor_geometry_preview), Modifier.padding(8.dp)) }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                Row(Modifier.fillMaxWidth().testTag("geometry-tools")) {
                    ScanTool(ScanIcon.ROTATE_LEFT, stringResource(R.string.editor_rotate_left),
                        { transform { row -> GeometryEdits.rotateRight(GeometryEdits.rotateRight(GeometryEdits.rotateRight(row))) } },
                        Modifier.weight(1f), pendingGeometry != null)
                    ScanTool(ScanIcon.ROTATE, stringResource(R.string.action_rotate),
                        { transform(GeometryEdits::rotateRight) }, Modifier.weight(1f).testTag("editor-rotate"), pendingGeometry != null)
                    ScanTool(ScanIcon.FLIP, stringResource(R.string.editor_flip_h),
                        { transform { GeometryEdits.flip(it, true) } }, Modifier.weight(1f), pendingGeometry != null)
                    ScanTool(ScanIcon.PERSPECTIVE, stringResource(R.string.editor_perspective),
                        { perspective = !perspective; resetFrame() }, Modifier.weight(1f), true, perspective)
                }
                Column(Modifier.fillMaxWidth().heightIn(max = 148.dp).verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.editor_straighten) + " " + angle.toInt() + "°",
                    style = MaterialTheme.typography.labelMedium)
                Slider(angle, { angle = it }, valueRange = -15f..15f, steps = 29, enabled = valid,
                    modifier = Modifier.testTag("straighten-angle"))
                if (angle != 0f) TextButton(onClick = { angle = 0f }) { Text(stringResource(R.string.editor_straighten_reset)) }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val presets = listOf(null, 1f/kotlin.math.sqrt(2f), kotlin.math.sqrt(2f), aspect, 1f, 3f/4, 4f/3, 9f/16, 16f/9)
                    val labels = listOf(stringResource(R.string.editor_ratio_free), "A/B ↕", "A/B ↔",
                        stringResource(R.string.editor_ratio_original), "1:1", "3:4", "4:3", "9:16", "16:9")
                    presets.forEachIndexed { i, preset ->
                        val frame = runCatching { CropFrame.centered(aspect, preset) }.getOrNull()
                        FilterChip(selected = !perspective && ratio == preset, enabled = frame != null,
                            onClick = { perspective = false; ratio = preset; points = checkNotNull(frame).points(); angle = 0f },
                            label = { Text(labels[i]) })
                    }
                }
                // Preserve access to vertical flip without another permanent editor toolbar item.
                TextButton(enabled = valid && preview != null, onClick = { transform { GeometryEdits.flip(it, false) } }) {
                    Text(stringResource(R.string.editor_flip_v))
                }
                }
            }
        }
    }
}
