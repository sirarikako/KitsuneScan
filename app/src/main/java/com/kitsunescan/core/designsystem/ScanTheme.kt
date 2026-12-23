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
import com.materialkolor.PaletteStyle
import com.materialkolor.dynamicColorScheme

enum class ThemeMode { SYSTEM, LIGHT, DARK }
enum class ColorSource { BRAND, INARI, DYNAMIC, CUSTOM }
enum class CanvasTone(val color: Color) {
    DARK_GRAY(Color(0xFF383838)), LIGHT_GRAY(Color(0xFFE5E5E5)), NEAR_BLACK(Color(0xFF141414))
}
enum class ScannerChoice { GOOGLE, CAMERA }

const val KITSUNE_ORANGE_SEED: Int = 0xFFC85B1E.toInt()
const val INARI_ORANGE_SEED: Int = 0xFFC94A28.toInt()

data class CardFrost(val radius: Int = 4, val opacity: Int = 60) {
    init {
        require(radius in 0..16 && opacity in 0..100)
    }
    val alpha get() = opacity / 100f
}

data class UiSettings(
    val mode: ThemeMode = ThemeMode.SYSTEM,
    val source: ColorSource = ColorSource.BRAND,
    val seed: Int = KITSUNE_ORANGE_SEED,
    val canvas: CanvasTone = CanvasTone.DARK_GRAY,
    val scanner: ScannerChoice = ScannerChoice.GOOGLE,
    val pdfDpi: Int = 300,
    val homeGrid: Boolean = true,
    val homeSortByName: Boolean = false,
    val mlKitScannerMode: MlKitScannerMode = MlKitScannerMode.FULL,
    val frost: CardFrost = CardFrost()
)

/** One owner of persistent UI preferences; never stores document state. */
class UiPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("scan_ui", Context.MODE_PRIVATE)
    private inline fun <reified T : Enum<T>> read(key: String, fallback: T): T =
        enumValues<T>().firstOrNull { it.name == prefs.getString(key, null) } ?: fallback

    var settings by mutableStateOf(UiSettings(
        mode = read("theme_mode", ThemeMode.SYSTEM),
        source = read("color_source", ColorSource.BRAND),
        seed = prefs.getInt("seed", KITSUNE_ORANGE_SEED) or 0xFF000000.toInt(),
        canvas = read("canvas", CanvasTone.DARK_GRAY),
        scanner = read("scanner", ScannerChoice.GOOGLE),
        pdfDpi = prefs.getInt("pdf_dpi", 300).takeIf { it in listOf(150, 200, 300, 600) } ?: 300,
        homeGrid = prefs.getBoolean("home_grid", true),
        homeSortByName = prefs.getBoolean("home_sort_by_name", false),
        mlKitScannerMode = MlKitScannerMode.fromStored(prefs.all["mlkit_scanner_mode"]),
        frost = CardFrost(
            (prefs.all["frost_radius"] as? Int)?.takeIf { it in 0..16 } ?: CardFrost().radius,
            (prefs.all["frost_opacity"] as? Int)?.takeIf { it in 0..100 } ?: CardFrost().opacity
        )
    ))
        private set

    fun update(transform: (UiSettings) -> UiSettings) {
        val next = transform(settings)
        require(next.pdfDpi in listOf(150, 200, 300, 600))
        settings = next.copy(seed = next.seed or 0xFF000000.toInt())
        prefs.edit().putString("theme_mode", settings.mode.name)
            .putString("color_source", settings.source.name).putInt("seed", settings.seed)
            .putString("canvas", settings.canvas.name).putString("scanner", settings.scanner.name)
            .putInt("pdf_dpi", settings.pdfDpi)
            .putInt("frost_radius", settings.frost.radius).putInt("frost_opacity", settings.frost.opacity)
            .putBoolean("home_grid", settings.homeGrid)
            .putBoolean("home_sort_by_name", settings.homeSortByName)
            .putString("mlkit_scanner_mode", settings.mlKitScannerMode.name).apply()
    }
}

val LocalUiPreferences = staticCompositionLocalOf<UiPreferences> { error("Missing UI preferences") }
val LocalCanvasTone = compositionLocalOf { CanvasTone.DARK_GRAY }
val LocalScanDark = compositionLocalOf { false }

/** Default Kitsune orange brand palette using Fidelity style to preserve fox chroma with WCAG contrast. */
fun brandColorScheme(dark: Boolean): ColorScheme =
    dynamicColorScheme(seedColor = Color(KITSUNE_ORANGE_SEED), isDark = dark, style = PaletteStyle.Fidelity)

/** Secondary Inari orange brand palette using Fidelity style. */
fun inariColorScheme(dark: Boolean): ColorScheme =
    dynamicColorScheme(seedColor = Color(INARI_ORANGE_SEED), isDark = dark, style = PaletteStyle.Fidelity)

@Composable
fun scanColors(source: ColorSource, seed: Int, dark: Boolean): ColorScheme {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(source, seed, dark, context, configuration) {
        when (source) {
            ColorSource.BRAND -> brandColorScheme(dark)
            ColorSource.INARI -> inariColorScheme(dark)
            ColorSource.DYNAMIC -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            ColorSource.CUSTOM -> dynamicColorScheme(seedColor = Color(seed), isDark = dark, style = PaletteStyle.Fidelity)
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
