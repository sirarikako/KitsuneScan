package com.kitsunescan.feature.settings

import android.app.Activity
import android.app.LocaleManager
import android.content.Intent
import android.net.Uri
import android.os.LocaleList
import androidx.activity.compose.BackHandler
import androidx.navigation3.runtime.NavEntry
import com.kitsunescan.feature.output.CalibrationWork
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.core.data.storageUsage
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.feature.quality.*
import com.kitsunescan.feature.idcard.LightingOptions
import com.kitsunescan.feature.idcard.LightingPage
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsunescan.core.data.LocalAiPreferences
import com.kitsunescan.core.data.AiSettingsGroup
import com.kitsunescan.engine.ai.*
import com.kitsunescan.feature.output.CalibrationOutput
import com.kitsunescan.feature.output.outputInsets
import com.kitsunescan.feature.output.rememberCalibrationWork
import com.kitsunescan.feature.documents.DocumentBackdrop
import com.kitsunescan.feature.documents.LocalDocumentArtwork
import com.kitsunescan.feature.documents.frostMask
import com.kitsunescan.feature.documents.LocalCardOpacity
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

enum class SettingsStart { HOME, LOCAL_AI, MODELS }

internal enum class SettingsPage(
    @StringRes val title: Int,
    val tag: String = "",
    val resetGroup: AiSettingsGroup? = null
) {
    HOME(R.string.settings), APPEARANCE(R.string.settings_appearance),
    SCANNER(R.string.settings_scanner), MLKIT_MODE(R.string.settings_mlkit_mode), ENGINE(R.string.settings_engine),
    BACKEND(R.string.ai_backend_section), DIAGNOSTICS(R.string.ai_diagnostics_section),
    LOCAL_AI(R.string.settings_local_ai),
    ENHANCE(R.string.paper_enhance, "settings-enhance", AiSettingsGroup.ENHANCE),
    GAUSSIAN(R.string.paper_binary, "settings-gaussian", AiSettingsGroup.GAUSSIAN),
    EDGES(R.string.settings_edges, "settings-edges", AiSettingsGroup.EDGES),
    INK(R.string.settings_ink, "settings-ink", AiSettingsGroup.INK),
    RECOGNITION(R.string.settings_recognition, "settings-recognition", AiSettingsGroup.RECOGNITION),
    CLEANUP(R.string.settings_cleanup, "settings-cleanup", AiSettingsGroup.CLEANUP),
    MODELS(R.string.settings_models), MODEL_DETAIL(R.string.model_detail_title),
    LIGHTING(R.string.light_title),
    CALIBRATION(R.string.output_calibration),
    STORAGE(R.string.storage_title), STORAGE_DOCS(R.string.storage_docs),
    BACKUP(R.string.backup_title),
    ABOUT(R.string.settings_about_title), LICENSES(R.string.settings_licenses);

    companion object {
        // Activity state may have been written before the navigation changes.
        fun restore(name: String, fallback: SettingsPage): SettingsPage = when (name) {
            "EDITOR" -> APPEARANCE
            "LANGUAGE" -> HOME
            "QUALITY_PRESETS" -> LOCAL_AI
            else -> entries.firstOrNull { it.name == name } ?: fallback
        }
    }
}

