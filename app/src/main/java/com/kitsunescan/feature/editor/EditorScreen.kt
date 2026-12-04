package com.kitsunescan.feature.editor

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlin.math.roundToInt
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.R
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.engine.renderer.*
import com.kitsunescan.engine.output.MmSize
import com.kitsunescan.feature.output.PhysicalSizeDialog
import com.kitsunescan.engine.ai.RestorationEvent
import com.kitsunescan.engine.ai.RestorationCandidate
import kotlinx.coroutines.CancellationException

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(pageId: String, session: String, close: (String?) -> Unit, vm: EditorViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(pageId, session) { vm.open(pageId, session) }
    var destination by rememberSaveable(session) { mutableStateOf<String?>(null) }
    LaunchedEffect(state.closed) { if (state.closed && vm.state.value.closed) close(destination) }
    var askExit by rememberSaveable(session) { mutableStateOf(false) }
    val panel = state.panel
    LaunchedEffect(panel) { android.util.Log.d("EditorRoute", "Displayed route: $panel") }
    var sizeOpen by rememberSaveable(session) { mutableStateOf(false) }
    var pageMenu by remember { mutableStateOf(false) }
    val snapshot = state.snapshot
    val enabled = !state.busy && snapshot != null && !state.closed && state.candidate == null
    val snack = remember { SnackbarHostState() }
    val error = stringResource(R.string.editor_error)
    val recovered = stringResource(R.string.editor_recovered)
    val cancelled = stringResource(R.string.mock_cancelled)
    LaunchedEffect(state.error) { if (state.error) snack.showSnackbar(error) }
    LaunchedEffect(state.recovered) { if (state.recovered) snack.showSnackbar(recovered) }
    LaunchedEffect(state.mockCancelled) { if (state.mockCancelled) snack.showSnackbar(cancelled) }

    fun leave(target: String?) {
        if (state.busy) return
        destination = target
        if (snapshot == null) close(target)
        else if (state.dirty) askExit = true
        else vm.finish(false)
    }
    fun closePanel(cancel: Boolean) {
        if (state.busy) return
        if (panel == EditorPanel.ADJUST) {
            if (cancel) vm.cancelAdjustmentPanel() else vm.endAdjustmentPanel()
        }
        vm.setPanel(EditorPanel.MAIN)
    }
    fun back() {
        if (state.mockRunning) { vm.cancelMock(); return }
        if (state.candidate != null) { vm.rejectMock(); return }
        if (panel != EditorPanel.MAIN) { closePanel(true); return }
        leave(null)
    }
    BackHandler { back() }
    if (state.mockRunning) MockProgressDialog(state.mockProgress, vm::cancelMock)
    if (askExit) ScanDialog(onDismissRequest = { askExit = false; destination = null },
        title = { Text(stringResource(R.string.editor_exit)) },
        text = { Text(stringResource(R.string.editor_exit_message)) },
        confirmButton = { TextButton(onClick = { askExit = false; vm.finish(true) }, modifier = Modifier.testTag("editor-save")) { Text(stringResource(R.string.save)) } },
        dismissButton = { Row {
            TextButton(onClick = { askExit = false; destination = null }, modifier = Modifier.testTag("editor-continue")) { Text(stringResource(R.string.editor_continue)) }
            TextButton(onClick = { askExit = false; vm.finish(false) },
                modifier = Modifier.testTag("editor-discard")) { Text(stringResource(R.string.editor_discard)) }
        } })
    if (sizeOpen && snapshot != null) {
        val g = snapshot.geometry
        PhysicalSizeDialog(runCatching { g.physicalWidthMm?.let { MmSize(it, checkNotNull(g.physicalHeightMm)) } }.getOrNull(),
            g.width.toDouble() / g.height, stringResource(R.string.output_original_size), { sizeOpen = false }) {
            sizeOpen = false; vm.physicalSize(it)
        }
    }
    val candidate = state.candidate
    val editorBitmap = state.bitmap
    if (candidate != null && snapshot != null) {
        CompareScreen(snapshot, candidate, vm, { vm.rejectMock() }, {
            vm.applyMock()
            vm.setPanel(EditorPanel.MAIN)
        })
    } else if (panel == EditorPanel.GEOMETRY && snapshot != null && editorBitmap != null) {
        GeometryScreen(snapshot, editorBitmap, vm, { vm.setPanel(EditorPanel.MAIN) }) { geometry ->
            vm.setPanel(EditorPanel.MAIN)
            vm.geometry { geometry }
        }
    } else {
    val index = state.pageIds.indexOf(pageId)
    Scaffold(snackbarHost = { SnackbarHost(snack) },
        topBar = { ScanTopBar(title = { Text(stringResource(R.string.editor_title), maxLines = 1) },
            navigationIcon = { ScanIconButton(ScanIcon.BACK, stringResource(R.string.back), { back() },
                Modifier.testTag("editor-back"), !state.busy) },
            actions = {
                ScanIconButton(ScanIcon.UNDO, stringResource(R.string.action_undo), vm::undo,
                    Modifier.testTag("editor-undo"), enabled && state.canUndo && panel == EditorPanel.MAIN)
                ScanIconButton(ScanIcon.REDO, stringResource(R.string.action_redo), vm::redo,
                    Modifier.testTag("editor-redo"), enabled && state.canRedo && panel == EditorPanel.MAIN)
                ScanIconButton(ScanIcon.CHECK, stringResource(R.string.editor_done), { destination = null; vm.finish(true) },
                    Modifier.testTag("editor-done"), enabled && panel == EditorPanel.MAIN)
            }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (snapshot?.restoration?.actualBackend == "MOCK")
                Text(stringResource(R.string.mock_applied), color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.labelSmall)
            if (snapshot != null) {
                ZoomCanvas(snapshot.revision.id, state.bitmap, state.busy, panel == EditorPanel.MAIN,
                    Modifier.weight(1f).fillMaxWidth()) { vm.renderNative(snapshot) }
            } else {
                Box(Modifier.weight(1f).fillMaxWidth().background(LocalCanvasTone.current.color),
                    contentAlignment = Alignment.Center) {
                    if (state.busy) CircularProgressIndicator()
                    else Surface { Text(stringResource(R.string.preview_failed), Modifier.padding(8.dp)) }
                }
            }
            if (snapshot != null) {
                when (panel) {
                    EditorPanel.ADJUST -> AdjustmentPanel(Adjustment.parse(snapshot.adjustment?.parametersJson), enabled, vm,
                        { closePanel(true) }, { closePanel(false) })
                    EditorPanel.FILTER -> FilterPanel(snapshot, enabled, vm) { closePanel(false) }
                    else -> {
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            ScanIconButton(ScanIcon.PREVIOUS, stringResource(R.string.action_previous),
                                { leave(state.pageIds.getOrNull(index - 1)) }, Modifier.testTag("editor-previous"),
                                enabled && index > 0)
                            Box {
                                TextButton(enabled = enabled, onClick = { pageMenu = true }, modifier = Modifier.testTag("editor-page-count")) {
                                    Text(stringResource(R.string.editor_page_count, (index + 1).coerceAtLeast(1), state.pageIds.size.coerceAtLeast(1)))
                                }
                                DropdownMenu(expanded = pageMenu, onDismissRequest = { pageMenu = false }) {
                                    DropdownMenuItem(text = { Text(stringResource(R.string.output_original_size)) },
                                        onClick = { pageMenu = false; sizeOpen = true }, modifier = Modifier.testTag("editor-size"))
                                }
                            }
                            ScanIconButton(ScanIcon.NEXT, stringResource(R.string.action_next),
                                { leave(state.pageIds.getOrNull(index + 1)) }, Modifier.testTag("editor-next"),
                                enabled && index >= 0 && index < state.pageIds.lastIndex)
                        }
                        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            // Material3's clickable Surface owns both pointer and accessibility actions.
                            // Keep the existing icon, label, equal width and touch target.
                            val cropEnabled = enabled && editorBitmap != null
                            Surface(onClick = {
                                android.util.Log.d("EditorRoute", "Crop entry invoked")
                                vm.setPanel(EditorPanel.GEOMETRY)
                            }, enabled = cropEnabled, modifier = Modifier.weight(1f)
                                .heightIn(min = 72.dp).testTag("editor-tab-0"),
                                shape = MaterialTheme.shapes.medium, color = androidx.compose.ui.graphics.Color.Transparent,
                                contentColor = if (cropEnabled) MaterialTheme.colorScheme.onSurfaceVariant
                                    else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f)) {
                                Column(Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 8.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
                                    ScanGlyph(ScanIcon.CROP)
                                    Text(stringResource(R.string.editor_crop), style = MaterialTheme.typography.labelMedium,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                }
                            }
                            ScanTool(ScanIcon.ADJUST, stringResource(R.string.editor_adjust),
                                { vm.beginAdjustmentPanel(); vm.setPanel(EditorPanel.ADJUST) },
                                Modifier.weight(1f).testTag("editor-tab-1"), enabled && editorBitmap != null)
                            ScanTool(ScanIcon.PALETTE, stringResource(R.string.editor_filters),
                                { vm.setPanel(EditorPanel.FILTER) },
                                Modifier.weight(1f).testTag("editor-tab-2"), enabled && editorBitmap != null)
                            if (vm.mockAvailable) ScanTool(ScanIcon.AI, stringResource(R.string.editor_tool_ai),
                                { vm.setPanel(EditorPanel.MOCK) },
                                Modifier.weight(1f).testTag("editor-tab-3"), enabled && editorBitmap != null)
                        }
                    }
                }
            }
        }
    }
    if (panel == EditorPanel.MOCK && vm.mockAvailable && !state.mockRunning && state.candidate == null) ScanSheet(onDismissRequest = { vm.setPanel(EditorPanel.MAIN) }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.editor_tool_ai), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.mock_notice), color = MaterialTheme.colorScheme.error)
            Button(enabled = enabled, onClick = { vm.startMock() }, modifier = Modifier.fillMaxWidth().testTag("mock-run")) {
                Text(stringResource(R.string.mock_run))
            }
            OutlinedButton(enabled = enabled, onClick = { vm.startMock(true) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.mock_fail))
            }
        }
    }
    }
}

