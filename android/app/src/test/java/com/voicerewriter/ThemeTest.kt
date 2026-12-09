package com.voicerewriter

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.voicerewriter.ui.BrandCoral
import com.voicerewriter.ui.ThemeMode
import com.voicerewriter.ui.ThemePalette
import com.voicerewriter.ui.accentColorsFor
import com.voicerewriter.ui.bubblePaletteFor
import com.voicerewriter.ui.colorSchemeFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins theme preference resolution, backwards-compatible Sunset defaults, Android 12+ Dynamic
 * availability gating, and bubble palette synchronization.
 */
class ThemeTest {

    @Test fun settingsDefaultToSystemSunset() {
        val defaults = Settings()
        assertEquals(ThemeMode.SYSTEM, defaults.themeMode)
        assertEquals(ThemePalette.SUNSET, defaults.themePalette)
    }

    @Test fun themeModeRoundTripsAndFallsBackToSystem() {
        ThemeMode.entries.forEach { mode ->
            assertEquals(mode, ThemeMode.from(mode.key))
        }
        assertEquals(ThemeMode.SYSTEM, ThemeMode.from(null))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.from(""))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.from("unknown"))
    }

    @Test fun themeModeResolvesDarkState() {
        assertFalse(ThemeMode.SYSTEM.resolveDark(systemDark = false))
        assertTrue(ThemeMode.SYSTEM.resolveDark(systemDark = true))
        assertFalse(ThemeMode.LIGHT.resolveDark(systemDark = true))
        assertFalse(ThemeMode.LIGHT.resolveDark(systemDark = false))
        assertTrue(ThemeMode.DARK.resolveDark(systemDark = false))
        assertTrue(ThemeMode.DARK.resolveDark(systemDark = true))
    }

    @Test fun themePaletteRoundTripsAndFallsBackToSunset() {
        ThemePalette.entries.forEach { palette ->
            assertEquals(palette, ThemePalette.from(palette.key))
        }
        assertEquals(ThemePalette.SUNSET, ThemePalette.from(null))
        assertEquals(ThemePalette.SUNSET, ThemePalette.from(""))
        assertEquals(ThemePalette.SUNSET, ThemePalette.from("neon"))
    }

    @Test fun dynamicPaletteGatedToAndroid12Plus() {
        assertFalse(ThemePalette.available(sdkInt = 30).contains(ThemePalette.DYNAMIC))
        assertTrue(ThemePalette.available(sdkInt = 31).contains(ThemePalette.DYNAMIC))
        assertTrue(ThemePalette.available(sdkInt = 36).contains(ThemePalette.DYNAMIC))
    }

    @Test fun sunsetPreservesOriginalBrandAndBubbleColors() {
        val light = colorSchemeFor(ThemePalette.SUNSET, dark = false)
        assertEquals(BrandCoral, light.primary)
        assertEquals(Color(0xFFF6EFE6), light.background)
        assertEquals(Color(0xFFFFFDFA), light.surface)

        val dark = colorSchemeFor(ThemePalette.SUNSET, dark = true)
        assertEquals(Color(0xFFE68C66), dark.primary)
        assertEquals(Color(0xFF2E1D18), dark.background)

        val lightBubble = bubblePaletteFor(ThemePalette.SUNSET, dark = false)
        assertEquals(0xFFFFFDF9.toInt(), lightBubble.surface)
        assertEquals(0xFFCD6E4C.toInt(), lightBubble.mark)
        assertEquals(0xFFF4AD67.toInt(), lightBubble.listenFrom)
        assertEquals(0xFFD86A4D.toInt(), lightBubble.listenTo)

        val darkBubble = bubblePaletteFor(ThemePalette.SUNSET, dark = true)
        assertEquals(0xFF2F231E.toInt(), darkBubble.surface)
        assertEquals(0xFFF4A16D.toInt(), darkBubble.mark)
    }

    @Test fun everyBuiltInPaletteHasDistinctLightAndDarkSchemesAndBubbles() {
        val builtIns = ThemePalette.entries.filter { it != ThemePalette.DYNAMIC }
        builtIns.forEach { palette ->
            val light = colorSchemeFor(palette, dark = false)
            val dark = colorSchemeFor(palette, dark = true)
            assertNotEquals("${palette.key} light/dark backgrounds should differ", light.background, dark.background)
            assertNotEquals("${palette.key} light primary/onPrimary should differ", light.primary, light.onPrimary)
            assertNotEquals("${palette.key} dark primary/onPrimary should differ", dark.primary, dark.onPrimary)

            val lightBubble = bubblePaletteFor(palette, dark = false)
            val darkBubble = bubblePaletteFor(palette, dark = true)
            assertNotEquals("${palette.key} bubble light/dark surfaces should differ", lightBubble.surface, darkBubble.surface)
            assertNotEquals("${palette.key} bubble light surface/mark should differ", lightBubble.surface, lightBubble.mark)
            assertNotEquals("${palette.key} bubble dark surface/mark should differ", darkBubble.surface, darkBubble.mark)
        }
    }

    @Test fun dynamicPaletteUsesSuppliedColorSchemeAndFallsBackWhenNull() {
        val customScheme = colorSchemeFor(ThemePalette.OCEAN, dark = false)
        val accent = accentColorsFor(ThemePalette.DYNAMIC, dark = false, dynamicScheme = customScheme)
        assertEquals(customScheme.primary, accent.accentMid)
        assertEquals(customScheme.onPrimary, accent.onAccent)

        val bubble = bubblePaletteFor(ThemePalette.DYNAMIC, dark = false, dynamicScheme = customScheme)
        assertEquals(customScheme.surface.toArgb(), bubble.surface)
        assertEquals(customScheme.primary.toArgb(), bubble.mark)

        val fallbackBubble = bubblePaletteFor(ThemePalette.DYNAMIC, dark = false, dynamicScheme = null)
        assertEquals(bubblePaletteFor(ThemePalette.SUNSET, dark = false), fallbackBubble)
    }
}
