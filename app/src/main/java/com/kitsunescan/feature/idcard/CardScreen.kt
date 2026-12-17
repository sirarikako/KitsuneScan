package com.kitsunescan.feature.idcard

import android.app.Activity
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.R
import com.kitsunescan.core.data.PageRow
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.output.Paper
import com.kitsunescan.engine.renderer.RenderSpec
import com.kitsunescan.feature.documents.PageThumbnail
import kotlinx.coroutines.*
import java.time.LocalDate

internal class CardSession(val documentId: String, val initial: List<String>) {
    var faces by mutableStateOf(Faces())
    var images by mutableStateOf(emptyMap<String, CardPreview>())
    var initialized by mutableStateOf(false)
    var paper by mutableStateOf(Paper.A4)
    var mark by mutableStateOf(Mark())

    fun replace(next: Faces, added: List<CardPreview> = emptyList()) {
        val used = next.occupied.map { it.id }
        images = (images + added.associateBy { it.face.id }).filterKeys { it in used }
        faces = next
    }
}

internal class CardPreview(val source: RenderSnapshot, val bitmap: Bitmap) {
    val face = Face(source.page.id, source.geometry.width, source.geometry.height)
}

@Composable
internal fun CardLayoutScreen(activity: Activity, data: ScanData, session: CardSession, close: () -> Unit) {
    val flow = remember(session) { data.documents.observePages(session.documentId) }
    val pages by flow.collectAsStateWithLifecycle(emptyList())
    var picking by remember { mutableStateOf<Side?>(null) }
    var sharing by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(!session.initialized) }
    var loadFailure by remember { mutableStateOf<Int?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var output by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val busy = output != null
    val enabled = !busy && !loading
    val faces = session.faces
    val mark = session.mark
    var today by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(mark.enabled && mark.date) {
        if (mark.enabled && mark.date) while (isActive) {
            today = LocalDate.now()
            delay(30_000L)
        }
    }
    val plan = CardPlan(faces, session.paper.mm, mark.lines(today))
    val warning = when {
        faces.occupied.isEmpty() -> null
        session.images.values.any { it.source.restoration?.actualBackend == "MOCK" } -> R.string.output_mock_error
        !plan.fits() -> R.string.card_no_space
        !faces.occupied.all { it.compatible } -> R.string.card_wrong_ratio
        else -> null
    }
    val canOutput = enabled && faces.occupied.isNotEmpty() && warning == null

    suspend fun load(ids: List<String>, side: Side?) {
        loading = true
        loadFailure = null
        try {
            val rows = data.documents.outputSnapshots(session.documentId, ids.toSet()).associateBy { it.page.id }
            val items = ids.map { id ->
                val source = rows.getValue(id)
                CardPreview(source, data.renderer.render(source, RenderSpec(maxEdge = 1024)))
            }
            currentCoroutineContext().ensureActive()
            val next = if (side == null) Faces(items.first().face, items.getOrNull(1)?.face)
                else session.faces.put(side, items.single().face)
            session.replace(next, items)
            session.initialized = true
        } catch (e: CancellationException) { throw e }
        catch (_: OutOfMemoryError) { loadFailure = R.string.card_memory }
        catch (_: Exception) { loadFailure = R.string.preview_failed }
        finally { loading = false }
    }
    LaunchedEffect(session, attempt) {
        if (!session.initialized) load(session.initial, null)
    }

    fun deliver(action: CardAction) {
        if (output != null || !canOutput) return
        val actual = plan.copy(lines = mark.lines(LocalDate.now()))
        val selected = session.images.mapValues { it.value.source }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var message: Int? = null
            try {
                // Refuse a stale preview if a background task updated either saved page.
                val heads = data.documents.outputSnapshots(session.documentId, selected.keys)
                if (heads.any { it.revision.id != selected.getValue(it.page.id).revision.id }) {
                    message = R.string.card_changed
                } else {
                    deliverCard(activity, data, action, actual, selected)
                    if (action == CardAction.SAVE) message = R.string.card_saved
                }
            } catch (e: CancellationException) {
                message = R.string.output_cancelled
                throw e
            } catch (_: OutOfMemoryError) { message = R.string.card_memory }
            catch (_: Exception) { message = R.string.output_failed }
            finally {
                output = null
                message?.let { id -> scope.launch { snackbar.showSnackbar(activity.getString(id)) } }
            }
        }
        output = job
        job.start()
    }
    val back: () -> Unit = { output?.let { it.cancel() } ?: close() }
    BackHandler(onBack = back)
    Scaffold(
        modifier = Modifier.imePadding(),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            ScanTopBar(title = { Text(stringResource(R.string.card_layout_title)) },
                navigationIcon = { ScanIconButton(ScanIcon.BACK, stringResource(R.string.back), back,
                    Modifier.testTag("card-back")) })
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            BottomAppBar {
                ScanTool(ScanIcon.EXPORT, stringResource(R.string.card_save), { deliver(CardAction.SAVE) },
                    Modifier.weight(1f).testTag("card-save"), canOutput)
                ScanTool(ScanIcon.SHARE, stringResource(R.string.output_share), { sharing = true },
                    Modifier.weight(1f).testTag("card-share"), canOutput)
                ScanTool(ScanIcon.PRINT, stringResource(R.string.output_print), { deliver(CardAction.PRINT) },
                    Modifier.weight(1f).testTag("card-print"), canOutput)
            }
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            Box(Modifier.fillMaxWidth().height(4.dp)) {
                if (loading || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            if (busy) TextButton(onClick = { output?.cancel() }, modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(R.string.cancel))
            }
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = ScanSpacing.page).padding(bottom = 24.dp)) {
                loadFailure?.let {
                    Text(stringResource(it), color = MaterialTheme.colorScheme.error)
                    if (!session.initialized) TextButton(onClick = { attempt++ }) {
                        Text(stringResource(R.string.retry))
                    }
                }
                for (side in Side.entries) {
                    if (side == Side.BACK) {
                        FilledTonalIconButton(onClick = { session.replace(faces.swap()) },
                            modifier = Modifier.align(Alignment.CenterHorizontally).testTag("card-swap"),
                            enabled = enabled && faces.occupied.isNotEmpty()) {
                            Icon(painterResource(R.drawable.ic_card_swap), stringResource(R.string.card_swap))
                        }
                    }
                    val face = faces[side]
                    val preview = face?.let { session.images[it.id] }
                    FaceSlot(side, face, preview, plan.lines, enabled && session.initialized,
                        pick = { picking = side },
                        rotate = { if (face != null) session.replace(faces.put(side, face.rotate())) },
                        remove = { session.replace(faces.put(side, null)); loadFailure = null })
                }
                warning?.let {
                    Text(stringResource(it), color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("card-warning").padding(top = 8.dp))
                }
                Spacer(Modifier.height(16.dp))
                CardOptions(session.paper, mark, enabled, { session.paper = it }, { session.mark = it })
            }
        }
    }
    picking?.let { side ->
        CardPicker(data, pages, faces, dismiss = { picking = null }) { page ->
            picking = null
            scope.launch { load(listOf(page.id), side) }
        }
    }
    if (sharing) ScanSheet(onDismissRequest = { sharing = false }, skipPartiallyExpanded = true) {
        for (action in listOf(CardAction.PNG, CardAction.PDF)) {
            ListItem(headlineContent = { Text(action.name) },
                leadingContent = { ScanGlyph(if (action == CardAction.PNG) ScanIcon.IMAGES else ScanIcon.PDF) },
                modifier = Modifier.fillMaxWidth().testTag("card-share-" + action.name).clickable {
                    sharing = false
                    deliver(action)
                })
        }
    }
}