internal data class NativePreview(val bitmap: Bitmap? = null, val failed: Boolean = false)

@Composable
internal fun ZoomCanvas(identity: String, preview: Bitmap?, busy: Boolean, nativeEnabled: Boolean,
    modifier: Modifier = Modifier, render: suspend () -> Bitmap) {
    var zoom by remember(identity) { mutableFloatStateOf(1f) }
    var offset by remember(identity) { mutableStateOf(Offset.Zero) }
    val detail by produceState(NativePreview(), identity, zoom > 1f && nativeEnabled, preview) {
        value = NativePreview()
        if (zoom > 1f && nativeEnabled && preview != null) {
            try { value = NativePreview(render()) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { value = NativePreview(failed = true) }
        }
    }
    Box(modifier.clipToBounds().background(LocalCanvasTone.current.color)
        .pointerInput(identity) {
            detectTransformGestures { _, pan, scale, _ ->
                zoom = (zoom * scale).coerceIn(1f, 8f)
                offset = if (zoom == 1f) Offset.Zero else Offset(
                    (offset.x + pan.x).coerceIn(-size.width * zoom / 2, size.width * zoom / 2),
                    (offset.y + pan.y).coerceIn(-size.height * zoom / 2, size.height * zoom / 2))
            }
        }.pointerInput(identity) {
            detectTapGestures(onDoubleTap = { zoom = if (zoom > 1f) 1f else 2.5f; offset = Offset.Zero })
        }.testTag("editor-canvas"), contentAlignment = Alignment.Center) {
        val bitmap = detail.bitmap ?: preview
        if (bitmap != null) Image(bitmap.asImageBitmap(), stringResource(R.string.preview),
            Modifier.fillMaxSize().padding(8.dp).testTag(if (detail.bitmap != null) "editor-native-${bitmap.width}x${bitmap.height}" else "editor-preview").graphicsLayer {
                scaleX = zoom; scaleY = zoom; translationX = offset.x; translationY = offset.y
            }, contentScale = ContentScale.Fit)
        else if (!busy) Surface { Text(stringResource(R.string.preview_failed), Modifier.padding(8.dp)) }
        if (busy) CircularProgressIndicator()
        if (zoom > 1f && nativeEnabled && detail.bitmap == null && preview != null)
            Surface(Modifier.align(Alignment.BottomCenter).padding(8.dp), shape = MaterialTheme.shapes.small) {
                Text(stringResource(if (detail.failed) R.string.editor_hd_unavailable else R.string.editor_hd_loading),
                    Modifier.padding(8.dp), style = MaterialTheme.typography.labelSmall)
            }
    }
}

@Composable
private fun AdjustmentPanel(value: Adjustment, enabled: Boolean, vm: EditorViewModel, cancel: () -> Unit, done: () -> Unit) {
    Column(Modifier.fillMaxWidth().heightIn(max = 300.dp).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.editor_adjust), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(enabled = enabled, onClick = { vm.adjustment(Adjustment(filter = value.filter)) }) {
                Text(stringResource(R.string.editor_reset))
            }
        }
        AdjustmentSlider(R.string.editor_brightness, value.brightness, -100..100, enabled,
            { vm.previewAdjustment(value.copy(brightness = it)) }) { vm.adjustment(value.copy(brightness = it)) }
        AdjustmentSlider(R.string.editor_contrast, value.contrast, -100..100, enabled,
            { vm.previewAdjustment(value.copy(contrast = it)) }) { vm.adjustment(value.copy(contrast = it)) }
        AdjustmentSlider(R.string.editor_sharpen, value.sharpen, 0..100, enabled,
            { vm.previewAdjustment(value.copy(sharpen = it)) }) { vm.adjustment(value.copy(sharpen = it)) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(enabled = enabled, onClick = cancel, modifier = Modifier.testTag("adjust-cancel")) { Text(stringResource(R.string.cancel)) }
            Button(enabled = enabled, onClick = done, modifier = Modifier.testTag("adjust-done")) { Text(stringResource(R.string.editor_apply)) }
        }
    }
}

