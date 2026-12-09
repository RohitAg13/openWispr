package com.voicerewriter.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.voicerewriter.Settings
import com.voicerewriter.SettingsRepository

/**
 * OpenWispr theme system.
 *
 * Defaults to [ThemeMode.SYSTEM] + [ThemePalette.SUNSET] ("muted sunset": amber -> coral -> rose,
 * warm cream surfaces and plum ink) so existing installs keep their exact identity until the user
 * picks another appearance in Settings.
 */

/** Light/dark appearance override. */
enum class ThemeMode(val key: String, val label: String) {
    SYSTEM("system", "System"),
    LIGHT("light", "Light"),
    DARK("dark", "Dark");

    fun resolveDark(systemDark: Boolean): Boolean = when (this) {
        SYSTEM -> systemDark
        LIGHT -> false
        DARK -> true
    }

    companion object {
        fun from(key: String?): ThemeMode = entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

/** Curated color palettes plus Android 12+ Material You ([DYNAMIC]). */
enum class ThemePalette(val key: String, val label: String) {
    SUNSET("sunset", "Sunset"),
    GRAPHITE("graphite", "Graphite"),
    GROVE("grove", "Grove"),
    OCEAN("ocean", "Ocean"),
    IRIS("iris", "Iris"),
    DYNAMIC("dynamic", "Dynamic");

    companion object {
        fun from(key: String?): ThemePalette = entries.firstOrNull { it.key == key } ?: SUNSET

        /** Palettes offered in Settings for [sdkInt] (Material You requires Android 12 / API 31). */
        fun available(sdkInt: Int = Build.VERSION.SDK_INT): List<ThemePalette> =
            if (sdkInt >= Build.VERSION_CODES.S) entries.toList()
            else entries.filter { it != DYNAMIC }
    }
}

/**
 * Brand gradient & preview tokens that sit alongside Material 3's [ColorScheme].
 * Every screen that used to hardcode [SunsetBrush] / [MarkCream] reads [openWisprColors] instead.
 */
data class OpenWisprAccentColors(
    val accentStart: Color,
    val accentMid: Color,
    val accentEnd: Color,
    val onAccent: Color,
    val previewCanvas: Color,
    val previewAccent: Color,
    val previewSecondary: Color,
) {
    val brush: Brush
        get() = Brush.linearGradient(0f to accentStart, 0.52f to accentMid, 1f to accentEnd)
}

/**
 * Palette consumed by the Canvas-drawn floating [com.voicerewriter.BubbleView].
 *
 * Kept as pre-resolved ARGB ints so [com.voicerewriter.BubbleView.onDraw] does zero allocation
 * per frame while staying visually unified with the active [ThemePalette].
 */
data class BubblePalette(
    val surface: Int,
    val edge: Int,
    val mark: Int,
    val liftEdge: Int,
    val glow: Int,
    val listenFrom: Int,
    val listenTo: Int,
    val halo: Int,
    val onListen: Int,
    val copiedBg: Int,
    val copiedIcon: Int,
    val copiedText: Int,
    val quietShadow: Int,
    val liftedShadow: Int,
    val listenShadow: Int,
    val copiedShadow: Int,
)

// ---- original Sunset brand constants (kept for compatibility and Sunset defaults) ----
val BrandAmber = Color(0xFFEDB079)
val BrandCoral = Color(0xFFE07B52) // primary
val BrandCoralDeep = Color(0xFFC7623C)
val BrandRose = Color(0xFFC16560)
val BrandPlum = Color(0xFF4A2E27)
val MarkCream = Color(0xFFFCF8F4)

/** The signature muted-sunset gradient (~140deg): amber -> coral -> rose. */
val SunsetBrush: Brush
    get() = Brush.linearGradient(0f to BrandAmber, 0.52f to BrandCoral, 1f to BrandRose)

// ---- Sunset (default) ----
private val SunsetLightColors = lightColorScheme(
    primary = BrandCoral,
    onPrimary = MarkCream,
    primaryContainer = Color(0xFFF3E6D6),       // tint_panel
    onPrimaryContainer = BrandPlum,
    secondary = BrandRose,
    onSecondary = MarkCream,
    secondaryContainer = Color(0xFFF7E1DC),
    onSecondaryContainer = Color(0xFF5A2520),
    tertiary = BrandAmber,
    onTertiary = BrandPlum,
    background = Color(0xFFF6EFE6),             // cream_bg
    onBackground = Color(0xFF4B3A2E),           // ink
    surface = Color(0xFFFFFDFA),               // card
    onSurface = Color(0xFF4B3A2E),
    surfaceVariant = Color(0xFFF3E6D6),         // tint_panel
    onSurfaceVariant = Color(0xFF7E6B5B),       // ink_soft
    outline = Color(0xFFE7DECF),               // hairline
    outlineVariant = Color(0xFFE7DECF),
)

private val SunsetDarkColors = darkColorScheme(
    primary = Color(0xFFE68C66),               // lighter coral for contrast on plum
    onPrimary = Color(0xFF3A1F17),
    primaryContainer = Color(0xFF6B3A2A),
    onPrimaryContainer = Color(0xFFF3E6D6),
    secondary = BrandAmber,
    onSecondary = Color(0xFF3A1F17),
    secondaryContainer = Color(0xFF5A3A2A),
    onSecondaryContainer = Color(0xFFF6EFE6),
    tertiary = BrandAmber,
    background = Color(0xFF2E1D18),
    onBackground = Color(0xFFF6EFE6),
    surface = Color(0xFF3A2620),
    onSurface = Color(0xFFF6EFE6),
    surfaceVariant = Color(0xFF4A352C),
    onSurfaceVariant = Color(0xFFD8C4B4),
    outline = Color(0xFF5C463B),
    outlineVariant = Color(0xFF4A352C),
)

// ---- Graphite (crisp neutral monochrome + cobalt accent) ----
private val GraphiteLightColors = lightColorScheme(
    primary = Color(0xFF2558D4),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE6EEFE),
    onPrimaryContainer = Color(0xFF132B66),
    secondary = Color(0xFF4B5A78),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE9EEF5),
    onSecondaryContainer = Color(0xFF222D40),
    tertiary = Color(0xFF5B82E6),
    onTertiary = Color(0xFFFFFFFF),
    background = Color(0xFFF7F7F8),
    onBackground = Color(0xFF141518),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF141518),
    surfaceVariant = Color(0xFFECEEF2),
    onSurfaceVariant = Color(0xFF5A606E),
    outline = Color(0xFFDFE2E8),
    outlineVariant = Color(0xFFE7E9EE),
)

