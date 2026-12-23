package app.safecircle

import android.app.Activity
import android.content.SharedPreferences
import android.content.res.AssetManager
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.core.view.WindowCompat

/*
 * Look and feel. The interface is nearly colourless on purpose: green, amber and red are the only real colours, and
 * they always mean the same thing in every theme (green = fine, amber = check on them, red = SOS and real alarms
 * only). ThemeTest checks every text colour against its background in every theme, light and dark.
 */

/** The neutral tones one theme is made of, for light or dark. Containers step from the page outwards. */
class Tones(
    val page: Color, val lowest: Color, val low: Color, val mid: Color, val high: Color, val highest: Color,
    val ink: Color, val ink2: Color, val line: Color, val line2: Color,
    val accent: Color, val onAccent: Color, val tonal: Color,
)

class Palette(val key: String, val title: Int, val light: Tones, val dark: Tones)

/** Status colours. [alarm] is a fill (white text on it); [alarmText] is red text on the page. */
class StatusColors(
    val ok: Color, val okBg: Color, val warn: Color, val warnBg: Color,
    val alarm: Color, val alarmText: Color, val alarmBg: Color,
)

val LightStatus = StatusColors(
    ok = Color(0xFF2E6A49), okBg = Color(0xFFE7EFE9), warn = Color(0xFF7A5A22), warnBg = Color(0xFFF5EEDF),
    alarm = Color(0xFFA8372F), alarmText = Color(0xFFA8372F), alarmBg = Color(0xFFF3E5E3),
)
val DarkStatus = StatusColors(
    ok = Color(0xFF6FCF97), okBg = Color(0xFF1E3527), warn = Color(0xFFF0B95A), warnBg = Color(0xFF3A2E14),
    alarm = Color(0xFFC9372C), alarmText = Color(0xFFF28B82), alarmBg = Color(0xFF3D1A17),
)

/**
 * The one warm colour (M21), picked apart from the theme: tinted caption bands, the Safety hub and the illustrations.
 * Never a status: green, amber and red keep their meaning whichever accent is on. [ink] is text on [bg]; [fill] is
 * for pictures and small shapes, never for text.
 */
class AccentTones(val fill: Color, val bg: Color, val ink: Color)

class Accent(val key: String, val title: Int, val light: AccentTones, val dark: AccentTones)

val ACCENTS = listOf(
    Accent( // the plain default: black and white, no colour at all
        "mono", R.string.accent_mono,
        light = AccentTones(fill = Color(0xFF6E6C68), bg = Color(0xFFEDEBE8), ink = Color(0xFF1A1918)),
        dark = AccentTones(fill = Color(0xFF9A9791), bg = Color(0xFF2C2B29), ink = Color(0xFFEDEBE7)),
    ),
    Accent(
        "indigo", R.string.accent_indigo, // replaced Marigold: gold read like the amber warning
        light = AccentTones(fill = Color(0xFF7F88C2), bg = Color(0xFFECEEF7), ink = Color(0xFF3A4170)),
        dark = AccentTones(fill = Color(0xFF8E9BF0), bg = Color(0xFF262A45), ink = Color(0xFFD3D8FF)),
    ),
    Accent(
        "lotus", R.string.accent_lotus,
        light = AccentTones(fill = Color(0xFFCE8AA8), bg = Color(0xFFF3EAEE), ink = Color(0xFF6B3A52)),
        dark = AccentTones(fill = Color(0xFFC9628F), bg = Color(0xFF3B2330), ink = Color(0xFFF7C6DC)),
    ),
)

