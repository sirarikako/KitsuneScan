package com.kitsunescan.core.designsystem

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import com.materialkolor.PaletteStyle
import com.materialkolor.dynamicColorScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScanThemeTest {
    private fun assertColorSchemeEquals(expected: ColorScheme, actual: ColorScheme) {
        assertEquals(expected.primary, actual.primary)
        assertEquals(expected.onPrimary, actual.onPrimary)
        assertEquals(expected.primaryContainer, actual.primaryContainer)
        assertEquals(expected.onPrimaryContainer, actual.onPrimaryContainer)
        assertEquals(expected.secondaryContainer, actual.secondaryContainer)
        assertEquals(expected.onSecondaryContainer, actual.onSecondaryContainer)
        assertEquals(expected.surface, actual.surface)
        assertEquals(expected.surfaceContainer, actual.surfaceContainer)
        assertEquals(expected.onSurface, actual.onSurface)
        assertEquals(expected.outline, actual.outline)
    }

    @Test
    fun brandAndInariUseFidelityAndStayDistinct() {
        val kitsuneLight = brandColorScheme(false)
        val kitsuneDark = brandColorScheme(true)
        val inariLight = inariColorScheme(false)
        val inariDark = inariColorScheme(true)
        val tonalSpotLight = dynamicColorScheme(
            seedColor = Color(KITSUNE_ORANGE_SEED),
            isDark = false,
            style = PaletteStyle.TonalSpot
        )

        assertColorSchemeEquals(
            dynamicColorScheme(Color(KITSUNE_ORANGE_SEED), isDark = false, style = PaletteStyle.Fidelity),
            kitsuneLight
        )
        assertColorSchemeEquals(
            dynamicColorScheme(Color(KITSUNE_ORANGE_SEED), isDark = true, style = PaletteStyle.Fidelity),
            kitsuneDark
        )
        assertColorSchemeEquals(
            dynamicColorScheme(Color(INARI_ORANGE_SEED), isDark = false, style = PaletteStyle.Fidelity),
            inariLight
        )
        assertColorSchemeEquals(
            dynamicColorScheme(Color(INARI_ORANGE_SEED), isDark = true, style = PaletteStyle.Fidelity),
            inariDark
        )
        assertNotEquals(kitsuneLight.primary, tonalSpotLight.primary)
        assertNotEquals(kitsuneLight.primary, inariLight.primary)
        assertNotEquals(kitsuneDark.primary, inariDark.primary)
        assertNotEquals(kitsuneLight.surface, kitsuneDark.surface)
    }

    @Test
    fun seedParsingAndDefaultsMatchKitsuneOrange() {
        assertEquals(KITSUNE_ORANGE_SEED, UiSettings().seed)
        assertEquals(ColorSource.BRAND, UiSettings().source)
        assertEquals(0xFFC85B1E.toInt(), parseSeed("#C85B1E"))
        assertEquals(0xFFC94A28.toInt(), parseSeed("c94a28"))
        assertNull(parseSeed("#FFF"))
        assertNull(parseSeed("invalid"))
        assertEquals("#C85B1E", seedHex(KITSUNE_ORANGE_SEED))
    }
}
