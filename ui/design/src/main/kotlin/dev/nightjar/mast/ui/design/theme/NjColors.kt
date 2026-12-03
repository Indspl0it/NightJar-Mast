package dev.nightjar.mast.ui.design.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/**
 * The NightJar Mast colour tokens. Every colour on a screen comes from one of these names.
 * The dark values are the frozen design language: Material 3 dark, filled tonal surfaces, no outlines.
 *
 * Rules the token set itself enforces:
 * - The severity hues (`verdictOk`, `verdictWarn`, `verdictBad`) and the chart incident mark
 *   (`chartMark`) are `internal`. Feature modules reach them only through the verdict components and
 *   the chart mark of this module.
 * - No amber or red container fill is a token, so no screen can paint an amber or red fill, tag,
 *   button, border or badge. The header badge tints the verdict hue by [BADGE_TINT_ALPHA] inside the
 *   verdict components.
 * - The network-type ramp (`net5G` … `net2G`) never reuses a severity hue. 2G is slate.
 * - Protective actions use `primary`. There is no "destructive" red action colour.
 *
 * The dark and light palettes use the same names, so a screen never branches on the theme.
 *
 * @since apiLevel 1
 */
@Immutable
class NjColors internal constructor(
    /** Screen background. M3 background and surface. Design token `bg`. */
    val bg: Color,
    /** Cards, rows and the navigation bar. M3 surfaceContainerLow. Design token `s1`. */
    val surface1: Color,
    /** Header card, segments, fields and cards inside sheets. M3 surfaceContainerHigh. Design token `s2`. */
    val surface2: Color,
    /** Flagged tile, tonal secondary button and tags. M3 surfaceContainerHighest. Design token `s3`. */
    val surface3: Color,
    /** Rare top level, for example the road casing of the Map. M3 surfaceBright. Design token `s4`. */
    val surface4: Color,
    /**
     * Chart grid lines and faint dividers: the main text colour at 10% alpha. Components draw no
     * outline with it. M3 outlineVariant.
     */
    val line: Color,
    /**
     * Kept for M3 roles only. No component draws a border with it (design language: no outlines).
     * M3 outline.
     */
    val outline: Color,
    /** Main text. M3 onSurface. Design token `t1`. */
    val text1: Color,
    /** Secondary text and the Info glyph. M3 onSurfaceVariant. Design token `t2`. */
    val text2: Color,
    /** Sub-lines, asides, chevrons and faint text. Design token `t3`. */
    val text3: Color,
    /** Chart axis ticks, hatch for "not monitored" and the sheet handle. Design token `t4`. */
    val text4: Color,
    /** Primary accent: links, primary button, selected state text. M3 primary. Design token `acc`. */
    val primary: Color,
    /** Text and icons on `primary`. M3 onPrimary. Design token `acc-ink`. */
    val onPrimary: Color,
    /**
     * Navigation pill, selected chip or segment, tonal button. M3 primaryContainer and
     * secondaryContainer. Design token `acc-cont`. Text on it is `primary`.
     */
    val primaryContainer: Color,
    /** Background of an "all clear" outcome glyph only: the ok hue at 16% over the card. */
    val okContainer: Color,
    /** Network-type ramp: 5G. */
    val net5G: Color,
    /** Network-type ramp: 4G. */
    val net4G: Color,
    /** Network-type ramp: 3G. */
    val net3G: Color,
    /** Network-type ramp: 2G (slate, never a severity hue). */
    val net2G: Color,
    /** Network type "no service" in charts: the same tone as `surface3`. */
    val netNone: Color,
    /** Navigation bar container. M3 surfaceContainer. The same tone as `surface1`. */
    val navBg: Color,
    /** Navigation bar top edge. The kit draws none, so this is the navigation bar tone. */
    val navBorder: Color,
    /** Switch thumb and border when off, and the empty meter segment. */
    val controlOff: Color,
    /** Chart bars inside the usual band. */
    val chartNeutral: Color,
    /** Text on the `net2G` NEW badge. */
    val badgeNewText: Color,
    /** Sheet scrim, alpha included. M3 scrim. */
    val scrim: Color,
    /** Verdict colour for an all-clear result. Verdict components and chart mark only. */
    internal val verdictOk: Color,
    /** Verdict colour for a warning result. Verdict components and chart mark only. */
    internal val verdictWarn: Color,
    /** Verdict colour for an attack result. Verdict components and chart mark only. */
    internal val verdictBad: Color,
    /** Incident marks in charts (design token `mark`). One mark per screen. Chart mark hook only. */
    internal val chartMark: Color,
    /** True for the dark palette. */
    val isDark: Boolean,
)