private val GraphiteDarkColors = darkColorScheme(
    primary = Color(0xFF6896FF),
    onPrimary = Color(0xFF0B1B3F),
    primaryContainer = Color(0xFF1D2E54),
    onPrimaryContainer = Color(0xFFDCE7FF),
    secondary = Color(0xFF97A6C4),
    onSecondary = Color(0xFF141B29),
    secondaryContainer = Color(0xFF222630),
    onSecondaryContainer = Color(0xFFE3E7F0),
    tertiary = Color(0xFF8EB1FF),
    onTertiary = Color(0xFF0B1B3F),
    background = Color(0xFF0E0F12),
    onBackground = Color(0xFFF2F3F5),
    surface = Color(0xFF16181D),
    onSurface = Color(0xFFF2F3F5),
    surfaceVariant = Color(0xFF20232B),
    onSurfaceVariant = Color(0xFFA4AAB8),
    outline = Color(0xFF2D313B),
    outlineVariant = Color(0xFF23262E),
)

// ---- Grove (calm sage / forest green) ----
private val GroveLightColors = lightColorScheme(
    primary = Color(0xFF2D7A57),
    onPrimary = Color(0xFFF7FBF8),
    primaryContainer = Color(0xFFDCEEE4),
    onPrimaryContainer = Color(0xFF163D2B),
    secondary = Color(0xFF4F8A6E),
    onSecondary = Color(0xFFF7FBF8),
    secondaryContainer = Color(0xFFE2EFE8),
    onSecondaryContainer = Color(0xFF1F4332),
    tertiary = Color(0xFF6BAF8D),
    onTertiary = Color(0xFF123123),
    background = Color(0xFFF3F7F4),
    onBackground = Color(0xFF1F3027),
    surface = Color(0xFFFAFDFB),
    onSurface = Color(0xFF1F3027),
    surfaceVariant = Color(0xFFE6EFE9),
    onSurfaceVariant = Color(0xFF546B5E),
    outline = Color(0xFFD4E2D9),
    outlineVariant = Color(0xFFDEEAE2),
)

