package com.kitsunescan.feature.idcard

import android.app.Activity
import android.graphics.Bitmap
import android.view.WindowInsets as AndroidWindowInsets
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.R
import com.kitsunescan.core.data.DocumentRow
import com.kitsunescan.core.data.PageRow
import com.kitsunescan.core.data.RenderSnapshot
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.output.Paper
import com.kitsunescan.engine.renderer.RenderSpec
import com.kitsunescan.feature.documents.LocalDocumentPreviews
import com.kitsunescan.feature.documents.PageThumbnail
import com.kitsunescan.feature.documents.forDetail
import kotlinx.coroutines.*
import java.time.LocalDate
import kotlin.math.roundToInt

internal class CardSession(val documentId: String?, val initial: List<String>) {
    var request by mutableStateOf<PhotoRequest?>(null)
    var faces by mutableStateOf(Faces())
    var images by mutableStateOf(emptyMap<String, CardPreview>())
    // Restored with this in-memory session across Activity recreation, never persisted.
    var pendingInitial by mutableStateOf(Side.entries.zip(initial).toMap())
    var type by mutableStateOf(CardType.ID)
    var custom by mutableStateOf(CustomCard())
    val spec get() = type.resolve(custom)
    var paper by mutableStateOf(Paper.A4)
    var mark by mutableStateOf(Mark())

    fun replace(next: Faces, added: List<CardPreview> = emptyList()) {
        val used = next.occupied.map { it.id }
        val old = images
        val retained = (old + added.associateBy { it.face.id }).filterKeys { it in used }
        images = retained
        faces = next
        old.forEach { (id, preview) -> if (retained[id] !== preview) preview.release() }
    }
}

// Owned by one session on the main thread. A display list may outlive its composable:
// drop our reference after drawing, but never recycle a bitmap handed to RenderThread.
internal class CardPreview private constructor(
    val source: RenderSnapshot?, val photo: CardPhoto?, bitmap: Bitmap, val face: Face
) {
    constructor(source: RenderSnapshot, bitmap: Bitmap, target: CardSpec = CardType.ID.resolve()) :
        this(source, null, bitmap, Face(source.page.id, source.geometry.width, source.geometry.height,
            target.initialTurns(source.geometry.width, source.geometry.height)))

    constructor(photo: CardPhoto, bitmap: Bitmap, target: CardSpec) :
        this(null, photo, bitmap, Face(photo.id, photo.width, photo.height,
            target.initialTurns(photo.width, photo.height)))

    private var image: Bitmap? = bitmap
    private var corrected by mutableStateOf<Bitmap?>(null)
    var applied by mutableStateOf<LightingOptions?>(null)
        private set

    fun original(): Bitmap {
        submitted = true
        return checkNotNull(image)
    }
    var lighting: CardLighting? = null
        private set
    private var submitted = false

    suspend fun prepareLighting(options: LightingOptions = LightingOptions()) {
        val source = checkNotNull(image)
        val (field, result) = withContext(Dispatchers.Default) {
            val next = CardLighting.estimate(source, options)
            next to next?.corrected(source)
        }
        lighting = field
        corrected = result
        applied = options
    }

    fun draw(canvas: android.graphics.Canvas, face: Face, box: android.graphics.RectF, lines: List<String>) {
        val picture = image ?: return
        submitted = true
        drawFace(canvas, if (face.lightingEnabled) corrected ?: picture else picture, face, box, lines)
    }

    fun release() {
        if (!submitted) {
            image?.recycle()
            corrected?.recycle()
        }
        corrected = null
        image = null
    }
}

private enum class CardMenu(val tag: String, val image: Int, val pdf: Int) {
    SAVE("card-save", R.string.card_save_album, R.string.card_save_pdf),
    SHARE("card-share", R.string.card_share_image, R.string.card_share_pdf)
}

// Shared by the toolbar and the outer navigation host. Check live state even when
// the user starts output and presses Back before the next recomposition.
internal class CardOutputState(val pdf: CardPdfSave) {
    var job by mutableStateOf<Job?>(null)
    val busy get() = job != null || pdf.busy

    fun back(close: () -> Unit) {
        if (pdf.busy) pdf.cancel() else job?.cancel() ?: close()
    }
}