val PALETTES = listOf(
    Palette(
        "quiet", R.string.theme_quiet,
        light = Tones(
            Color(0xFFF4F3F1), Color(0xFFFFFFFF), Color(0xFFFAF9F7), Color(0xFFEFEDEA), Color(0xFFE8E6E2), Color(0xFFE1DEDA),
            ink = Color(0xFF1A1918), ink2 = Color(0xFF57544F), line = Color(0xFF8A867F), line2 = Color(0xFFDCD9D4),
            accent = Color(0xFF1A1918), onAccent = Color(0xFFFFFFFF), tonal = Color(0xFFE6E3DE),
        ),
        dark = Tones(
            Color(0xFF161514), Color(0xFF100F0E), Color(0xFF1D1C1A), Color(0xFF222120), Color(0xFF2B2A27), Color(0xFF353330),
            ink = Color(0xFFEDEBE7), ink2 = Color(0xFFADA9A2), line = Color(0xFF7A766F), line2 = Color(0xFF3A3835),
            accent = Color(0xFFEDEBE7), onAccent = Color(0xFF161514), tonal = Color(0xFF2F2D2A),
        ),
    ),
    Palette(
        "ink", R.string.theme_ink,
        light = Tones(
            Color(0xFFF5F1EA), Color(0xFFFFFDF9), Color(0xFFFAF6F0), Color(0xFFEFEAE1), Color(0xFFE8E2D7), Color(0xFFE0D9CD),
            ink = Color(0xFF1D1B18), ink2 = Color(0xFF5C574F), line = Color(0xFF8C857A), line2 = Color(0xFFDDD5C8),
            accent = Color(0xFF2B4C7E), onAccent = Color(0xFFFFFFFF), tonal = Color(0xFFE6DFD2),
        ),
        dark = Tones(
            Color(0xFF181715), Color(0xFF121110), Color(0xFF1F1D1B), Color(0xFF23211E), Color(0xFF2C2A26), Color(0xFF36332F),
            ink = Color(0xFFEEEAE3), ink2 = Color(0xFFB3ADA3), line = Color(0xFF7D776D), line2 = Color(0xFF3A3632),
            accent = Color(0xFF9DB6E3), onAccent = Color(0xFF14223A), tonal = Color(0xFF302D29),
        ),
    ),
    Palette(
        "stone", R.string.theme_stone,
        light = Tones(
            Color(0xFFF3F4F2), Color(0xFFFFFFFF), Color(0xFFF8F9F7), Color(0xFFECEEEB), Color(0xFFE5E8E4), Color(0xFFDDE1DC),
            ink = Color(0xFF16201F), ink2 = Color(0xFF4F5B59), line = Color(0xFF7F8A87), line2 = Color(0xFFD5DAD6),
            accent = Color(0xFF1F5F66), onAccent = Color(0xFFFFFFFF), tonal = Color(0xFFDFE6E3),
        ),
        dark = Tones(
            Color(0xFF141817), Color(0xFF0F1211), Color(0xFF1A1F1E), Color(0xFF1F2423), Color(0xFF272D2C), Color(0xFF313837),
            ink = Color(0xFFE7ECEA), ink2 = Color(0xFFA9B4B1), line = Color(0xFF75807D), line2 = Color(0xFF343B3A),
            accent = Color(0xFF7CC3C9), onAccent = Color(0xFF0D2A2D), tonal = Color(0xFF263130),
        ),
    ),
)

fun Tones.scheme(dark: Boolean, status: StatusColors): ColorScheme {
    val base = if (dark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = accent, onPrimary = onAccent, primaryContainer = tonal, onPrimaryContainer = ink,
        inversePrimary = onAccent,
        secondary = ink2, onSecondary = page, secondaryContainer = tonal, onSecondaryContainer = ink,
        tertiary = accent, onTertiary = onAccent, tertiaryContainer = tonal, onTertiaryContainer = ink,
        background = page, onBackground = ink, surface = page, onSurface = ink,
        surfaceVariant = high, onSurfaceVariant = ink2, surfaceTint = Color.Transparent,
        inverseSurface = ink, inverseOnSurface = page,
        // Mistakes (a wrong PIN, a bad code) are amber: red is kept for SOS and real alarms.
        error = status.warn, onError = if (dark) page else Color.White,
        errorContainer = status.warnBg, onErrorContainer = status.warn,
        outline = line, outlineVariant = line2,
        surfaceBright = if (dark) highest else lowest, surfaceDim = if (dark) lowest else mid,
        surfaceContainerLowest = lowest, surfaceContainerLow = low, surfaceContainer = mid,
        surfaceContainerHigh = high, surfaceContainerHighest = highest,
    )
}

class FontChoice(val key: String, val title: String, val text: Int, val file: String)

val FONTS = listOf(
    FontChoice("figtree", "Figtree", R.string.font_figtree, "fonts/figtree.ttf"),
    FontChoice("nunito", "Nunito", R.string.font_nunito, "fonts/nunito.ttf"),
    FontChoice("atkinson", "Atkinson Hyperlegible", R.string.font_atkinson, "fonts/atkinson.ttf"), // lang-ok: font names stay as they are
)

/**
 * One variable font file (in assets), opened at each weight the app uses. The phone's own "bold font" setting still
 * adds to these weights, as it should.
 */
fun family(assets: AssetManager, file: String) = FontFamily(
    listOf(400, 500, 600, 700, 800).map { w ->
        Font(file, assets, FontWeight(w), FontStyle.Normal, FontVariation.Settings(FontWeight(w), FontStyle.Normal))
    },
)