@Composable
internal fun SettingsScreen(activity: Activity, start: SettingsStart = SettingsStart.HOME, handleRootBack: Boolean = true,
    storage: StorageState = remember { StorageState() },
    openDocument: (String) -> Unit = {}, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val initialPage = when (start) {
        SettingsStart.HOME -> SettingsPage.HOME
        SettingsStart.LOCAL_AI -> SettingsPage.LOCAL_AI
        SettingsStart.MODELS -> SettingsPage.MODELS
    }
    // A fresh list for each change keeps both sides of a transition immutable.
    var stack by rememberSaveable(start) { mutableStateOf(arrayListOf(initialPage.name)) }
    var selectedModelId by rememberSaveable(start) { mutableStateOf<String?>(null) }
    var scanData by remember { mutableStateOf(ScanData.peek()) }
    var loadFailed by remember { mutableStateOf(false) }
    // Keep this alive until the outgoing calibration entry finishes its transition.
    val calibrationWork = rememberCalibrationWork()

    LaunchedEffect(activity) {
        scanData = runCatching { ScanData.get(activity.applicationContext) }.getOrNull()
        loadFailed = scanData == null
    }

    val top = stack.last()
    LaunchedEffect(top, scanData, storage.retry, storage.refresh) {
        val data = scanData ?: return@LaunchedEffect
        if (top == SettingsPage.STORAGE.name ||
            (top == SettingsPage.STORAGE_DOCS.name && (storage.snapshot == null || storage.refresh))) {
            storage.failed = false
            try {
                storage.snapshot = data.storageUsage(activity.applicationContext)
                storage.refresh = false
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                storage.failed = true
            }
        } else if (top == SettingsPage.HOME.name) {
            storage.snapshot = null
        }
    }

    fun message(text: String) { scope.launch { snackbarHostState.showSnackbar(text, withDismissAction = true) } }
    fun back() {
        if (storage.busy) return
        if (stack.last() == SettingsPage.STORAGE_DOCS.name && storage.selected.isNotEmpty()) {
            storage.selected = emptySet()
            return
        }
        // Read live state even when export and back occur in the same frame.
        if (stack.last() == SettingsPage.CALIBRATION.name && calibrationWork.busy) return
        if (stack.size == 1) close() else stack = ArrayList(stack.dropLast(1))
    }

    BackHandler(enabled = handleRootBack && stack.size == 1) { back() }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        ScanPageDisplay(
            backStack = stack,
            onBack = ::back,
            entryProvider = { name ->
                NavEntry(name) {
                    val page = SettingsPage.restore(name, initialPage)
                    SettingsDestination(
                        activity, start, page, scanData, loadFailed, calibrationWork, selectedModelId,
                        storage = storage, openDocument = openDocument,
                        navigate = { target ->
                            if (stack.last() == name && target.name !in stack) {
                                stack = ArrayList(stack + target.name)
                            }
                        },
                        openDetail = { id ->
                            if (stack.last() == name) {
                                selectedModelId = id
                                stack = ArrayList(stack + SettingsPage.MODEL_DETAIL.name)
                            }
                        },
                        back = { if (stack.last() == name) back() },
                        message = ::message
                    )
                }
            }
        )
        SnackbarHost(snackbarHostState, Modifier.align(Alignment.BottomCenter).safeDrawingPadding())
    }
    BackHandler(enabled = top == SettingsPage.STORAGE_DOCS.name &&
        (storage.busy || storage.selected.isNotEmpty())) { back() }
    // Consume before NavDisplay starts an interactive pop while the picker is open.
    BackHandler(enabled = stack.last() == SettingsPage.CALIBRATION.name && calibrationWork.busy) {}
}