@Composable
internal fun CardLayoutScreen(activity: Activity, data: ScanData, session: CardSession,
                              work: CardOutputState, close: () -> Unit) {
    val pdfSave = work.pdf
    var picking by remember { mutableStateOf<Side?>(null) }
    var menu by remember { mutableStateOf<CardMenu?>(null) }
    val initialErrors = remember(session) { mutableStateMapOf<Side, Int>() }
    var replacementError by remember(session) { mutableStateOf<Int?>(null) }
    var replacing by remember(session) { mutableStateOf(false) }
    var generation by remember(session) { mutableIntStateOf(0) }
    var attempt by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(pdfSave.notice) {
        pdfSave.notice?.let { snackbar.showSnackbar(activity.getString(it), withDismissAction = true); pdfSave.notice = null }
    }
    val spec = session.spec
    var tuning by remember { mutableStateOf<Face?>(null) }
    var options by remember(session) { mutableStateOf(LightingOptions.read(activity)) }
    var lightingError by remember { mutableStateOf<Int?>(null) }
    val refreshing = session.images.values.any { it.applied != options }
    LaunchedEffect(session.images, options, attempt) {
        lightingError = null
        try {
            for (preview in session.images.values) {
                if (preview.applied != options) {
                    preview.original() // keep the bitmap alive across cancellation and session release
                    preview.prepareLighting(options)
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: OutOfMemoryError) { lightingError = R.string.card_memory }
        catch (_: Exception) { lightingError = R.string.preview_failed }
    }
    tuning?.let { face ->
        LightingDialog(data, session.images.getValue(face.id).original(), face, spec) {
            tuning = null
            options = LightingOptions.read(activity)
        }
    }
    val busy = work.busy
    val pending = session.pendingInitial.filterKeys { it == Side.FRONT || spec.doubleSided }
    val initialError = pending.keys.firstNotNullOfOrNull { initialErrors[it] }
    val loadFailure = initialError ?: lightingError ?: replacementError
    val loading = (refreshing && lightingError == null) || session.request != null || replacing || pending.keys.any { it !in initialErrors }
    val enabled = !busy && (!refreshing || lightingError != null) && session.request == null && !replacing && pending.isEmpty()
    val faces = spec.active(session.faces)
    val scroll = rememberScrollState()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var pendingReplacement by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(session.type) { scroll.scrollTo(0) }
    val mark = session.mark
    var today by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(mark.date) {
        if (mark.date) while (isActive) {
            today = LocalDate.now()
            delay(30_000L)
        }
    }
    val plan = CardPlan(faces, session.paper.mm, mark.lines(today), spec)
    // Only visible slots subscribe to committed version changes. Recheck atomically at export.
    val visible = faces.occupied.map { session.images.getValue(it.id) }
    val activeSources = visible.mapNotNull { it.source }.associateBy { it.page.id }
    val photos = visible.mapNotNull { it.photo }.associateBy { it.id }
    var stale = false
    for ((id, source) in activeSources) key(id) {
        val head by remember(data, id) { data.documents.observeHead(id) }.collectAsStateWithLifecycle(
            com.kitsunescan.core.data.PageHeadRow(id, source.revision.id))
        if (head?.revisionId != source.revision.id) stale = true
    }
    val warning = when {
        session.type == CardType.CUSTOM && !session.custom.valid -> R.string.card_invalid_size
        !plan.fits() -> R.string.card_paper_fit
        stale -> R.string.card_changed
        activeSources.values.any { it.restoration?.actualBackend == "MOCK" } -> R.string.output_mock_error
        else -> null
    }
    val canOutput = enabled && !refreshing && faces.occupied.isNotEmpty() && warning == null

    suspend fun loadFace(id: String, side: Side, selectionSpec: CardSpec, ticket: Int?) {
        var owned: CardPreview? = null
        try {
            val source = data.documents.renderSnapshot(id)
            val bitmap = data.renderer.render(source, RenderSpec(maxEdge = 1024))
            val preview = try { CardPreview(source, bitmap, selectionSpec) } catch (failure: Throwable) {
                bitmap.recycle(); throw failure
            }
            owned = preview
            preview.prepareLighting(options)
            currentCoroutineContext().ensureActive()
            if (ticket != null && ticket != generation) return
            if (ticket == null && session.pendingInitial[side] != id) return
            session.replace(session.faces.assign(side, preview.face, selectionSpec), listOf(preview))
            owned = null
            // A deferred hidden selection may have just moved to the visible slot.
            session.pendingInitial = session.pendingInitial.filterNot { it.value == id }
            initialErrors.remove(side)
        } catch (e: CancellationException) { throw e }
        catch (failure: Throwable) {
            val label = when (failure) {
                is OutOfMemoryError -> R.string.card_memory
                is Exception -> R.string.preview_failed
                else -> throw failure
            }
            if (ticket == null) initialErrors[side] = label
            else if (ticket == generation) replacementError = label
        } finally {
            owned?.release()
            if (ticket != null && ticket == generation) replacing = false
        }
    }
    // Each initial page has its own lifecycle: hiding the second slot cancels its
    // in-flight preview and never delays or invalidates single-sided front output.
    for ((side, id) in pending) key(side) {
        LaunchedEffect(session, id, attempt) {
            initialErrors.remove(side)
            loadFace(id, side, CardType.ID.resolve(), null)
        }
    }

    fun deliver(action: CardAction, saveFile: Boolean = false) {
        if (work.busy || !canOutput) return
        val actual = plan.copy(lines = mark.lines(LocalDate.now()),
            lighting = visible.mapNotNull { item -> item.lighting?.let { item.face.id to it } }.toMap())
        val selected = activeSources
        if (saveFile) {
            pdfSave.prepare(data, actual, selected, photos)
            return
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var message: Int? = null
            val saved = java.util.concurrent.atomic.AtomicBoolean(false)
            try {
                // Refuse a stale preview if a background task updated either saved page.
                if (!data.cardPagesCurrent(selected)) {
                    message = R.string.card_changed
                } else {
                    deliverCard(activity, data, action, actual, selected, photos) { saved.set(true) }
                }
            } catch (e: CancellationException) {
                message = R.string.output_cancelled
                throw e
            } catch (_: OutOfMemoryError) { message = R.string.card_memory }
            catch (_: Exception) { message = R.string.output_failed }
            finally {
                // Cancelling the dispatcher handoff cannot undo a published MediaStore row.
                if (saved.get()) message = R.string.card_saved
                work.job = null
                message?.let { id -> scope.launch { snackbar.showSnackbar(activity.getString(id), withDismissAction = true) } }
            }
        }
        work.job = job
        job.start()
    }
    val back: () -> Unit = { work.back(close) }
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            Column {
                ScanTopBar(title = { Text(stringResource(R.string.card_layout_title)) },
                    navigationIcon = { ScanIconButton(ScanIcon.BACK, stringResource(R.string.back), back,
                        Modifier.testTag("card-back")) })
                CardTemplateTabs(session.type, !busy && session.request == null) { type ->
                    if (type != session.type) {
                        focus.clearFocus()
                        keyboard?.hide()
                        // Initial selections belong to every template; discard only an obsolete replacement.
                        generation++
                        pendingReplacement?.cancel()
                        replacing = false
                        replacementError = null
                        picking = null
                        session.type = type
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            // Leave the window and the top bar at full size. imePadding consumes the IME
            // here; Material handles only any remaining navigation bar inset. Scaffold
            // then passes the measured bottom area to the scrolling content exactly once.
            BottomAppBar(modifier = Modifier.imePadding().testTag("card-bottom-bar")) {
                ScanTool(ScanIcon.EXPORT, stringResource(R.string.card_save), { menu = CardMenu.SAVE },
                    Modifier.weight(1f).testTag("card-save"), canOutput)
                ScanTool(ScanIcon.SHARE, stringResource(R.string.output_share), { menu = CardMenu.SHARE },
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
            if (busy) TextButton(onClick = back, modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(R.string.cancel))
            }
            Column(Modifier.fillMaxWidth().testTag("card-scroll").verticalScroll(scroll)
                .padding(horizontal = ScanSpacing.page).padding(bottom = 24.dp)) {
                loadFailure?.let {
                    Text(stringResource(it), color = MaterialTheme.colorScheme.error)
                    if (initialError != null || lightingError != null) TextButton(onClick = { attempt++ }) {
                        Text(stringResource(R.string.retry))
                    }
                }
                for (side in plan.slots.keys) {
                    if (side == Side.BACK) Spacer(Modifier.height(8.dp))
                    val face = faces[side]
                    val preview = face?.let { session.images[it.id] }
                    FaceSlot(spec, side, face, preview, plan.lines, enabled,
                        swap = if (side == Side.BACK) ({ session.replace(faces.swap()) }) else null,
                        swapEnabled = faces.occupied.isNotEmpty(),
                        pick = { picking = side },
                        tune = { tuning = face },
                        lighting = { value ->
                            if (face != null) session.replace(session.faces.put(side, face.copy(lightingEnabled = value)))
                        },
                        rotate = { if (face != null) session.replace(session.faces.put(side, face.rotate())) },
                        remove = { session.replace(session.faces.put(side, null)); replacementError = null })
                }
                warning?.let {
                    Text(stringResource(it), color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("card-warning").padding(top = 8.dp))
                }
                Spacer(Modifier.height(8.dp))
                CardOptions(spec, session.custom, { session.custom = it }, session.paper, mark, enabled,
                    { session.paper = it }, { session.mark = it })
            }
        }
    }
    val capture = rememberCardCapture(activity, session,
        failed = { replacementError = R.string.preview_failed },
        received = { side, file, uri ->
            val ticket = ++generation
            replacing = true
            replacementError = null
            pendingReplacement = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val photo = withContext(Dispatchers.IO) {
                        if (file != null) CardPhoto.read(file)
                        else checkNotNull(activity.contentResolver.openInputStream(checkNotNull(uri))).use {
                            CardPhoto.read(it)
                        }
                    }
                    val bitmap = withContext(Dispatchers.Default) { photo.decode(1024) }
                    val preview = CardPreview(photo, bitmap, spec)
                    try {
                        preview.prepareLighting(options)
                        if (generation != ticket) return@launch
                        session.replace(session.faces.assign(side, preview.face, spec), listOf(preview))
                    } finally {
                        if (session.images[photo.id] !== preview) preview.release()
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: OutOfMemoryError) { replacementError = R.string.card_memory }
                catch (_: Exception) { replacementError = R.string.preview_failed }
                finally {
                    file?.delete()
                    if (generation == ticket) replacing = false
                }
            }
        })
    picking?.let { side ->
        CardPicker(data, session.documentId, faces, dismiss = { picking = null },
            capture = { source -> picking = null; capture(side, source) }) { page ->
            picking = null
            val parked = session.faces.back
            if (!spec.doubleSided && side == Side.FRONT && parked != null && parked.id == page.id) {
                // This image is already loaded: move its actual rotation and transfer ownership.
                session.replace(session.faces.assign(side, parked, spec))
                replacementError = null
            } else {
                val ticket = ++generation
                replacing = true
                replacementError = null
                pendingReplacement = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    loadFace(page.id, side, spec, ticket)
                }
            }
        }
    }
    menu?.let { current ->
        ScanSheet(onDismissRequest = { menu = null }, skipPartiallyExpanded = true) {
            for (format in listOf(CardAction.PNG, CardAction.PDF)) {
                val image = format == CardAction.PNG
                ListItem(headlineContent = { Text(stringResource(if (image) current.image else current.pdf)) },
                    leadingContent = { ScanGlyph(if (image) ScanIcon.IMAGES else ScanIcon.PDF) },
                    modifier = Modifier.fillMaxWidth().testTag(current.tag + "-" + format.name).clickable {
                        if (menu != current) return@clickable
                        menu = null
                        if (current == CardMenu.SHARE) deliver(format)
                        else deliver(CardAction.SAVE, saveFile = !image)
                    })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LightingToggle(title: String, tag: String, checked: Boolean, enabled: Boolean,
                           change: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(stringResource(R.string.light_title)) } },
        state = rememberTooltipState()
    ) {
        IconToggleButton(
            checked = checked, onCheckedChange = change, enabled = enabled,
            modifier = Modifier.size(ScanSpacing.touch).testTag("$tag-lighting"),
            shape = androidx.compose.foundation.shape.CircleShape,
            colors = IconButtonDefaults.iconToggleButtonColors(
                contentColor = colors.onSurfaceVariant,
                checkedContainerColor = colors.primaryContainer,
                checkedContentColor = colors.onPrimaryContainer
            )
        ) {
            Icon(painterResource(R.drawable.ic_card_sun),
                stringResource(R.string.card_lighting_description, title))
        }
    }
}

@Composable
private fun FaceSlot(spec: CardSpec, side: Side, face: Face?, preview: CardPreview?, lines: List<String>,
                     enabled: Boolean, swap: (() -> Unit)?, swapEnabled: Boolean,
                     tune: () -> Unit, lighting: (Boolean) -> Unit, pick: () -> Unit, rotate: () -> Unit, remove: () -> Unit) {
    val tag = "card-" + side.name
    val title = stringResource(spec.name(side))
    val label = when {
        preview == null -> title
        preview.source != null -> stringResource(R.string.card_page, title, preview.source.page.position + 1)
        else -> "$title · " + stringResource(R.string.card_temporary)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.titleMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).testTag("$tag-label"))
        if (face != null) {
            LightingToggle(title, tag, face.lightingEnabled, enabled, lighting)
            ScanIconButton(ScanIcon.SETTINGS, stringResource(R.string.light_title), tune,
                Modifier.testTag("$tag-tune"), enabled)
        }
        if (swap != null) IconButton(onClick = swap, enabled = enabled && swapEnabled,
            modifier = Modifier.testTag("card-swap")) {
            Icon(painterResource(R.drawable.ic_card_swap), stringResource(R.string.card_swap))
        }
        ScanIconButton(ScanIcon.ROTATE, stringResource(R.string.card_rotate, title), rotate,
            Modifier.testTag("$tag-rotate"), enabled && face != null)
        ScanIconButton(ScanIcon.CLOSE, stringResource(R.string.card_remove, title), remove,
            Modifier.testTag("$tag-remove"), enabled && face != null)
    }
    val aspect = spec.size.aspect
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        // Resolve the limiting edge in real pixels first. Independently rounding two
        // Dp values can add an extra pixel of error at fractional device densities.
        val density = LocalDensity.current
        val maxHeightPx = with(density) { 180.dp.roundToPx() }
        val maxWidthPx = constraints.maxWidth
        val (wPx, hPx) = if (maxHeightPx * aspect <= maxWidthPx)
            (maxHeightPx * aspect).roundToInt() to maxHeightPx
        else maxWidthPx to (maxWidthPx / aspect).roundToInt()
        val frameWidth = with(density) { wPx.coerceAtLeast(1).toDp() }
        val frameHeight = with(density) { hPx.coerceAtLeast(1).toDp() }
        val radius = frameWidth * spec.type.cornerFraction
        Surface(shape = RoundedCornerShape(radius), color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.testTag(tag).semantics { contentDescription = label }
                .clickable(enabled, role = Role.Button, onClick = pick)
                // Allocate the target outside the visible frame, not in physical document coordinates.
                .minimumInteractiveComponentSize().size(frameWidth, frameHeight)) {
            Box(Modifier.fillMaxSize().testTag("$tag-frame"), contentAlignment = Alignment.Center) {
                if (preview != null && face != null) {
                    Canvas(Modifier.fillMaxSize()) {
                        drawIntoCanvas {
                            preview.draw(it.nativeCanvas, face,
                                android.graphics.RectF(0f, 0f, size.width, size.height),
                                if (minOf(size.width, size.height) >= 2f) lines else emptyList())
                        }
                    }
                } else if (minOf(frameWidth, frameHeight) >= 48.dp) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        ScanGlyph(ScanIcon.ADD)
                        Text(stringResource(R.string.card_pick))
                    }
                }
            }
        }
    }
    if (face?.showSizeHint(spec.size) == true) {
        Text(stringResource(R.string.card_wrong_ratio), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("$tag-hint").padding(top = 4.dp))
    }
}