/** Alpha of a network chip fill: the network colour at 16%, with the network colour as text. */
const val NET_CHIP_ALPHA: Float = 0.16f

/** Alpha of the header badge fill: the verdict hue at 16%, with the verdict hue as glyph. */
const val BADGE_TINT_ALPHA: Float = 0.16f

/** Alpha of the sheet scrim in the design language (`rgba(0,0,0,.55)`). */
private const val SCRIM_ALPHA = 0.55f

/** Alpha of the line token, the main text colour at 10%. */
private const val LINE_ALPHA = 0.10f

/** The dark palette: the frozen design language values. This is the default theme. */
internal val njDarkColors: NjColors = NjColors(
    bg = Color(0xFF111318),
    surface1 = Color(0xFF191C21),
    surface2 = Color(0xFF1E2228),
    surface3 = Color(0xFF272B32),
    surface4 = Color(0xFF31363E),
    line = Color(0xFFE2E6EE).copy(alpha = LINE_ALPHA),
    outline = Color(0xFF59606B),
    text1 = Color(0xFFE2E6EE),
    text2 = Color(0xFFAEB4BF),
    text3 = Color(0xFF808794),
    text4 = Color(0xFF59606B),
    primary = Color(0xFFA6C8FF),
    onPrimary = Color(0xFF0B2A50),
    primaryContainer = Color(0xFF23395A),
    okContainer = Color(0xFF293A35),
    net5G = Color(0xFFB39DFF),
    net4G = Color(0xFF6FA8FF),
    net3G = Color(0xFF4FD1BE),
    net2G = Color(0xFF8792A3),
    netNone = Color(0xFF272B32),
    navBg = Color(0xFF191C21),
    navBorder = Color(0xFF191C21),
    controlOff = Color(0xFF808794),
    chartNeutral = Color(0xFF808794),
    badgeNewText = Color(0xFF111318),
    scrim = Color(0xFF000000).copy(alpha = SCRIM_ALPHA),
    verdictOk = Color(0xFF7FD69B),
    verdictWarn = Color(0xFFF2C46B),
    verdictBad = Color(0xFFFF8A72),
    chartMark = Color(0xFFFF8A72),
    isDark = true,
)

/**
 * Maps the tokens onto a Material 3 [ColorScheme], so M3 primitives render in the design language colours.
 *
 * M3 error roles map to neutral tokens on purpose. M3 paints error states as text, borders and fills,
 * and the colour budget forbids red there. Severity is shown only by the verdict components.
 */
internal fun NjColors.toColorScheme(): ColorScheme {
    // Start from the M3 scheme of the same brightness, then set every role from the tokens.
    val base = if (isDark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = primary,
        inversePrimary = primaryContainer,
        secondary = primary,
        onSecondary = onPrimary,
        secondaryContainer = primaryContainer,
        onSecondaryContainer = primary,
        tertiary = text2,
        onTertiary = bg,
        tertiaryContainer = surface3,
        onTertiaryContainer = text1,
        background = bg,
        onBackground = text1,
        surface = bg,
        onSurface = text1,
        surfaceVariant = surface3,
        onSurfaceVariant = text2,
        surfaceTint = bg,
        inverseSurface = text1,
        inverseOnSurface = bg,
        error = text1,
        onError = bg,
        errorContainer = surface3,
        onErrorContainer = text1,
        outline = outline,
        outlineVariant = line,
        scrim = scrim,
        surfaceBright = if (isDark) surface4 else bg,
        surfaceDim = if (isDark) bg else surface3,
        surfaceContainerLowest = bg,
        surfaceContainerLow = surface1,
        surfaceContainer = navBg,
        surfaceContainerHigh = surface2,
        surfaceContainerHighest = surface3,
        // Fixed roles keep the same value in both themes. Without these lines they stay at the M3
        // baseline purple and pink.
        primaryFixed = primary,
        primaryFixedDim = primaryContainer,
        onPrimaryFixed = onPrimary,
        onPrimaryFixedVariant = text1,
        secondaryFixed = primary,
        secondaryFixedDim = primaryContainer,
        onSecondaryFixed = onPrimary,
        onSecondaryFixedVariant = text1,
        tertiaryFixed = text2,
        tertiaryFixedDim = surface3,
        onTertiaryFixed = bg,
        onTertiaryFixedVariant = text1,
    )
}