private fun typography(f: FontFamily): Typography {
    val t = Typography()
    fun TextStyle.set(weight: Int, track: Double) = copy(fontFamily = f, fontWeight = FontWeight(weight), letterSpacing = track.em)
    return Typography(
        displayLarge = t.displayLarge.set(700, -0.02), displayMedium = t.displayMedium.set(700, -0.02), displaySmall = t.displaySmall.set(700, -0.015),
        // Titles are heavier and friendlier (M21); body text stays calm.
        headlineLarge = t.headlineLarge.set(800, -0.015), headlineMedium = t.headlineMedium.set(800, -0.01), headlineSmall = t.headlineSmall.set(700, -0.005),
        titleLarge = t.titleLarge.set(600, 0.0), titleMedium = t.titleMedium.set(600, 0.0), titleSmall = t.titleSmall.set(600, 0.005),
        bodyLarge = t.bodyLarge.set(400, 0.0), bodyMedium = t.bodyMedium.set(400, 0.005), bodySmall = t.bodySmall.set(400, 0.01),
        labelLarge = t.labelLarge.set(600, 0.005), labelMedium = t.labelMedium.set(600, 0.01), labelSmall = t.labelSmall.set(600, 0.02),
    )
}

/** The user's picks (Settings > Appearance): theme, light/dark/system, font, accent. */
class Look(val palette: Palette, val mode: String, val font: FontChoice, val accent: Accent = ACCENTS[0]) {
    companion object {
        val KEYS = setOf("theme", "mode", "font", "accent")
        val MODES = listOf("system" to R.string.mode_system, "light" to R.string.mode_light, "dark" to R.string.mode_dark)
        /** A null key is prefs.clear() (Reset): the picks went back to the defaults too. */
        fun changes(key: String?) = key == null || key in KEYS
        fun load(p: SharedPreferences) = Look(
            PALETTES.firstOrNull { it.key == p.getString("theme", null) } ?: PALETTES[0],
            p.getString("mode", null)?.takeIf { m -> MODES.any { it.first == m } } ?: "system",
            FONTS.firstOrNull { it.key == p.getString("font", null) } ?: FONTS[0],
            ACCENTS.firstOrNull { it.key == p.getString("accent", null)?.let { k -> if (k == "marigold") "indigo" else k } } ?: ACCENTS[0],
        )
    }
}

val LocalStatus = staticCompositionLocalOf { LightStatus }
val LocalDark = staticCompositionLocalOf { false }
val LocalAccent = staticCompositionLocalOf { ACCENTS[0].light }

// Read like constants at the call sites, but follow light/dark.
val StatusOk: Color @Composable get() = LocalStatus.current.ok
val StatusWarn: Color @Composable get() = LocalStatus.current.warn
val StatusAlarm: Color @Composable get() = LocalStatus.current.alarm

@Composable
fun SafeCircleTheme(content: @Composable () -> Unit) {
    val prefs = LocalContext.current.prefs()
    var look by remember { mutableStateOf(Look.load(prefs)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, key -> if (Look.changes(key)) look = Look.load(p) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val dark = when (look.mode) {
        "light" -> false
        "dark" -> true
        else -> isSystemInDarkTheme()
    }
    val status = if (dark) DarkStatus else LightStatus
    val tones = if (dark) look.palette.dark else look.palette.light
    val assets = LocalContext.current.assets
    val type = remember(look.font) { typography(family(assets, look.font.file)) }

    // Status and navigation bar icons follow the app's mode, which can differ from the phone's.
    val view = LocalView.current
    SideEffect { view.importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS } // no password manager prompts in this app (PINs, names)
    if (!view.isInEditMode) SideEffect {
        (view.context as? Activity)?.window?.let { w ->
            WindowCompat.getInsetsController(w, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
    }
    val accent = if (dark) look.accent.dark else look.accent.light
    CompositionLocalProvider(LocalStatus provides status, LocalDark provides dark, LocalAccent provides accent) {
        MaterialTheme(
            colorScheme = tones.scheme(dark, status),
            typography = type,
            shapes = Shapes(
                extraSmall = RoundedCornerShape(8.dp),
                small = RoundedCornerShape(12.dp),
                medium = RoundedCornerShape(16.dp),
                large = RoundedCornerShape(24.dp),
                extraLarge = RoundedCornerShape(32.dp),
            ),
            content = content,
        )
    }
}