internal enum class CardPickerBackAction {
    HIDE_IME,
    RETURN_TO_DOCUMENT_LIST,
    EXIT_SEARCH,
    DISMISS_SHEET
}

internal fun resolveCardPickerBackAction(
    imeVisible: Boolean,
    hasSelectedDocument: Boolean,
    searchOpen: Boolean
): CardPickerBackAction = when {
    imeVisible -> CardPickerBackAction.HIDE_IME
    hasSelectedDocument -> CardPickerBackAction.RETURN_TO_DOCUMENT_LIST
    searchOpen -> CardPickerBackAction.EXIT_SEARCH
    else -> CardPickerBackAction.DISMISS_SHEET
}

internal fun filterCardDocuments(documents: List<DocumentRow>, query: String): List<DocumentRow> {
    val keyword = query.trim()
    if (keyword.isEmpty()) return documents
    return documents.filter { it.name.contains(keyword, ignoreCase = true) }
}

internal enum class CardPickerListState {
    LOADING,
    EMPTY_DOCUMENTS,
    NO_SEARCH_RESULTS,
    CONTENT
}

internal fun resolveCardPickerListState(
    documents: List<DocumentRow>?,
    filteredDocuments: List<DocumentRow>?,
    searchOpen: Boolean,
    query: String
): CardPickerListState {
    if (documents == null) return CardPickerListState.LOADING
    val displayed = if (searchOpen) filteredDocuments.orEmpty() else documents
    if (displayed.isNotEmpty()) return CardPickerListState.CONTENT
    val noResults = documents.isNotEmpty() &&
        searchOpen && query.trim().isNotEmpty()
    return if (noResults) CardPickerListState.NO_SEARCH_RESULTS else CardPickerListState.EMPTY_DOCUMENTS
}