@Composable
private fun SettingsDestination(
    activity: Activity,
    start: SettingsStart,
    page: SettingsPage,
    scanData: ScanData?,
    loadFailed: Boolean,
    calibrationWork: CalibrationWork,
    selectedModelId: String?,
    storage: StorageState,
    openDocument: (String) -> Unit,
    navigate: (SettingsPage) -> Unit,
    openDetail: (String) -> Unit,
    back: () -> Unit,
    message: (String) -> Unit
) {
    val prefs = LocalUiPreferences.current
    val settings = prefs.settings
    var lighting by remember(page) {
        mutableStateOf(if (page == SettingsPage.LIGHTING) LightingOptions.read(activity) else null)
    }
    fun updateLighting(next: LightingOptions) {
        if (next != lighting) {
            lighting = next
            next.save(activity)
        }
    }
    val modelPage = page == SettingsPage.MODELS || page == SettingsPage.MODEL_DETAIL
    Scaffold(
        containerColor = if (modelPage) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.surface,
        topBar = {
            ScanTopBar(
                title = { Text(stringResource(page.title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    ScanIconButton(
                        ScanIcon.BACK,
                        stringResource(R.string.back),
                        back,
                        Modifier.testTag("settings-back")
                    )
                },
                actions = {
                    if (page == SettingsPage.LIGHTING) {
                        TextButton(onClick = { updateLighting(LightingOptions()) },
                            enabled = lighting != LightingOptions(),
                            modifier = Modifier.testTag("lighting-reset-all")) {
                            Text(stringResource(R.string.light_all))
                        }
                    }
                }
            )
        }
    ) { padding ->
        key(page) {
            val viewport = if (page == SettingsPage.CALIBRATION) {
                Modifier.outputInsets(padding, WindowInsets.ime)
            } else Modifier.padding(padding)
            // Lighting keeps the sample pinned and scrolls only the controls.
            val scroll = if (page == SettingsPage.LIGHTING || page == SettingsPage.STORAGE_DOCS) Modifier else Modifier.verticalScroll(rememberScrollState())
            Column(Modifier.fillMaxSize().then(viewport).then(scroll)
                .padding(horizontal = if (modelPage) 0.dp else ScanSpacing.page)) {
                if (loadFailed && page !in setOf(SettingsPage.HOME, SettingsPage.APPEARANCE, SettingsPage.LIGHTING,
                        SettingsPage.SCANNER, SettingsPage.MLKIT_MODE, SettingsPage.ABOUT, SettingsPage.LICENSES)) {
                    Hint(R.string.settings_load_failed)
                    return@Column
                }
                when (page) {
                    SettingsPage.HOME -> {
                        val manager = activity.getSystemService(LocaleManager::class.java)
                        val language = manager.applicationLocales.get(0)?.language.orEmpty()
                        SettingsSection(stringResource(R.string.settings_general)) {
                            item {
                                SettingsLink(stringResource(R.string.settings_appearance),
                                    { navigate(SettingsPage.APPEARANCE) }, Modifier.testTag("settings-appearance"),
                                    stringResource(R.string.settings_appearance_summary), icon = ScanIcon.PALETTE)
                            }
                            item {
                                SettingsChoice(stringResource(R.string.settings_language), listOf("", "en", "zh"), language,
                                    { stringResource(when (it) {
                                        "en" -> R.string.language_english
                                        "zh" -> R.string.language_chinese
                                        else -> R.string.theme_system
                                    }) }, { manager.applicationLocales = LocaleList.forLanguageTags(it) },
                                    tag = "settings-language", dialog = true, icon = ScanIcon.LANGUAGE)
                            }
                        }
                        SettingsSection(stringResource(R.string.settings_scan_edit)) {
                            item {
                                SettingsLink(stringResource(R.string.settings_scanner),
                                    { navigate(SettingsPage.SCANNER) }, Modifier.testTag("settings-scanner"),
                                    stringResource(R.string.settings_scanner_summary), icon = ScanIcon.SCAN)
                            }
                            item {
                                SettingsLink(stringResource(R.string.settings_local_ai),
                                    { navigate(SettingsPage.LOCAL_AI) }, Modifier.testTag("settings-local-ai"),
                                    stringResource(R.string.settings_local_ai_summary), icon = ScanIcon.AI)
                            }
                            item { EngineEntry(navigate, home = true) }
                        }
                        SettingsSection(stringResource(R.string.settings_output)) {
                            item {
                                SettingsLink(stringResource(R.string.output_calibration),
                                    { navigate(SettingsPage.CALIBRATION) }, Modifier.testTag("output-calibration-entry"),
                                    stringResource(R.string.settings_print_summary), icon = ScanIcon.PRINT)
                            }
                        }
                        SettingsSection(stringResource(R.string.card_layout_title)) {
                            item {
                                SettingsLink(stringResource(R.string.light_title),
                                    { navigate(SettingsPage.LIGHTING) }, Modifier.testTag("settings-lighting"),
                                    stringResource(R.string.light_summary), icon = ScanIcon.IMAGES)
                            }
                        }
                        SettingsSection(stringResource(R.string.storage_group)) {
                            item {
                                SettingsLink(stringResource(R.string.storage_title),
                                    { navigate(SettingsPage.STORAGE) }, Modifier.testTag("settings-storage"),
                                    stringResource(R.string.storage_summary), icon = ScanIcon.IMAGES)
                            }
                            item {
                                SettingsLink(stringResource(R.string.backup_title),
                                    { navigate(SettingsPage.BACKUP) }, Modifier.testTag("settings-backup"),
                                    stringResource(R.string.backup_summary), icon = ScanIcon.EXPORT)
                            }
                        }
                        SettingsSection(stringResource(R.string.settings_about_title)) {
                            item {
                                SettingsLink(stringResource(R.string.settings_about),
                                    { navigate(SettingsPage.ABOUT) }, Modifier.testTag("settings-about"),
                                    stringResource(R.string.settings_about_summary), icon = ScanIcon.INFO)
                            }
                        }
                    }
                    SettingsPage.STORAGE, SettingsPage.STORAGE_DOCS -> {
                        val snapshot = storage.snapshot
                        when {
                            storage.failed -> {
                                Hint(R.string.storage_failed)
                                TextButton({ storage.retry++ }) { Text(stringResource(R.string.storage_retry)) }
                            }
                            snapshot == null || scanData == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                            page == SettingsPage.STORAGE -> StorageOverview(snapshot, navigate)
                            else -> {
                                StorageDocuments(scanData, snapshot, storage, openDocument, message)
                            }
                        }
                    }
                    SettingsPage.BACKUP -> if (scanData != null) BackupPage(activity, scanData, message)
                        else CircularProgressIndicator()
                    SettingsPage.LIGHTING -> LightingPage(scanData, checkNotNull(lighting), ::updateLighting)
                    SettingsPage.APPEARANCE -> Appearance(prefs)
                    SettingsPage.SCANNER -> {
                        SettingsSection {
                            item {
                                SettingsChoice(stringResource(R.string.settings_default_scanner),
                                    listOf(ScannerChoice.GOOGLE, ScannerChoice.CAMERA), settings.scanner,
                                    { stringResource(if (it == ScannerChoice.GOOGLE) R.string.settings_google_scan else R.string.system_camera) },
                                    { value -> prefs.update { it.copy(scanner = value) } },
                                    tag = "settings-method", dialog = true, choiceTag = "choice",
                                    description = { stringResource(if (it == ScannerChoice.GOOGLE)
                                        R.string.settings_google_summary else R.string.settings_camera_summary) })
                            }
                            item {
                                SettingsLink(stringResource(R.string.settings_mlkit_mode),
                                    { navigate(SettingsPage.MLKIT_MODE) }, Modifier.testTag("settings-mlkit-mode"),
                                    stringResource(settings.mlKitScannerMode.labelRes()))
                            }
                            item {
                                SettingsChoice(stringResource(R.string.settings_pdf_dpi), listOf(150, 200, 300, 600),
                                    settings.pdfDpi, { "$it DPI" }, { value -> prefs.update { it.copy(pdfDpi = value) } },
                                    tag = "settings-dpi", choiceTag = "choice-dpi")
                            }
                        }
                    }
                    SettingsPage.MLKIT_MODE -> {
                        SettingsRadioGroup(MlKitScannerMode.entries, settings.mlKitScannerMode,
                            { stringResource(it.labelRes()) },
                            { value -> prefs.update { it.copy(mlKitScannerMode = value) } },
                            "mlkit-mode", description = { stringResource(it.descriptionRes()) })
                        Text(stringResource(R.string.settings_mlkit_mode_hint),
                            modifier = Modifier.padding(ScanSpacing.page),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    SettingsPage.LOCAL_AI, SettingsPage.ENHANCE, SettingsPage.GAUSSIAN,
                    SettingsPage.EDGES, SettingsPage.INK, SettingsPage.RECOGNITION, SettingsPage.CLEANUP -> {
                        val loaded = scanData
                        if (loaded == null) {
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(ScanSpacing.page))
                        } else {
                            ProcessingPage(page, loaded.aiPreferences, navigate, message,
                                fromSheet = start == SettingsStart.LOCAL_AI)
                        }
                    }
                    SettingsPage.ENGINE, SettingsPage.BACKEND, SettingsPage.DIAGNOSTICS -> {
                        val loaded = scanData
                        if (loaded == null) {
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(ScanSpacing.page))
                        } else {
                            EnginePage(page, loaded, navigate, message)
                        }
                    }
                    SettingsPage.MODELS -> {
                        val loaded = scanData
                        if (loaded == null) {
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(ScanSpacing.page))
                        } else {
                            ModelManagementContent(
                                activity = activity,
                                data = loaded,
                                openDetail = openDetail,
                                onMessage = message
                            )
                        }
                    }
                    SettingsPage.MODEL_DETAIL -> {
                        val loaded = scanData
                        val targetId = selectedModelId
                        if (loaded == null || targetId == null) {
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(ScanSpacing.page))
                        } else {
                            ModelDetailsContent(
                                data = loaded,
                                modelId = targetId,
                                onMessage = message,
                                onDeleted = back
                            )
                        }
                    }
                    SettingsPage.CALIBRATION -> {
                        val loaded = scanData
                        if (loaded == null) {
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(ScanSpacing.page))
                        } else {
                            CalibrationOutput(activity, loaded, calibrationWork)
                        }
                    }
                    SettingsPage.ABOUT -> {
                        val version = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(top = ScanSpacing.section, bottom = ScanSpacing.page),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Image(
                                painter = painterResource(R.drawable.ic_about_brand_foreground),
                                contentDescription = null,
                                modifier = Modifier.size(144.dp).testTag("about-logo")
                            )
                            Spacer(Modifier.height(ScanSpacing.page))
                            val appName = stringResource(R.string.app_name)
                            val internationalName = stringResource(R.string.international_app_name)
                            BrandTitle(
                                title = appName,
                                localized = appName != internationalName,
                                style = MaterialTheme.typography.headlineLarge.copy(textAlign = TextAlign.Center),
                                maxLines = Int.MAX_VALUE
                            )
                            if (appName != internationalName) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    internationalName,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                            }
                            Spacer(Modifier.height(ScanSpacing.small))
                            Text(
                                stringResource(R.string.settings_version, version),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }
                        SettingsSection {
                            item {
                                SettingsLink(stringResource(R.string.settings_project), {
                                    runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/sirarikako/KitsuneScan"))) }
                                }, Modifier.testTag("about-project"), icon = ScanIcon.CODE, trailingIcon = ScanIcon.OPEN_EXTERNAL)
                            }
                            item {
                                SettingsLink(stringResource(R.string.settings_licenses), { navigate(SettingsPage.LICENSES) },
                                    Modifier.testTag("about-licenses"), icon = ScanIcon.DOCUMENT)
                            }
                        }
                    }
                    SettingsPage.LICENSES -> {
                        val files = listOf(
                            "Material Icons (Google)" to "material-icons.txt",
                            "MaterialKolor" to "materialkolor.txt",
                            "Material Color Utilities" to "material-color-utilities.txt",
                            "LXGW Marker Gothic" to "lxgw-marker-gothic.txt"
                        )
                        files.forEach { (label, file) ->
                            SettingsGroup(label)
                            val license = remember(file) { activity.assets.open("licenses/$file").bufferedReader().use { it.readText() } }
                            Text(license, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(16.dp))
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun ListItemShapes.EngineEntry(navigate: (SettingsPage) -> Unit, home: Boolean = false) {
    SettingsLink(stringResource(R.string.settings_engine),
        { navigate(SettingsPage.ENGINE) }, Modifier.testTag("settings-engine"),
        stringResource(R.string.settings_engine_summary), icon = if (home) ScanIcon.BOOKMARK else null)
}

@Composable
private fun ProcessingPage(
    page: SettingsPage, prefs: LocalAiPreferences, navigate: (SettingsPage) -> Unit, onMessage: (String) -> Unit,
    fromSheet: Boolean
) {
    val save = settingsWriter(prefs, onMessage)
    val params by prefs.state.collectAsStateWithLifecycle()
    val paper = params.paper
    val quality = params.effectiveQuality
    fun changeQuality(next: QualityPresetConfig) = save { updatePreset(QualityPreset.BALANCED) { next } }

    @Composable
    fun ListItemShapes.link(target: SettingsPage, summary: Int) {
        SettingsLink(stringResource(target.title), { navigate(target) },
            Modifier.testTag(target.tag), stringResource(summary))
    }

    when (page) {
        SettingsPage.LOCAL_AI -> {
            ProcessingDefaults(params) { next -> save { setChoice(next) } }
            SettingsReset(stringResource(R.string.settings_reset_choices),
                stringResource(R.string.settings_reset_choices_scope), "settings-defaults-reset") {
                save { reset(AiSettingsGroup.CHOICE) }
            }
            SettingsSection(stringResource(R.string.settings_preprocessing)) {
                item { link(SettingsPage.ENHANCE, R.string.settings_enhance_summary) }
                item { link(SettingsPage.GAUSSIAN, R.string.settings_gaussian_summary) }
                item { link(SettingsPage.EDGES, R.string.settings_edges_summary) }
                item { link(SettingsPage.INK, R.string.settings_ink_summary) }
            }
            SettingsSection(stringResource(R.string.settings_removal)) {
                item { link(SettingsPage.RECOGNITION, R.string.settings_recognition_summary) }
                item { link(SettingsPage.CLEANUP, R.string.settings_cleanup_summary) }
                if (fromSheet) item { EngineEntry(navigate) }
            }
            Hint(R.string.quality_future_only)
            SettingsReset(stringResource(R.string.settings_reset_handwriting),
                stringResource(R.string.settings_reset_handwriting_scope), "settings-handwriting-reset") {
                save { reset(AiSettingsGroup.HANDWRITING) }
            }
        }
        SettingsPage.ENHANCE -> EnhancementSettings(paper.enhancement) { next ->
            save { updatePaper { it.copy(enhancement = next) } }
        }
        SettingsPage.GAUSSIAN -> GaussianSettings(quality, ::changeQuality)
        SettingsPage.EDGES -> EdgeSettings(paper.edges) { next -> save { updatePaper { it.copy(edges = next) } } }
        SettingsPage.INK -> InkSettings(paper.ink) { next -> save { updatePaper { it.copy(ink = next) } } }
        SettingsPage.RECOGNITION -> RecognitionSettings(quality, ::changeQuality)
        SettingsPage.CLEANUP -> CleanupSettings(quality.composition) { changeQuality(quality.copy(composition = it)) }
        else -> error("Not a processing page: $page")
    }
    page.resetGroup?.let { group ->
        SettingsReset(stringResource(R.string.paper_reset),
            stringResource(R.string.settings_reset_scope, stringResource(page.title)), "${page.tag}-reset") {
            save { reset(group) }
        }
    }
}

@Composable
internal fun settingsWriter(
    preferences: LocalAiPreferences, onMessage: (String) -> Unit
): (LocalAiPreferences.() -> Unit) -> Unit {
    val failure = stringResource(R.string.settings_write_failed)
    return { change ->
        try {
            preferences.change()
        } catch (_: IllegalStateException) {
            // A failed commit must not publish a new in-memory configuration.
            onMessage(failure)
        }
    }
}

@Composable
private fun Appearance(prefs: UiPreferences) {
    val settings = prefs.settings
    var seed by rememberSaveable(settings.seed) { mutableStateOf(seedHex(settings.seed)) }
    val parsed = parseSeed(seed)
    SettingsSection(stringResource(R.string.settings_theme_group)) {
        item {
            SettingsChoice(stringResource(R.string.settings_theme_mode), ThemeMode.entries, settings.mode,
                { stringResource(when (it) {
                    ThemeMode.SYSTEM -> R.string.theme_system
                    ThemeMode.LIGHT -> R.string.theme_light
                    ThemeMode.DARK -> R.string.theme_dark
                }) }, { value -> prefs.update { it.copy(mode = value) } }, "settings-theme", choiceTag = "choice")
        }
        item {
            SettingsChoice(stringResource(R.string.settings_color_source), ColorSource.entries, settings.source,
                { stringResource(when (it) {
                    ColorSource.BRAND -> R.string.color_brand
                    ColorSource.INARI -> R.string.color_inari
                    ColorSource.DYNAMIC -> R.string.color_dynamic
                    ColorSource.CUSTOM -> R.string.color_custom
                }) }, { value -> prefs.update { it.copy(source = value) } }, "settings-color", choiceTag = "choice")
        }
        if (settings.source == ColorSource.CUSTOM) {
            fields {
                Column(Modifier.padding(ScanSpacing.page), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = seed, onValueChange = { seed = it }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("theme-seed"), label = { Text(stringResource(R.string.color_seed)) },
                        isError = parsed == null, supportingText = { Text(stringResource(R.string.color_seed_hint)) })
                    if (parsed != null && parsed != settings.seed) {
                        Button(onClick = { prefs.update { it.copy(seed = parsed) } }, modifier = Modifier.testTag("theme-apply-seed")) {
                            Text(stringResource(R.string.editor_apply))
                        }
                        TextButton(onClick = { seed = seedHex(settings.seed) }, modifier = Modifier.testTag("theme-cancel-seed")) {
                            Text(stringResource(R.string.cancel))
                        }
                    }
                }
            }
        }
        fields { ThemePreview(settings, parsed) }
    }
    FrostControls(prefs)
    SettingsSection(stringResource(R.string.settings_canvas_group)) {
        item {
            SettingsChoice(stringResource(R.string.settings_canvas), CanvasTone.entries, settings.canvas,
                { stringResource(when (it) {
                    CanvasTone.DARK_GRAY -> R.string.canvas_dark
                    CanvasTone.LIGHT_GRAY -> R.string.canvas_light
                    CanvasTone.NEAR_BLACK -> R.string.canvas_black
                }) }, { value -> prefs.update { it.copy(canvas = value) } }, "settings-canvas", choiceTag = "choice")
        }
        fields {
            Box(Modifier.fillMaxWidth().height(104.dp).background(settings.canvas.color),
                contentAlignment = Alignment.Center) {
                Box(Modifier.size(width = 54.dp, height = 76.dp).background(Color.White))
            }
        }
    }
}

@Composable
private fun ThemePreview(settings: UiSettings, parsed: Int?) {
    val preview = if (settings.source == ColorSource.CUSTOM && parsed != null) scanColors(ColorSource.CUSTOM, parsed, LocalScanDark.current)
        else MaterialTheme.colorScheme
    MaterialTheme(colorScheme = preview) {
        Surface(Modifier.fillMaxWidth(),
            color = settingsSegmentColors().containerColor) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f).height(32.dp).background(preview.primary, MaterialTheme.shapes.small))
                    Box(Modifier.weight(1f).height(32.dp).background(preview.secondaryContainer, MaterialTheme.shapes.small))
                    Box(Modifier.weight(1f).height(32.dp).background(preview.tertiaryContainer, MaterialTheme.shapes.small))
                }
                Surface(color = preview.primary, contentColor = preview.onPrimary, shape = MaterialTheme.shapes.large) {
                    Text(stringResource(R.string.settings_sample_action), Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ScanGlyph(ScanIcon.CHECK, tint = preview.primary)
                    Text(stringResource(R.string.settings_sample_selected), Modifier.padding(start = 8.dp))
                }
            }
        }
    }
}

