package com.kitsunescan.feature.settings

import android.app.Activity
import android.app.LocaleManager
import android.content.Intent
import android.net.Uri
import android.os.LocaleList
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.kitsunescan.R
import com.kitsunescan.core.data.ScanData
import com.kitsunescan.core.designsystem.*
import com.kitsunescan.engine.renderer.PageFilter
import com.kitsunescan.feature.quality.QualityPresetSettingsContent
import com.kitsunescan.feature.output.CalibrationOutput
import kotlinx.coroutines.launch

enum class SettingsStart { HOME, LOCAL_AI, MODELS }

private enum class SettingsPage(@StringRes val title: Int) {
    HOME(R.string.settings), APPEARANCE(R.string.settings_appearance), LANGUAGE(R.string.settings_language),
    SCANNER(R.string.settings_scanner), MLKIT_MODE(R.string.settings_mlkit_mode), EDITOR(R.string.settings_editor),
    LOCAL_AI(R.string.settings_local_ai), QUALITY_PRESETS(R.string.quality_settings_title), MODELS(R.string.settings_models), MODEL_DETAIL(R.string.model_detail_title),
    ABOUT(R.string.settings_about), LICENSES(R.string.settings_licenses)
}

@Composable
fun SettingsScreen(
    activity: Activity,
    start: SettingsStart = SettingsStart.HOME,
    interactionEnabled: Boolean = true,
    close: () -> Unit
) {
    val prefs = LocalUiPreferences.current
    val settings = prefs.settings
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val initialPage = when (start) {
        SettingsStart.HOME -> SettingsPage.HOME
        SettingsStart.LOCAL_AI -> SettingsPage.LOCAL_AI
        SettingsStart.MODELS -> SettingsPage.MODELS
    }
    var pageName by rememberSaveable(start) { mutableStateOf(initialPage.name) }
    var modelsReturnPage by rememberSaveable(start) { mutableStateOf(initialPage.name) }
    var selectedModelId by rememberSaveable(start) { mutableStateOf<String?>(null) }
    var scanData by remember { mutableStateOf<ScanData?>(null) }
    val page = SettingsPage.valueOf(pageName)
    var calibration by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(activity) {
        scanData = runCatching { ScanData.get(activity.applicationContext) }.getOrNull()
    }

    fun navigate(target: SettingsPage) { pageName = target.name }
    fun back() {
        when (page) {
            SettingsPage.HOME -> close()
            SettingsPage.LICENSES -> navigate(SettingsPage.ABOUT)
            SettingsPage.MLKIT_MODE -> navigate(SettingsPage.SCANNER)
            SettingsPage.MODEL_DETAIL -> navigate(SettingsPage.MODELS)
            SettingsPage.MODELS -> {
                if (start == SettingsStart.MODELS) close()
                else navigate(SettingsPage.valueOf(modelsReturnPage))
            }
            SettingsPage.QUALITY_PRESETS -> navigate(SettingsPage.LOCAL_AI)
            SettingsPage.LOCAL_AI -> {
                if (start == SettingsStart.LOCAL_AI) close()
                else navigate(SettingsPage.HOME)
            }
            else -> if (start == SettingsStart.HOME) navigate(SettingsPage.HOME) else close()
        }
    }
    BackHandler(enabled = interactionEnabled) { back() }
    if (calibration) scanData?.let { data ->
        CalibrationOutput(activity, data) { calibration = false }
    }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            ScanTopBar(
                title = { Text(stringResource(page.title)) },
                navigationIcon = {
                    ScanIconButton(
                        ScanIcon.BACK,
                        stringResource(R.string.back),
                        ::back,
                        Modifier.testTag("settings-back")
                    )
                }
            )
        }
    ) { padding ->
        key(page, selectedModelId) {
            Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
                when (page) {
                    SettingsPage.HOME -> {
                        SettingsGroup(stringResource(R.string.settings_general))
                        SettingsEntry(ScanIcon.PALETTE, stringResource(R.string.settings_appearance),
                            { navigate(SettingsPage.APPEARANCE) }, Modifier.testTag("settings-appearance"),
                            stringResource(R.string.settings_appearance_summary))
                        SettingsEntry(ScanIcon.LANGUAGE, stringResource(R.string.settings_language),
                            { navigate(SettingsPage.LANGUAGE) })
                        SettingsGroup(stringResource(R.string.settings_scan_edit))
                        SettingsEntry(ScanIcon.SCAN, stringResource(R.string.settings_scanner),
                            { navigate(SettingsPage.SCANNER) }, Modifier.testTag("settings-scanner"))
                        SettingsEntry(ScanIcon.ADJUST, stringResource(R.string.settings_editor),
                            { navigate(SettingsPage.EDITOR) }, Modifier.testTag("settings-editor"))
                        SettingsEntry(ScanIcon.AI, stringResource(R.string.settings_local_ai),
                            { navigate(SettingsPage.LOCAL_AI) }, Modifier.testTag("settings-local-ai"),
                            stringResource(R.string.settings_local_ai_summary))
                        SettingsEntry(ScanIcon.BOOKMARK, stringResource(R.string.settings_models),
                            { modelsReturnPage = SettingsPage.HOME.name; navigate(SettingsPage.MODELS) },
                            Modifier.testTag("settings-models"),
                            stringResource(R.string.settings_models_summary))
                        SettingsGroup(stringResource(R.string.output_title))
                        SettingsEntry(ScanIcon.PRINT, stringResource(R.string.output_calibration),
                            { calibration = true }, Modifier.testTag("output-calibration-entry"))
                        if (calibration && scanData == null) {
                            Text(stringResource(R.string.output_failed), Modifier.padding(horizontal = 16.dp),
                                color = MaterialTheme.colorScheme.error)
                        }
                        SettingsGroup(stringResource(R.string.settings_other))
                        SettingsEntry(ScanIcon.INFO, stringResource(R.string.settings_about),
                            { navigate(SettingsPage.ABOUT) })
                    }
                    SettingsPage.APPEARANCE -> Appearance(prefs)
                    SettingsPage.LANGUAGE -> {
                        val manager = activity.getSystemService(LocaleManager::class.java)
                        val selected = manager.applicationLocales.toLanguageTags()
                        ChoiceGroup(listOf("" to R.string.theme_system, "en" to R.string.language_english, "zh" to R.string.language_chinese),
                            selected) { manager.applicationLocales = LocaleList.forLanguageTags(it) }
                    }
                    SettingsPage.SCANNER -> {
                        SettingsGroup(stringResource(R.string.settings_default_scanner))
                        ChoiceGroup(listOf(ScannerChoice.GOOGLE to R.string.settings_google_scan,
                            ScannerChoice.CAMERA to R.string.system_camera), settings.scanner) { value ->
                            prefs.update { it.copy(scanner = value) }
                        }
                        SettingsEntry(ScanIcon.SCAN, stringResource(R.string.settings_mlkit_mode),
                            { navigate(SettingsPage.MLKIT_MODE) }, Modifier.testTag("settings-mlkit-mode"),
                            stringResource(settings.mlKitScannerMode.labelRes()))
                        SettingsGroup(stringResource(R.string.settings_default_filter))
                        ChoiceGroup(listOf(PageFilter.ORIGINAL to R.string.editor_original,
                            PageFilter.ENHANCE to R.string.editor_enhance, PageFilter.GRAYSCALE to R.string.editor_gray,
                            PageFilter.BLACK_WHITE to R.string.editor_bw), settings.defaultFilter) { value ->
                            prefs.update { it.copy(defaultFilter = value) }
                        }
                        SettingsGroup(stringResource(R.string.pdf_quality))
                        Column(Modifier.selectableGroup()) {
                            listOf(150, 200, 300, 600).forEach { dpi ->
                                ChoiceRow("$dpi DPI", settings.pdfDpi == dpi, { prefs.update { it.copy(pdfDpi = dpi) } },
                                    Modifier.testTag("choice-dpi-$dpi"))
                            }
                        }
                    }
                    SettingsPage.MLKIT_MODE -> {
                        Column(Modifier.selectableGroup()) {
                            MlKitScannerMode.entries.forEach { mode ->
                                ChoiceRow(stringResource(mode.labelRes()), settings.mlKitScannerMode == mode,
                                    { prefs.update { it.copy(mlKitScannerMode = mode) } },
                                    Modifier.testTag("mlkit-mode-${mode.name}"),
                                    stringResource(mode.descriptionRes()))
                            }
                        }
                        Text(stringResource(R.string.settings_mlkit_mode_hint),
                            modifier = Modifier.padding(ScanSpacing.page),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    SettingsPage.EDITOR -> {
                        SettingsGroup(stringResource(R.string.settings_canvas))
                        ChoiceGroup(listOf(CanvasTone.DARK_GRAY to R.string.canvas_dark,
                            CanvasTone.LIGHT_GRAY to R.string.canvas_light, CanvasTone.NEAR_BLACK to R.string.canvas_black),
                            settings.canvas) { value -> prefs.update { it.copy(canvas = value) } }
                        Box(Modifier.padding(16.dp).fillMaxWidth().height(128.dp)
                            .background(settings.canvas.color, MaterialTheme.shapes.medium), contentAlignment = Alignment.Center) {
                            Box(Modifier.size(width = 65.dp, height = 92.dp).background(Color.White))
                        }
                    }
                    SettingsPage.LOCAL_AI -> {
                        val loaded = scanData
                        if (loaded == null) {
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(ScanSpacing.page))
                        } else {
                            LocalAiSettingsContent(
                                data = loaded,
                                openModels = {
                                    modelsReturnPage = SettingsPage.LOCAL_AI.name
                                    navigate(SettingsPage.MODELS)
                                },
                                onMessage = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
                                openPresets = { navigate(SettingsPage.QUALITY_PRESETS) }
                            )
                        }
                    }
                    SettingsPage.QUALITY_PRESETS -> {
                        val loaded = scanData
                        if (loaded == null) {
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(ScanSpacing.page))
                        } else {
                            QualityPresetSettingsContent(loaded.aiPreferences)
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
                                openDetail = { id ->
                                    selectedModelId = id
                                    navigate(SettingsPage.MODEL_DETAIL)
                                },
                                onMessage = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } }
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
                                onDeleted = {
                                    selectedModelId = null
                                    navigate(SettingsPage.MODELS)
                                }
                            )
                        }
                    }
                    SettingsPage.ABOUT -> {
                        val version = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
                        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall,
                            modifier = Modifier.padding(16.dp))
                        Text(stringResource(R.string.settings_version, version), modifier = Modifier.padding(horizontal = 16.dp))
                        SettingsEntry(ScanIcon.INFO, stringResource(R.string.settings_project), {
                            runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/sirarikako/KitsuneScan"))) }
                        })
                        SettingsEntry(ScanIcon.PDF, stringResource(R.string.settings_licenses), { navigate(SettingsPage.LICENSES) })
                    }
                    SettingsPage.LICENSES -> {
                        val files = listOf("Material Icons (Google)" to "material-icons.txt",
                            "MaterialKolor" to "materialkolor.txt", "Material Color Utilities" to "material-color-utilities.txt")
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
private fun Appearance(prefs: UiPreferences) {
    val settings = prefs.settings
    var seed by rememberSaveable(settings.seed) { mutableStateOf(seedHex(settings.seed)) }
    val parsed = parseSeed(seed)
    SettingsGroup(stringResource(R.string.settings_theme_mode))
    ChoiceGroup(listOf(ThemeMode.SYSTEM to R.string.theme_system, ThemeMode.LIGHT to R.string.theme_light,
        ThemeMode.DARK to R.string.theme_dark), settings.mode) { value -> prefs.update { it.copy(mode = value) } }
    SettingsGroup(stringResource(R.string.settings_color_source))
    ChoiceGroup(listOf(ColorSource.BRAND to R.string.color_brand, ColorSource.DYNAMIC to R.string.color_dynamic,
        ColorSource.CUSTOM to R.string.color_custom), settings.source) { value -> prefs.update { it.copy(source = value) } }
    if (settings.source == ColorSource.CUSTOM) {
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
    SettingsGroup(stringResource(R.string.preview))
    val preview = if (settings.source == ColorSource.CUSTOM && parsed != null) scanColors(ColorSource.CUSTOM, parsed, LocalScanDark.current)
        else MaterialTheme.colorScheme
    MaterialTheme(colorScheme = preview) {
        Card(Modifier.padding(horizontal = 16.dp).fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleMedium)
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
private fun <T> ChoiceGroup(options: List<Pair<T, Int>>, selected: T, onSelect: (T) -> Unit) {
    Column(Modifier.selectableGroup()) {
        options.forEach { (value, label) ->
            ChoiceRow(stringResource(label), selected == value, { onSelect(value) },
                Modifier.testTag("choice-" + value.toString()))
        }
    }
}

@Composable
private fun ChoiceRow(label: String, selected: Boolean, onSelect: () -> Unit, modifier: Modifier = Modifier,
    summary: String? = null) {
    Row(modifier.fillMaxWidth().heightIn(min = 56.dp)
        .selectable(selected = selected, onClick = onSelect, role = Role.RadioButton).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        RadioButton(selected = selected, onClick = null)
        if (summary == null) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
        } else {
            Column(Modifier.weight(1f).padding(vertical = ScanSpacing.small)) {
                Text(label, style = MaterialTheme.typography.bodyLarge)
                Text(summary, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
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