internal fun resolveCardDetailTitle(
    documentNamesById: Map<String, String>,
    documentId: String,
    retainedName: String?,
    active: Boolean,
    fallback: String
): String {
    val liveName = documentNamesById[documentId]?.takeIf { it.isNotBlank() }
    return if (active) {
        liveName ?: fallback
    } else {
        retainedName?.takeIf { it.isNotBlank() } ?: liveName ?: fallback
    }
}

@Composable
internal fun CardPicker(data: ScanData, initialDocument: String?, faces: Faces,
                       dismiss: () -> Unit, capture: ((PhotoSource) -> Unit)?, choose: (PageRow) -> Unit) {
    var selected by remember { mutableStateOf(initialDocument) }
    // Keep the list alive across drill-downs, including its scroll offset. Room's
    // initial null means "not loaded", never a zero-height list or grid.
    val documents by remember(data) { data.documents.observeDocuments() }.collectAsStateWithLifecycle(null)
    val documentNamesById = remember(documents) {
        documents?.associate { it.id to it.name }.orEmpty()
    }
    val normalListState = rememberLazyListState()
    val searchListState = rememberLazyListState()
    var visitedList by remember { mutableStateOf(initialDocument == null) }
    var searchOpen by remember { mutableStateOf(false) }
    var requestSearchFocus by remember { mutableStateOf(false) }
    val searchField = rememberTextFieldState()
    val searchFocus = remember { FocusRequester() }
    val searchMotion = rememberSearchBarMotionState()
    val searchQuery = searchField.text.toString()
    val trimmedQuery = searchQuery.trim()
    val filteredDocuments = remember(documents, trimmedQuery) {
        documents?.let { filterCardDocuments(it, trimmedQuery) }
    }
    var lastScrolledQuery by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(searchOpen, trimmedQuery) {
        if (!searchOpen) {
            lastScrolledQuery = null
        } else if (lastScrolledQuery != trimmedQuery) {
            searchListState.scrollToItem(0)
            lastScrolledQuery = trimmedQuery
        }
    }
    val previews = LocalDocumentPreviews.current
    val google = LocalUiPreferences.current.settings.scanner == ScannerChoice.GOOGLE
    ScanSheet(onDismissRequest = dismiss, skipPartiallyExpanded = true) {
        val doc = selected
        val view = LocalView.current
        val density = LocalDensity.current
        val focusManager = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        val composeImeVisible = WindowInsets.ime.getBottom(density) > 0
        fun hideIme() {
            keyboard?.hide()
            view.windowInsetsController?.hide(AndroidWindowInsets.Type.ime())
        }
        fun showDocuments() {
            requestSearchFocus = false
            visitedList = true
            selected = null
        }
        fun openDocument(id: String) {
            requestSearchFocus = false
            focusManager.clearFocus()
            hideIme()
            selected = id
        }
        fun exitSearch() {
            requestSearchFocus = false
            focusManager.clearFocus()
            hideIme()
            searchOpen = false
            lastScrolledQuery = null
            searchField.clearText()
        }
        fun startCapture(source: PhotoSource) {
            requestSearchFocus = false
            focusManager.clearFocus()
            hideIme()
            capture?.invoke(source)
        }
        val handleBack by rememberUpdatedState {
            val imeVisible = composeImeVisible ||
                view.rootWindowInsets?.isVisible(AndroidWindowInsets.Type.ime()) == true
            when (resolveCardPickerBackAction(imeVisible, selected != null, searchOpen)) {
                CardPickerBackAction.HIDE_IME -> hideIme()
                CardPickerBackAction.RETURN_TO_DOCUMENT_LIST -> showDocuments()
                CardPickerBackAction.EXIT_SEARCH -> exitSearch()
                CardPickerBackAction.DISMISS_SHEET -> dismiss()
            }
        }
        // The sheet owns a separate window. Handle back before it starts its dismiss
        // animation, including while the requested document is still loading or search is active.
        if (doc != null || searchOpen) {
            DisposableEffect(view) {
                val dispatcher = view.findOnBackInvokedDispatcher()
                val callback = OnBackInvokedCallback { handleBack() }
                dispatcher?.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
                onDispose { dispatcher?.unregisterOnBackInvokedCallback(callback) }
            }
        }
        if (capture != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { startCapture(if (google) PhotoSource.SCANNER else PhotoSource.CAMERA) },
                    modifier = Modifier.weight(1f).testTag("card-capture")) {
                    ScanGlyph(if (google) ScanIcon.SCAN else ScanIcon.CAMERA)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(if (google) R.string.scan else R.string.card_capture))
                }
                OutlinedButton(onClick = { startCapture(PhotoSource.ALBUM) },
                    modifier = Modifier.weight(1f).testTag("card-album")) {
                    ScanGlyph(ScanIcon.IMAGES)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.photos))
                }
            }
            Text(stringResource(R.string.card_session_only), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
        }
        val detail = doc?.let { previews?.forDetail(data, it) }
        val pages = detail?.detail?.value?.pages
        // Stable sheet anchors: switching between a single page and a long
        // document list must not resize the sheet, even for one frame.
        val distance = with(density) { 30.dp.roundToPx() }
        val titleStyle = MaterialTheme.typography.titleMedium
        val inputStyle = MaterialTheme.typography.bodyLarge
        val titleLineHeight = with(density) { if (titleStyle.lineHeight.isSp) titleStyle.lineHeight.toDp() else 24.dp }
        val inputLineHeight = with(density) { if (inputStyle.lineHeight.isSp) inputStyle.lineHeight.toDp() else 24.dp }
        val capsuleHeight = maxOf(48.dp, inputLineHeight)
        val headerHeight = maxOf(56.dp, titleLineHeight + 8.dp, capsuleHeight + 8.dp)
        // Retain the outgoing preview until exit completes, even after selected is cleared.
        val target = if (doc == null || (pages == null && visitedList)) null else doc to detail
        Box(Modifier.fillMaxWidth().imePadding()) {
            AnimatedContent(
                targetState = target,
                contentKey = { it?.first },
                modifier = Modifier.fillMaxWidth().height(392.dp).clipToBounds().testTag("card-browser"),
                transitionSpec = {
                    val forward = targetState != null
                    val offset = if (forward) distance else -distance
                    val duration = if (forward) 250 else 220
                    val enter = slideInHorizontally(tween(duration)) { offset } +
                        fadeIn(tween(duration - 45, delayMillis = 45))
                    val exit = slideOutHorizontally(tween(duration)) { -offset } + fadeOut(tween(155))
                    (enter togetherWith exit).using(null)
                },
                label = "Card document navigation"
            ) { shown ->
                Column(Modifier.fillMaxSize()) {
                    if (shown == null) {
                        LaunchedEffect(searchOpen, requestSearchFocus) {
                            if (searchOpen && requestSearchFocus && selected == null) {
                                searchField.edit { selection = TextRange(length) }
                                searchFocus.requestFocus()
                                keyboard?.show()
                                requestSearchFocus = false
                            }
                        }
                        val headerEnabled = selected == null
                        SearchBarMotion(
                            open = searchOpen,
                            modifier = Modifier.height(headerHeight).testTag("card-browser-header"),
                            barModifier = Modifier.height(headerHeight).padding(horizontal = ScanSpacing.page),
                            capsuleHeight = capsuleHeight,
                            capsuleTag = "card-search-capsule",
                            state = searchMotion,
                            label = "Card document search",
                            search = {
                                ScanSearchBarContent(
                                    state = searchField,
                                    focusRequester = searchFocus,
                                    onClose = ::exitSearch,
                                    onClear = {
                                        searchField.clearText()
                                        searchListState.requestScrollToItem(0)
                                        searchFocus.requestFocus()
                                    },
                                    onSearch = {
                                        focusManager.clearFocus()
                                        hideIme()
                                    },
                                    closeTag = "card-search-close",
                                    inputTag = "card-search-input",
                                    hintTag = "card-search-hint",
                                    lineTag = "card-search-line",
                                    clearTag = "card-search-clear",
                                    enabled = headerEnabled
                                )
                            },
                            normal = { searchAnchor ->
                                Row(
                                    Modifier.fillMaxWidth().height(headerHeight).padding(start = 16.dp, end = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        stringResource(R.string.card_all_docs),
                                        style = titleStyle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f).testTag("card-all-docs-title")
                                    )
                                    ScanIconButton(
                                        ScanIcon.SEARCH,
                                        stringResource(R.string.search),
                                        onClick = {
                                            searchListState.requestScrollToItem(0)
                                            searchOpen = true
                                            requestSearchFocus = true
                                        },
                                        modifier = searchAnchor.testTag("card-search-open"),
                                        enabled = headerEnabled
                                    )
                                }
                            }
                        )
                        when (resolveCardPickerListState(documents, filteredDocuments, searchOpen, trimmedQuery)) {
                            CardPickerListState.LOADING -> {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                                return@Column
                            }
                            CardPickerListState.EMPTY_DOCUMENTS -> {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Text(
                                        stringResource(R.string.empty_documents),
                                        modifier = Modifier.testTag("card-docs-empty")
                                    )
                                }
                                return@Column
                            }
                            CardPickerListState.NO_SEARCH_RESULTS -> {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Text(
                                        stringResource(R.string.card_search_no_results),
                                        modifier = Modifier.testTag("card-search-empty")
                                    )
                                }
                                return@Column
                            }
                            CardPickerListState.CONTENT -> Unit
                        }
                        val displayedDocs = if (searchOpen) filteredDocuments.orEmpty() else documents.orEmpty()
                        key(searchOpen) {
                            val activeListState = if (searchOpen) searchListState else normalListState
                            val listTag = if (searchOpen) "card-search-list" else "card-docs-list"
                            LazyColumn(Modifier.fillMaxSize().testTag(listTag), state = activeListState) {
                                items(displayedDocs.size, key = { displayedDocs[it].id }) { index ->
                                    val row = displayedDocs[index]
                                    val cover = previews?.covers?.value?.get(row.id)
                                    ListItem(
                                        headlineContent = {
                                            Text(row.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        },
                                        leadingContent = {
                                            Box(
                                                Modifier.size(52.dp)
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .testTag("card-cover-" + row.id),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                if (cover == null) ScanGlyph(ScanIcon.IMAGES)
                                                else PageThumbnail(data, cover.page, Modifier.fillMaxSize())
                                            }
                                        },
                                        supportingContent = {
                                            Text(stringResource(R.string.page_count, cover?.pageCount ?: 0))
                                        },
                                        modifier = Modifier.testTag("card-doc-" + row.id).clickable(enabled = cover != null && selected == null) {
                                            openDocument(row.id)
                                        }
                                    )
                                }
                            }
                        }
                    } else {
                        val fallbackTitle = stringResource(R.string.card_pick)
                        val retainedName = remember(shown.first) { arrayOfNulls<String>(1) }
                        val liveName = documentNamesById[shown.first]?.takeIf { it.isNotBlank() }
                        if (liveName != null) {
                            retainedName[0] = liveName
                        }
                        val detailTitle = resolveCardDetailTitle(
                            documentNamesById = documentNamesById,
                            documentId = shown.first,
                            retainedName = retainedName[0],
                            active = selected == shown.first,
                            fallback = fallbackTitle
                        )
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .height(headerHeight)
                                .padding(start = 4.dp, end = 16.dp)
                                .testTag("card-detail-header"),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ScanIconButton(
                                ScanIcon.BACK,
                                stringResource(R.string.back),
                                onClick = ::showDocuments,
                                modifier = Modifier.testTag("card-all-docs"),
                                enabled = selected == shown.first
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                detailTitle,
                                style = titleStyle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).testTag("card-detail-title")
                            )
                        }
                        val shownPages = shown.second?.detail?.value?.pages
                        if (shownPages == null) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                        } else {
                            CompositionLocalProvider(LocalDocumentPreviews provides shown.second) {
                                CardPages(data, shownPages, faces) { if (selected == shown.first) choose(it) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CardPages(data: ScanData, pages: List<PageRow>, faces: Faces, choose: (PageRow) -> Unit) {
    LazyVerticalGrid(columns = GridCells.Adaptive(116.dp), modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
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

@Composable
private fun RowScope.MarkCheck(label: String, tag: String, value: Boolean,
                               enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.weight(1f).heightIn(min = 48.dp).testTag(tag)
        .toggleable(value, enabled, Role.Checkbox, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Checkbox(value, onCheckedChange = null, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun CardOptions(spec: CardSpec, custom: CustomCard, changeCustom: (CustomCard) -> Unit,
                        paper: Paper, mark: Mark, enabled: Boolean,
                        changePaper: (Paper) -> Unit, changeMark: (Mark) -> Unit) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    fun finish() {
        focus.clearFocus()
        keyboard?.hide()
    }
    var menu by remember { mutableStateOf(false) }
    var startEditing by remember { mutableStateOf(false) }
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column {
            if (spec.type == CardType.CUSTOM) CustomCardFields(custom, enabled, changeCustom)
            else Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.card_dimensions), Modifier.weight(1f))
                Text(stringResource(R.string.card_size_value, spec.size.width.cardNumber(), spec.size.height.cardNumber()), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Box {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("card-paper")
                    .clickable(enabled) { menu = true }.padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.card_paper), Modifier.weight(1f))
                    Text(paper.name.replace('_', ' '), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(4.dp))
                    ScanGlyph(ScanIcon.EXPAND_MORE)
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    Paper.entries.forEach { option ->
                        DropdownMenuItem(text = { Text(option.name.replace('_', ' ')) },
                            onClick = { menu = false; changePaper(option) },
                            trailingIcon = { if (paper == option) ScanGlyph(ScanIcon.CHECK) })
                    }
                }
            }
            Text(stringResource(R.string.card_watermark), style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(horizontal = 16.dp).padding(top = 4.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                MarkCheck(stringResource(R.string.card_date), "card-date", mark.date, enabled) {
                    changeMark(mark.copy(date = it))
                }
                MarkCheck(stringResource(R.string.card_limit), "card-limit", mark.restricted, enabled) {
                    startEditing = it
                    if (!it) finish()
                    changeMark(mark.copy(restricted = it))
                }
            }
            if (mark.restricted) {
                val requester = remember { FocusRequester() }
                OutlinedTextField(
                    value = mark.purpose, singleLine = true, enabled = enabled,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { finish() }),
                    onValueChange = { changeMark(mark.edited(it)) },
                    prefix = { Text(stringResource(R.string.card_prefix)) },
                    suffix = { Text(stringResource(R.string.card_suffix)) },
                    label = { Text(stringResource(R.string.card_purpose)) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 12.dp)
                        .testTag("card-purpose").focusRequester(requester)
                )
                // Request focus once per check. Compose owns caret visibility during IME resize;
                // never compete with a manual drag by reissuing bringIntoView on inset changes.
                LaunchedEffect(Unit) {
                    if (startEditing) {
                        startEditing = false
                        requester.requestFocus()
                        keyboard?.show()
                    }
                }
            }
        }
    }
}