private val GroveDarkColors = darkColorScheme(
    primary = Color(0xFF6AC497),
    onPrimary = Color(0xFF0F3121),
    primaryContainer = Color(0xFF204734),
    onPrimaryContainer = Color(0xFFD9F2E4),
    secondary = Color(0xFF8FD4B0),
    onSecondary = Color(0xFF103122),
    secondaryContainer = Color(0xFF223A2E),
    onSecondaryContainer = Color(0xFFE4F2EA),
    tertiary = Color(0xFF9CE0BC),
    onTertiary = Color(0xFF0F3121),
    background = Color(0xFF141E19),
    onBackground = Color(0xFFECF4EF),
    surface = Color(0xFF1C2922),
    onSurface = Color(0xFFECF4EF),
    surfaceVariant = Color(0xFF26372E),
    onSurfaceVariant = Color(0xFFAEC4B7),
    outline = Color(0xFF354A3F),
    outlineVariant = Color(0xFF283A30),
)

// ---- Ocean (cool coastal blue / teal) ----
private val OceanLightColors = lightColorScheme(
    primary = Color(0xFF256EA1),
    onPrimary = Color(0xFFF7FBFE),
    primaryContainer = Color(0xFFDCEBF7),
    onPrimaryContainer = Color(0xFF123550),
    secondary = Color(0xFF4986B0),
    onSecondary = Color(0xFFF7FBFE),
    secondaryContainer = Color(0xFFE1EEF7),
    onSecondaryContainer = Color(0xFF1A3B54),
    tertiary = Color(0xFF68A9D4),
    onTertiary = Color(0xFF102D42),
    background = Color(0xFFF2F6FA),
    onBackground = Color(0xFF1E2D3B),
    surface = Color(0xFFFAFCFE),
    onSurface = Color(0xFF1E2D3B),
    surfaceVariant = Color(0xFFE4EDF5),
    onSurfaceVariant = Color(0xFF53677A),
    outline = Color(0xFFD3E0EC),
    outlineVariant = Color(0xFFDDE8F2),
)

private val OceanDarkColors = darkColorScheme(
    primary = Color(0xFF6FB6E8),
    onPrimary = Color(0xFF0D2B42),
    primaryContainer = Color(0xFF1D425E),
    onPrimaryContainer = Color(0xFFD8ECFA),
    secondary = Color(0xFF94C9EE),
    onSecondary = Color(0xFF0E2C42),
    secondaryContainer = Color(0xFF1E3547),
    onSecondaryContainer = Color(0xFFE3EFF8),
    tertiary = Color(0xFFA2D4F5),
    onTertiary = Color(0xFF0D2B42),
    background = Color(0xFF131C26),
    onBackground = Color(0xFFEBF2F8),
    surface = Color(0xFF1B2734),
    onSurface = Color(0xFFEBF2F8),
    surfaceVariant = Color(0xFF243445),
    onSurfaceVariant = Color(0xFFACBFCE),
    outline = Color(0xFF33475C),
    outlineVariant = Color(0xFF263749),
)

// ---- Iris (soft violet / indigo) ----
private val IrisLightColors = lightColorScheme(
    primary = Color(0xFF6B4EC2),
    onPrimary = Color(0xFFFAF8FF),
    primaryContainer = Color(0xFFEAE3FA),
    onPrimaryContainer = Color(0xFF2D1D5C),
    secondary = Color(0xFF8468CE),
    onSecondary = Color(0xFFFAF8FF),
    secondaryContainer = Color(0xFFEFEAF9),
    onSecondaryContainer = Color(0xFF372469),
    tertiary = Color(0xFFA48BE6),
    onTertiary = Color(0xFF25164D),
    background = Color(0xFFF6F3FA),
    onBackground = Color(0xFF2A223A),
    surface = Color(0xFFFCFBFD),
    onSurface = Color(0xFF2A223A),
    surfaceVariant = Color(0xFFECE6F5),
    onSurfaceVariant = Color(0xFF64597A),
    outline = Color(0xFFDFD6EC),
    outlineVariant = Color(0xFFE7E0F2),
)