@Composable private fun AdjustmentSlider(label: Int, value: Int, range: IntRange, enabled: Boolean, preview: (Int) -> Unit, save: (Int) -> Unit) {
    var current by remember(value) { mutableFloatStateOf(value.toFloat()) }
    Text(stringResource(label) + "  " + current.toInt(), style = MaterialTheme.typography.labelMedium)
    Slider(current, { current = it; preview(it.toInt()) }, enabled = enabled,
        modifier = Modifier.testTag("adjust-slider-$label"),
        valueRange = range.first.toFloat()..range.last.toFloat(), onValueChangeFinished = { save(current.toInt()) })
}

@Composable
private fun FilterPanel(snapshot: RenderSnapshot, enabled: Boolean, vm: EditorViewModel, close: () -> Unit) {
    val value = Adjustment.parse(snapshot.adjustment?.parametersJson)
    val labels = listOf(R.string.editor_original, R.string.editor_enhance, R.string.editor_gray, R.string.editor_bw)
    Column(Modifier.fillMaxWidth().padding(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.editor_filters), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            ScanIconButton(ScanIcon.CHECK, stringResource(R.string.editor_done), close, enabled = enabled)
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PageFilter.entries.forEachIndexed { i, filter ->
                val thumb by produceState<Bitmap?>(null, snapshot.geometry.id, snapshot.restoration?.id, value.copy(filter = filter)) {
                    try { this.value = vm.renderFilter(snapshot, filter) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { this.value = null }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(width = 72.dp, height = 84.dp).background(LocalCanvasTone.current.color),
                        contentAlignment = Alignment.Center) {
                        thumb?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                    }
                    FilterChip(selected = value.filter == filter, enabled = enabled,
                        onClick = { vm.adjustment(value.copy(filter = filter)) },
                        modifier = Modifier.testTag("filter-${filter.name}"),
                        label = { Text(stringResource(labels[i])) },
                        leadingIcon = if (value.filter == filter) { { ScanGlyph(ScanIcon.CHECK) } } else null)
                }
            }
        }
    }
}

