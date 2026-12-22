package com.kitsunescan.core.designsystem

import androidx.compose.ui.graphics.Color
import com.materialkolor.PaletteStyle
import com.materialkolor.dynamicColorScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScanThemeTest {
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

        assertEquals(
            dynamicColorScheme(Color(KITSUNE_ORANGE_SEED), isDark = false, style = PaletteStyle.Fidelity),
            kitsuneLight
        )
        assertEquals(
            dynamicColorScheme(Color(KITSUNE_ORANGE_SEED), isDark = true, style = PaletteStyle.Fidelity),
            kitsuneDark
        )
        assertEquals(
            dynamicColorScheme(Color(INARI_ORANGE_SEED), isDark = false, style = PaletteStyle.Fidelity),
            inariLight
        )
        assertEquals(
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