@Composable
private fun FaceSlot(side: Side, face: Face?, preview: CardPreview?, lines: List<String>,
                     enabled: Boolean, pick: () -> Unit, rotate: () -> Unit, remove: () -> Unit) {
    val tag = "card-" + side.name
    val title = stringResource(if (side == Side.FRONT) R.string.card_front else R.string.card_back)
    val label = if (preview == null) title else stringResource(R.string.card_page, title,
        preview.source.page.position + 1)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f).testTag("$tag-label"))
        ScanIconButton(ScanIcon.ROTATE, stringResource(R.string.card_rotate, title), rotate,
            Modifier.testTag("$tag-rotate"), enabled && face != null)
        ScanIconButton(ScanIcon.CLOSE, stringResource(R.string.card_remove, title), remove,
            Modifier.testTag("$tag-remove"), enabled && face != null)
    }
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth().aspectRatio(identityCard.aspect.toFloat())
            .testTag(tag).semantics { contentDescription = label }.clickable(enabled, role = Role.Button, onClick = pick)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (preview != null && face != null) {
                Canvas(Modifier.fillMaxSize().padding(8.dp)) {
                    drawIntoCanvas {
                        drawFace(it.nativeCanvas, preview.bitmap, face,
                            android.graphics.RectF(0f, 0f, size.width, size.height), lines)
                    }
                }
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    ScanGlyph(ScanIcon.ADD)
                    Text(stringResource(R.string.card_pick))
                }
            }
        }
    }
}