@Composable
private fun FrostControls(prefs: UiPreferences) {
    val saved = prefs.settings.frost
    var radius by remember { mutableStateOf<Int?>(null) }
    var opacity by remember { mutableStateOf<Int?>(null) }
    val preview = CardFrost(radius ?: saved.radius, opacity ?: saved.opacity)
    SettingsSection(stringResource(R.string.frost_title)) {
        fields {
            Box(Modifier.fillMaxWidth().height(160.dp).background(MaterialTheme.colorScheme.surface)) {
                DocumentBackdrop(LocalDocumentArtwork.current, preview) {
                    Box(Modifier.align(Alignment.CenterStart).padding(start = ScanSpacing.page)
                        .fillMaxWidth(.52f).fillMaxHeight(.8f).frostMask()
                        .background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = LocalCardOpacity.current),
                            MaterialTheme.shapes.medium), contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
        fields {
            SettingsSlider(stringResource(R.string.frost_radius), saved.radius.toFloat(), 0f..16f, 15,
                "frost-radius", { it.roundToInt().toString() }, onPreview = { radius = it?.roundToInt() }) { v ->
                prefs.update { it.copy(frost = it.frost.copy(radius = v.roundToInt())) }
            }
            SettingsSlider(stringResource(R.string.frost_opacity), saved.opacity.toFloat(), 0f..100f, 19,
                "frost-opacity", { "${it.roundToInt()}%" }, onPreview = { opacity = it?.roundToInt() }) { v ->
                prefs.update { it.copy(frost = it.frost.copy(opacity = v.roundToInt())) }
            }
            TextButton(onClick = { prefs.update { it.copy(frost = CardFrost()) } },
                modifier = Modifier.align(Alignment.End).padding(end = ScanSpacing.small).testTag("frost-reset")) {
                Text(stringResource(R.string.frost_reset))
            }
        }
    }
}

@StringRes
private fun MlKitScannerMode.labelRes(): Int = when (this) {
    MlKitScannerMode.BASE -> R.string.settings_mlkit_base
    MlKitScannerMode.BASE_WITH_FILTER -> R.string.settings_mlkit_filter
    MlKitScannerMode.FULL -> R.string.settings_mlkit_full
}

@StringRes
private fun MlKitScannerMode.descriptionRes(): Int = when (this) {
    MlKitScannerMode.BASE -> R.string.settings_mlkit_base_summary
    MlKitScannerMode.BASE_WITH_FILTER -> R.string.settings_mlkit_filter_summary
    MlKitScannerMode.FULL -> R.string.settings_mlkit_full_summary
}