private val IrisDarkColors = darkColorScheme(
    primary = Color(0xFFAB90F2),
    onPrimary = Color(0xFF24144D),
    primaryContainer = Color(0xFF402D73),
    onPrimaryContainer = Color(0xFFEAE3FA),
    secondary = Color(0xFFC2AEF7),
    onSecondary = Color(0xFF25154F),
    secondaryContainer = Color(0xFF342854),
    onSecondaryContainer = Color(0xFFEFEAF9),
    tertiary = Color(0xFFCFC0FA),
    onTertiary = Color(0xFF24144D),
    background = Color(0xFF1A1624),
    onBackground = Color(0xFFF1ECF8),
    surface = Color(0xFF231E30),
    onSurface = Color(0xFFF1ECF8),
    surfaceVariant = Color(0xFF2F2840),
    onSurfaceVariant = Color(0xFFBEB3D1),
    outline = Color(0xFF423957),
    outlineVariant = Color(0xFF322B44),
)

/** Resolve the static Material 3 [ColorScheme] for any built-in [palette] and [dark] state. */
fun colorSchemeFor(palette: ThemePalette, dark: Boolean): ColorScheme = when (palette) {
    ThemePalette.SUNSET, ThemePalette.DYNAMIC -> if (dark) SunsetDarkColors else SunsetLightColors
    ThemePalette.GRAPHITE -> if (dark) GraphiteDarkColors else GraphiteLightColors
    ThemePalette.GROVE -> if (dark) GroveDarkColors else GroveLightColors
    ThemePalette.OCEAN -> if (dark) OceanDarkColors else OceanLightColors
    ThemePalette.IRIS -> if (dark) IrisDarkColors else IrisLightColors
}

/** Resolve brand gradient & preview orb colors for [palette] + [dark] (or [dynamicScheme]). */
fun accentColorsFor(
    palette: ThemePalette,
    dark: Boolean,
    dynamicScheme: ColorScheme? = null,
): OpenWisprAccentColors = when (palette) {
    ThemePalette.DYNAMIC -> {
        val scheme = dynamicScheme ?: colorSchemeFor(ThemePalette.SUNSET, dark)
        OpenWisprAccentColors(
            accentStart = scheme.tertiary,
            accentMid = scheme.primary,
            accentEnd = scheme.secondary,
            onAccent = scheme.onPrimary,
            previewCanvas = scheme.background,
            previewAccent = scheme.primary,
            previewSecondary = scheme.tertiary,
        )
    }
    ThemePalette.SUNSET -> OpenWisprAccentColors(
        accentStart = BrandAmber,
        accentMid = BrandCoral,
        accentEnd = BrandRose,
        onAccent = MarkCream,
        previewCanvas = if (dark) SunsetDarkColors.background else SunsetLightColors.background,
        previewAccent = if (dark) SunsetDarkColors.primary else BrandCoral,
        previewSecondary = BrandAmber,
    )
    ThemePalette.GRAPHITE -> OpenWisprAccentColors(
        accentStart = Color(0xFF5B87F5),
        accentMid = Color(0xFF2B5FE0),
        accentEnd = Color(0xFF1E44B0),
        onAccent = Color(0xFFFFFFFF),
        previewCanvas = if (dark) GraphiteDarkColors.background else GraphiteLightColors.background,
        previewAccent = if (dark) GraphiteDarkColors.primary else GraphiteLightColors.primary,
        previewSecondary = if (dark) GraphiteDarkColors.secondary else GraphiteLightColors.secondary,
    )
    ThemePalette.GROVE -> OpenWisprAccentColors(
        accentStart = Color(0xFF68B890),
        accentMid = Color(0xFF2F825C),
        accentEnd = Color(0xFF216146),
        onAccent = Color(0xFFF7FBF8),
        previewCanvas = if (dark) GroveDarkColors.background else GroveLightColors.background,
        previewAccent = if (dark) GroveDarkColors.primary else GroveLightColors.primary,
        previewSecondary = if (dark) GroveDarkColors.tertiary else GroveLightColors.tertiary,
    )
    ThemePalette.OCEAN -> OpenWisprAccentColors(
        accentStart = Color(0xFF6BB2DF),
        accentMid = Color(0xFF2B79B0),
        accentEnd = Color(0xFF1E568A),
        onAccent = Color(0xFFF7FBFE),
        previewCanvas = if (dark) OceanDarkColors.background else OceanLightColors.background,
        previewAccent = if (dark) OceanDarkColors.primary else OceanLightColors.primary,
        previewSecondary = if (dark) OceanDarkColors.tertiary else OceanLightColors.tertiary,
    )
    ThemePalette.IRIS -> OpenWisprAccentColors(
        accentStart = Color(0xFFA88CE8),
        accentMid = Color(0xFF7152C7),
        accentEnd = Color(0xFF563BA3),
        onAccent = Color(0xFFFAF8FF),
        previewCanvas = if (dark) IrisDarkColors.background else IrisLightColors.background,
        previewAccent = if (dark) IrisDarkColors.primary else IrisLightColors.primary,
        previewSecondary = if (dark) IrisDarkColors.tertiary else IrisLightColors.tertiary,
    )
}