@Composable
private fun CardPicker(data: ScanData, pages: List<PageRow>, faces: Faces,
                       dismiss: () -> Unit, choose: (PageRow) -> Unit) {
    ScanSheet(onDismissRequest = dismiss, skipPartiallyExpanded = true) {
        Text(stringResource(R.string.card_pick), style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(16.dp))
        LazyVerticalGrid(columns = GridCells.Adaptive(116.dp), modifier = Modifier.fillMaxWidth()
            .heightIn(max = 460.dp), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(pages, key = { it.id }) { page ->
                val used = faces.occupied.any { it.id == page.id }
                Surface(Modifier.testTag("card-pick-" + page.id).clickable(enabled = !used, role = Role.Button) {
                    choose(page)
                }, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        PageThumbnail(data, page, Modifier.fillMaxWidth().height(100.dp))
                        Text(stringResource(if (used) R.string.card_used else R.string.card_number,
                            page.position + 1), modifier = Modifier.padding(8.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun CardOptions(paper: Paper, mark: Mark, enabled: Boolean,
                        changePaper: (Paper) -> Unit, changeMark: (Mark) -> Unit) {
    val focus = LocalFocusManager.current
    var menu by remember { mutableStateOf(false) }
    val background = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column {
            ListItem(headlineContent = { Text(stringResource(R.string.card_dimensions)) },
                supportingContent = { Text("85.60 × 53.98 mm") }, colors = background)
            Box {
                ListItem(headlineContent = { Text(stringResource(R.string.card_paper)) },
                    supportingContent = { Text(paper.name.replace('_', ' ')) },
                    trailingContent = { ScanGlyph(ScanIcon.EXPAND_MORE) }, colors = background,
                    modifier = Modifier.testTag("card-paper").clickable(enabled) { menu = true })
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    Paper.entries.forEach { option ->
                        DropdownMenuItem(text = { Text(option.name.replace('_', ' ')) },
                            onClick = { menu = false; changePaper(option) },
                            trailingIcon = { if (paper == option) ScanGlyph(ScanIcon.CHECK) })
                    }
                }
            }
            ListItem(headlineContent = { Text(stringResource(R.string.card_watermark)) },
                trailingContent = { Switch(mark.enabled, null, enabled = enabled) }, colors = background,
                modifier = Modifier.testTag("card-mark").toggleable(mark.enabled, enabled, Role.Switch) {
                    changeMark(mark.copy(enabled = it))
                })
            if (mark.enabled) {
                ListItem(headlineContent = { Text(stringResource(R.string.card_date)) },
                    trailingContent = { Checkbox(mark.date, null, enabled = enabled) }, colors = background,
                    modifier = Modifier.testTag("card-date").toggleable(mark.date, enabled, Role.Checkbox) {
                        changeMark(mark.copy(date = it))
                    })
                ListItem(headlineContent = { Text(stringResource(R.string.card_limit)) },
                    trailingContent = { Checkbox(mark.restricted, null, enabled = enabled) }, colors = background,
                    modifier = Modifier.testTag("card-limit").toggleable(mark.restricted, enabled, Role.Checkbox) {
                        changeMark(mark.copy(restricted = it))
                    })
                if (mark.restricted) OutlinedTextField(
                    value = mark.purpose, singleLine = true, enabled = enabled,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                    onValueChange = { changeMark(mark.copy(purpose = it.replace('\n', ' ').replace('\r', ' '))) },
                    label = { Text(stringResource(R.string.card_purpose)) },
                    modifier = Modifier.fillMaxWidth().padding(16.dp).testTag("card-purpose"))
            }
        }
    }
}
