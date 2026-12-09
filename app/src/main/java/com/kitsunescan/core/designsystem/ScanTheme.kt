package com.kitsunescan.core.designsystem

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.view.WindowCompat
import com.materialkolor.dynamicColorScheme
import com.kitsunescan.engine.renderer.PageFilter

enum class ThemeMode { SYSTEM, LIGHT, DARK }
enum class ColorSource { BRAND, DYNAMIC, CUSTOM }
enum class CanvasTone(val color: Color) {
    DARK_GRAY(Color(0xFF383838)), LIGHT_GRAY(Color(0xFFE5E5E5)), NEAR_BLACK(Color(0xFF141414))
}
enum class ScannerChoice { GOOGLE, CAMERA }

data class UiSettings(
    val mode: ThemeMode = ThemeMode.SYSTEM,
    val source: ColorSource = ColorSource.BRAND,
    val seed: Int = 0xFF67558D.toInt(),
    val canvas: CanvasTone = CanvasTone.DARK_GRAY,
    val scanner: ScannerChoice = ScannerChoice.GOOGLE,
    val pdfDpi: Int = 300,
    val defaultFilter: PageFilter = PageFilter.ORIGINAL,
    val homeGrid: Boolean = true,
    val homeSortByName: Boolean = false,
    val mlKitScannerMode: MlKitScannerMode = MlKitScannerMode.FULL
)

/** One owner of persistent UI preferences; never stores document state. */
class UiPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("scan_ui", Context.MODE_PRIVATE)
    private inline fun <reified T : Enum<T>> read(key: String, fallback: T): T =
        enumValues<T>().firstOrNull { it.name == prefs.getString(key, null) } ?: fallback

    var settings by mutableStateOf(UiSettings(
        mode = read("theme_mode", ThemeMode.SYSTEM),
        source = read("color_source", ColorSource.BRAND),
        seed = prefs.getInt("seed", 0xFF67558D.toInt()) or 0xFF000000.toInt(),
        canvas = read("canvas", CanvasTone.DARK_GRAY),
        scanner = read("scanner", ScannerChoice.GOOGLE),
        pdfDpi = prefs.getInt("pdf_dpi", 300).takeIf { it in listOf(150, 200, 300, 600) } ?: 300,
        defaultFilter = read("default_filter", PageFilter.ORIGINAL),
        homeGrid = prefs.getBoolean("home_grid", true),
        homeSortByName = prefs.getBoolean("home_sort_by_name", false),
        mlKitScannerMode = MlKitScannerMode.fromStored(prefs.all["mlkit_scanner_mode"])
    ))
        private set

    fun update(transform: (UiSettings) -> UiSettings) {
        val next = transform(settings)
        require(next.pdfDpi in listOf(150, 200, 300, 600))
        settings = next.copy(seed = next.seed or 0xFF000000.toInt())
        prefs.edit().putString("theme_mode", settings.mode.name)
            .putString("color_source", settings.source.name).putInt("seed", settings.seed)
            .putString("canvas", settings.canvas.name).putString("scanner", settings.scanner.name)
            .putInt("pdf_dpi", settings.pdfDpi).putString("default_filter", settings.defaultFilter.name)
            .putBoolean("home_grid", settings.homeGrid)
            .putBoolean("home_sort_by_name", settings.homeSortByName)
            .putString("mlkit_scanner_mode", settings.mlKitScannerMode.name).apply()
    }
}

/** Read at import time without constructing Compose state. */
fun persistedDefaultFilter(context: Context): PageFilter {
    val name = context.applicationContext.getSharedPreferences("scan_ui", Context.MODE_PRIVATE)
        .getString("default_filter", null)
    return PageFilter.entries.firstOrNull { it.name == name } ?: PageFilter.ORIGINAL
}

val LocalUiPreferences = staticCompositionLocalOf<UiPreferences> { error("Missing UI preferences") }
val LocalCanvasTone = compositionLocalOf { CanvasTone.DARK_GRAY }
val LocalScanDark = compositionLocalOf { false }

/** V0.2 specified roles are exact; all other M3 roles use the same seed's tonal palette. */
fun brandColorScheme(dark: Boolean): ColorScheme {
    val base = dynamicColorScheme(seedColor = Color(0xFF67558D), isDark = dark)
    return if (dark) base.copy(
        primary = Color(0xFFD0BCFF), onPrimary = Color(0xFF38265B),
        primaryContainer = Color(0xFF4F3D73), onPrimaryContainer = Color(0xFFEBDDFF),
        surface = Color(0xFF141218), background = Color(0xFF141218),
        onSurface = Color(0xFFE6E0E9), onBackground = Color(0xFFE6E0E9),
        surfaceTint = Color(0xFFD0BCFF), inversePrimary = Color(0xFF67558D),
        primaryFixed = Color(0xFFEBDDFF), primaryFixedDim = Color(0xFFD0BCFF),
        onPrimaryFixed = Color(0xFF251344), onPrimaryFixedVariant = Color(0xFF4F3D73),
        secondaryFixed = Color(0xFFE9DEF8), onSecondaryFixed = Color(0xFF21182C)
    ) else base.copy(
        primary = Color(0xFF67558D), onPrimary = Color.White,
        primaryContainer = Color(0xFFEBDDFF), onPrimaryContainer = Color(0xFF251344),
        secondaryContainer = Color(0xFFE9DEF8), onSecondaryContainer = Color(0xFF21182C),
        surface = Color(0xFFFDF8FF), background = Color(0xFFFDF8FF),
        onSurface = Color(0xFF211B2C), onBackground = Color(0xFF211B2C),
        surfaceContainer = Color(0xFFF1ECF5), outline = Color(0xFF7B7584),
        surfaceTint = Color(0xFF67558D), inversePrimary = Color(0xFFD0BCFF),
        primaryFixed = Color(0xFFEBDDFF), primaryFixedDim = Color(0xFFD0BCFF),
        onPrimaryFixed = Color(0xFF251344), onPrimaryFixedVariant = Color(0xFF4F3D73),
        secondaryFixed = Color(0xFFE9DEF8), onSecondaryFixed = Color(0xFF21182C)
    )
}

@Composable
fun scanColors(source: ColorSource, seed: Int, dark: Boolean): ColorScheme {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(source, seed, dark, context, configuration) {
        when (source) {
            ColorSource.BRAND -> brandColorScheme(dark)
            ColorSource.DYNAMIC -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            ColorSource.CUSTOM -> dynamicColorScheme(seedColor = Color(seed), isDark = dark)
        }
    }
}

@Composable
fun KitsuneScanTheme(activity: ComponentActivity, preferences: UiPreferences, content: @Composable () -> Unit) {
    val settings = preferences.settings
    val dark = when (settings.mode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val scheme = scanColors(settings.source, settings.seed, dark)
    SideEffect {
        WindowCompat.getInsetsController(activity.window, activity.window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
    CompositionLocalProvider(LocalUiPreferences provides preferences, LocalCanvasTone provides settings.canvas,
        LocalScanDark provides dark) {
        MaterialTheme(colorScheme = scheme, typography = Typography(), shapes = Shapes(), content = content)
    }
}

fun parseSeed(text: String): Int? {
    val hex = text.trim().removePrefix("#")
    if (hex.length != 6 || hex.any { it !in "0123456789abcdefABCDEF" }) return null
    return hex.toLongOrNull(16)?.let { (it or 0xFF000000L).toInt() }
}

fun seedHex(seed: Int): String = String.format(java.util.Locale.ROOT, "#%06X", seed and 0xFFFFFF)