/**
 * Resolve the Canvas bubble palette for [palette] and [dark].
 *
 * [ThemePalette.SUNSET] reproduces the exact OKLCH-derived bubble hex values from the original
 * design; every other palette mirrors the same light/dark contrast structure in its own hue.
 */
fun bubblePaletteFor(
    palette: ThemePalette,
    dark: Boolean,
    dynamicScheme: ColorScheme? = null,
): BubblePalette {
    if (palette == ThemePalette.DYNAMIC && dynamicScheme != null) {
        return BubblePalette(
            surface = dynamicScheme.surface.toArgb(),
            edge = dynamicScheme.outline.toArgb(),
            mark = dynamicScheme.primary.toArgb(),
            liftEdge = dynamicScheme.primary.toArgb(),
            glow = dynamicScheme.primaryContainer.toArgb(),
            listenFrom = dynamicScheme.tertiary.toArgb(),
            listenTo = dynamicScheme.primary.toArgb(),
            halo = dynamicScheme.primary.toArgb(),
            onListen = dynamicScheme.onPrimary.toArgb(),
            copiedBg = if (dark) dynamicScheme.onBackground.toArgb() else dynamicScheme.onSurface.toArgb(),
            copiedIcon = if (dark) 0xFF137738.toInt() else 0xFFA1E4AE.toInt(),
            copiedText = if (dark) dynamicScheme.background.toArgb() else dynamicScheme.surface.toArgb(),
            quietShadow = if (dark) 0xA6000000.toInt() else 0x4D000000,
            liftedShadow = if (dark) 0xB3000000.toInt() else 0x73000000,
            listenShadow = withAlpha(dynamicScheme.primary.toArgb(), 0x99),
            copiedShadow = if (dark) 0x99000000.toInt() else 0x80000000.toInt(),
        )
    }

    return when (palette) {
        ThemePalette.SUNSET, ThemePalette.DYNAMIC -> BubblePalette(
            surface = if (dark) 0xFF2F231E.toInt() else 0xFFFFFDF9.toInt(),
            edge = if (dark) 0xFF594941.toInt() else 0xFFE0D6CA.toInt(),
            mark = if (dark) 0xFFF4A16D.toInt() else 0xFFCD6E4C.toInt(),
            liftEdge = 0xFFDE8D6A.toInt(),
            glow = if (dark) 0xFFB46B40.toInt() else 0xFFFFCCA1.toInt(),
            listenFrom = 0xFFF4AD67.toInt(),
            listenTo = 0xFFD86A4D.toInt(),
            halo = 0xFFE67D58.toInt(),
            onListen = 0xFFFFFBF4.toInt(),
            copiedBg = if (dark) 0xFFF6F1E9.toInt() else 0xFF3B2921.toInt(),
            copiedIcon = if (dark) 0xFF137738.toInt() else 0xFFA1E4AE.toInt(),
            copiedText = if (dark) 0xFF36241D.toInt() else 0xFFFFFBF4.toInt(),
            quietShadow = if (dark) 0xA6000000.toInt() else 0x4D5A4232,
            liftedShadow = if (dark) 0xB3000000.toInt() else 0x735A4232,
            listenShadow = 0x99A24A2E.toInt(),
            copiedShadow = if (dark) 0x99000000.toInt() else 0x80231A14.toInt(),
        )
        ThemePalette.GRAPHITE -> BubblePalette(
            surface = if (dark) 0xFF181A20.toInt() else 0xFFFFFFFF.toInt(),
            edge = if (dark) 0xFF343946.toInt() else 0xFFD8DCE4.toInt(),
            mark = if (dark) 0xFF79A2FF.toInt() else 0xFF2558D4.toInt(),
            liftEdge = if (dark) 0xFF79A2FF.toInt() else 0xFF4D79E8.toInt(),
            glow = if (dark) 0xFF2E54B3.toInt() else 0xFFB8CEFF.toInt(),
            listenFrom = 0xFF5B87F5.toInt(),
            listenTo = 0xFF2558D4.toInt(),
            halo = 0xFF4A78EE.toInt(),
            onListen = 0xFFFFFFFF.toInt(),
            copiedBg = if (dark) 0xFFF2F3F5.toInt() else 0xFF16181D.toInt(),
            copiedIcon = if (dark) 0xFF137738.toInt() else 0xFFA1E4AE.toInt(),
            copiedText = if (dark) 0xFF16181D.toInt() else 0xFFFFFFFF.toInt(),
            quietShadow = if (dark) 0xA6000000.toInt() else 0x4D1E2430,
            liftedShadow = if (dark) 0xB3000000.toInt() else 0x731E2430,
            listenShadow = 0x991E44A8.toInt(),
            copiedShadow = if (dark) 0x99000000.toInt() else 0x80101216.toInt(),
        )
        ThemePalette.GROVE -> BubblePalette(
            surface = if (dark) 0xFF1C2922.toInt() else 0xFFFAFDFB.toInt(),
            edge = if (dark) 0xFF374D41.toInt() else 0xFFCEE0D5.toInt(),
            mark = if (dark) 0xFF73CEA0.toInt() else 0xFF2D7A57.toInt(),
            liftEdge = if (dark) 0xFF73CEA0.toInt() else 0xFF4D9975.toInt(),
            glow = if (dark) 0xFF2E7553.toInt() else 0xFFB5E6CD.toInt(),
            listenFrom = 0xFF68B890.toInt(),
            listenTo = 0xFF297553.toInt(),
            halo = 0xFF439D73.toInt(),
            onListen = 0xFFF7FBF8.toInt(),
            copiedBg = if (dark) 0xFFECF4EF.toInt() else 0xFF1A2B22.toInt(),
            copiedIcon = if (dark) 0xFF137738.toInt() else 0xFFA1E4AE.toInt(),
            copiedText = if (dark) 0xFF1A2B22.toInt() else 0xFFF7FBF8.toInt(),
            quietShadow = if (dark) 0xA6000000.toInt() else 0x4D1F382B,
            liftedShadow = if (dark) 0xB3000000.toInt() else 0x731F382B,
            listenShadow = 0x991F5C41.toInt(),
            copiedShadow = if (dark) 0x99000000.toInt() else 0x80121F18.toInt(),
        )
        ThemePalette.OCEAN -> BubblePalette(
            surface = if (dark) 0xFF1B2734.toInt() else 0xFFFAFCFE.toInt(),
            edge = if (dark) 0xFF354A60.toInt() else 0xFFCCDBE9.toInt(),
            mark = if (dark) 0xFF78BFF0.toInt() else 0xFF256EA1.toInt(),
            liftEdge = if (dark) 0xFF78BFF0.toInt() else 0xFF498EC0.toInt(),
            glow = if (dark) 0xFF28608C.toInt() else 0xFFB5DCF5.toInt(),
            listenFrom = 0xFF6BB2DF.toInt(),
            listenTo = 0xFF246CA0.toInt(),
            halo = 0xFF4291C8.toInt(),
            onListen = 0xFFF7FBFE.toInt(),
            copiedBg = if (dark) 0xFFEBF2F8.toInt() else 0xFF182635.toInt(),
            copiedIcon = if (dark) 0xFF137738.toInt() else 0xFFA1E4AE.toInt(),
            copiedText = if (dark) 0xFF182635.toInt() else 0xFFF7FBFE.toInt(),
            quietShadow = if (dark) 0xA6000000.toInt() else 0x4D1B3045,
            liftedShadow = if (dark) 0xB3000000.toInt() else 0x731B3045,
            listenShadow = 0x991B527A.toInt(),
            copiedShadow = if (dark) 0x99000000.toInt() else 0x80101B26.toInt(),
        )
        ThemePalette.IRIS -> BubblePalette(
            surface = if (dark) 0xFF231E30.toInt() else 0xFFFCFBFD.toInt(),
            edge = if (dark) 0xFF443B5C.toInt() else 0xFFDBD2EB.toInt(),
            mark = if (dark) 0xFFB197F5.toInt() else 0xFF6B4EC2.toInt(),
            liftEdge = if (dark) 0xFFB197F5.toInt() else 0xFF886CD6.toInt(),
            glow = if (dark) 0xFF533A99.toInt() else 0xFFD5C4FA.toInt(),
            listenFrom = 0xFFA88CE8.toInt(),
            listenTo = 0xFF694BC0.toInt(),
            halo = 0xFF886BD8.toInt(),
            onListen = 0xFFFAF8FF.toInt(),
            copiedBg = if (dark) 0xFFF1ECF8.toInt() else 0xFF251D38.toInt(),
            copiedIcon = if (dark) 0xFF137738.toInt() else 0xFFA1E4AE.toInt(),
            copiedText = if (dark) 0xFF251D38.toInt() else 0xFFFAF8FF.toInt(),
            quietShadow = if (dark) 0xA6000000.toInt() else 0x4D2F234A,
            liftedShadow = if (dark) 0xB3000000.toInt() else 0x732F234A,
            listenShadow = 0x994F3696.toInt(),
            copiedShadow = if (dark) 0x99000000.toInt() else 0x801A1429.toInt(),
        )
    }
}