@Composable private fun MockProgressDialog(event:RestorationEvent?,cancel:()->Unit){
    ScanDialog(onDismissRequest=cancel,title={Text(stringResource(R.string.mock_title))},
        text={Column(verticalArrangement=Arrangement.spacedBy(12.dp)){
            Text(stringResource(R.string.mock_notice))
            when(event){
                is RestorationEvent.Progress->{
                    LinearProgressIndicator(progress={event.completed.toFloat()/event.total},modifier=Modifier.fillMaxWidth())
                    Text(stringResource(R.string.mock_progress,event.completed,event.total))
                }
                else->{
                    LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
                    Text(stringResource(when(event){
                        RestorationEvent.LoadingModel->R.string.mock_loading
                        RestorationEvent.Saving->R.string.mock_saving
                        else->R.string.mock_preparing
                    }))
                }
            }
        }},
        confirmButton={TextButton(onClick=cancel){Text(stringResource(R.string.cancel))}})
}


@Composable
private fun CompareScreen(snapshot: RenderSnapshot, candidate: RestorationCandidate, vm: EditorViewModel,
    reject: () -> Unit, apply: () -> Unit) {
    var mode by rememberSaveable(candidate.row.id) { mutableIntStateOf(0) }
    var split by rememberSaveable(candidate.row.id) { mutableFloatStateOf(.5f) }
    var zoom by remember(candidate.row.id) { mutableFloatStateOf(1f) }
    var offset by remember(candidate.row.id) { mutableStateOf(Offset.Zero) }
    val native by produceState<Pair<Bitmap, Bitmap>?>(null, candidate.row.id, zoom > 1f) {
        value = null
        if (zoom > 1f) try { value = vm.renderComparison(snapshot, candidate) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { value = null }
    }
    val before = (native?.first ?: candidate.before).asImageBitmap()
    val after = (native?.second ?: candidate.after).asImageBitmap()
    BackHandler { reject() }
    Scaffold(topBar = { ScanTopBar(title = { Text(stringResource(R.string.mock_compare), maxLines = 1) },
        navigationIcon = { ScanIconButton(ScanIcon.BACK, stringResource(R.string.back), reject) }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Text(stringResource(R.string.mock_notice), color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(8.dp), style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(R.string.mock_split, R.string.mock_before, R.string.mock_after, R.string.mock_side).forEachIndexed { i, label ->
                    FilterChip(selected = mode == i, onClick = { mode = i }, label = { Text(stringResource(label)) })
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().clipToBounds().background(LocalCanvasTone.current.color)
                .pointerInput(candidate.row.id) {
                    detectTransformGestures { _, pan, scale, _ ->
                        zoom = (zoom * scale).coerceIn(1f, 8f)
                        offset = if (zoom == 1f) Offset.Zero else offset + pan
                    }
                }.pointerInput(candidate.row.id) {
                    detectTapGestures(onDoubleTap = { zoom = if (zoom > 1f) 1f else 2.5f; offset = Offset.Zero })
                }, contentAlignment = Alignment.Center) {
                val transform = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = zoom; scaleY = zoom; translationX = offset.x; translationY = offset.y
                }
                if (mode == 3) Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(Modifier.weight(1f).fillMaxHeight().clipToBounds()) { Image(before, null, transform, contentScale = ContentScale.Fit) }
                    Box(Modifier.weight(1f).fillMaxHeight().clipToBounds()) { Image(after, null, transform, contentScale = ContentScale.Fit) }
                } else {
                    Image(if (mode == 2) after else before, null, transform, contentScale = ContentScale.Fit)
                    if (mode == 0) {
                        val density = LocalDensity.current
                        val viewportW = constraints.maxWidth.toFloat()
                        val viewportH = constraints.maxHeight.toFloat()
                        val aspect = before.width.toFloat() / before.height
                        val fittedW = minOf(viewportW, viewportH * aspect)
                        val fittedH = fittedW / aspect
                        val imageW = fittedW * zoom
                        val imageH = fittedH * zoom
                        val left = (viewportW - imageW) / 2 + offset.x
                        val top = (viewportH - imageH) / 2 + offset.y
                        val x = left + imageW * split
                        val handleY = (top + imageH / 2).coerceIn(0f, viewportH)
                        val handleRadius = with(density) { 24.dp.toPx() }
                        val latestWidth by rememberUpdatedState(imageW)
                        Box(Modifier.fillMaxSize().drawWithContent {
                            clipRect(left = left, top = top, right = x, bottom = top + imageH) {
                                this@drawWithContent.drawContent()
                            }
                        }) { Image(after, null, transform, contentScale = ContentScale.Fit) }
                        Canvas(Modifier.fillMaxSize()) {
                            val visibleTop = top.coerceAtLeast(0f)
                            val visibleBottom = (top + imageH).coerceAtMost(size.height)
                            if (visibleBottom > visibleTop)
                                drawLine(androidx.compose.ui.graphics.Color.White, Offset(x, visibleTop),
                                    Offset(x, visibleBottom), 2.dp.toPx())
                        }
                        if (x in 0f..viewportW && top < viewportH && top + imageH > 0f) {
                            val description = stringResource(R.string.editor_compare_handle)
                            Box(Modifier.align(Alignment.TopStart).offset {
                                IntOffset((x - handleRadius).roundToInt(), (handleY - handleRadius).roundToInt())
                            }.size(48.dp).testTag("compare-handle")
                                .semantics { contentDescription = description }
                                .pointerInput(candidate.row.id) {
                                    detectDragGestures { change, delta ->
                                        change.consume()
                                        if (latestWidth > 0f) split = (split + delta.x / latestWidth).coerceIn(0f, 1f)
                                    }
                                }, contentAlignment = Alignment.Center) {
                                Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer) {
                                    Row(Modifier.padding(2.dp)) { ScanGlyph(ScanIcon.PREVIOUS); ScanGlyph(ScanIcon.NEXT) }
                                }
                            }
                        }
                    }
                }
                if (zoom > 1f && native == null) Surface(Modifier.align(Alignment.BottomCenter).padding(8.dp)) {
                    Text(stringResource(R.string.editor_compare_hd_pending), Modifier.padding(8.dp), style = MaterialTheme.typography.labelSmall)
                }
            }
            Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.mock_before)); Text(stringResource(R.string.mock_after))
            }
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = reject, modifier = Modifier.weight(1f).testTag("mock-reject")) { Text(stringResource(R.string.editor_discard)) }
                Button(onClick = apply, modifier = Modifier.weight(1f).testTag("mock-apply")) { Text(stringResource(R.string.mock_apply)) }
            }
        }
    }
}