private fun withAlpha(argb: Int, alpha: Int): Int = (argb and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)

/** Resolve a Material 3 [ColorScheme] with Android 12+ Material You support when [context] is available. */
fun resolveColorScheme(context: Context, palette: ThemePalette, dark: Boolean): ColorScheme =
    if (palette == ThemePalette.DYNAMIC && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else {
        colorSchemeFor(palette, dark)
    }

val LocalOpenWisprColors = staticCompositionLocalOf {
    accentColorsFor(ThemePalette.SUNSET, dark = false)
}

/** Active brand gradient and foreground tokens for the current [OpenWisprTheme]. */
val openWisprColors: OpenWisprAccentColors
    @Composable get() = LocalOpenWisprColors.current

/**
 * In-memory cache of the last-observed theme prefs so opening a secondary activity
 * (Settings, Vocab, etc.) paints the user's chosen theme on frame 0 without a Sunset flash
 * while DataStore completes its async read.
 */
internal object ThemePrefsCache {
    @Volatile var mode: ThemeMode = ThemeMode.SYSTEM
    @Volatile var palette: ThemePalette = ThemePalette.SUNSET

    fun update(mode: ThemeMode, palette: ThemePalette) {
        this.mode = mode
        this.palette = palette
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun OpenWisprTheme(
    dark: Boolean? = null,
    palette: ThemePalette? = null,
    updateSystemBars: Boolean = true,
    lightStatusBarOnLight: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val systemDark = isSystemInDarkTheme()

    val resolvedMode: ThemeMode
    val resolvedPalette: ThemePalette
    if (dark != null && palette != null) {
        resolvedMode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT
        resolvedPalette = palette
    } else if (view.isInEditMode) {
        resolvedMode = ThemeMode.SYSTEM
        resolvedPalette = palette ?: ThemePalette.SUNSET
    } else {
        val repo = remember(context) { SettingsRepository(context.applicationContext) }
        val initial = remember {
            Settings(themeMode = ThemePrefsCache.mode, themePalette = ThemePrefsCache.palette)
        }
        val settings by repo.settings.collectAsState(initial = initial)
        ThemePrefsCache.update(settings.themeMode, settings.themePalette)
        resolvedMode = settings.themeMode
        resolvedPalette = palette ?: settings.themePalette
    }

    val isDark = dark ?: resolvedMode.resolveDark(systemDark)
    val dynamicScheme = remember(context, resolvedPalette, isDark) {
        if (resolvedPalette == ThemePalette.DYNAMIC && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (isDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        } else {
            null
        }
    }
    val colorScheme = dynamicScheme ?: colorSchemeFor(resolvedPalette, isDark)
    val accentColors = accentColorsFor(resolvedPalette, isDark, dynamicScheme)

    if (updateSystemBars && !view.isInEditMode) {
        SideEffect {
            val window = context.findActivity()?.window ?: return@SideEffect
            val insets = WindowCompat.getInsetsController(window, view)
            insets.isAppearanceLightStatusBars = if (lightStatusBarOnLight) !isDark else false
            insets.isAppearanceLightNavigationBars = !isDark
        }
    }

    CompositionLocalProvider(LocalOpenWisprColors provides accentColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = OpenWisprTypography,
            content = content,
        )
    }
}
