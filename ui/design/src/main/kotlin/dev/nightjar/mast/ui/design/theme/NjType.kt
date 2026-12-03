package dev.nightjar.mast.ui.design.theme

import androidx.compose.material3.Typography
import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.nightjar.mast.ui.design.R

/**
 * The NightJar Mast type styles, from the frozen design language: Roboto (the Android system face) at
 * weights 400 and 500 only, sentence case, no uppercase label style.
 *
 * Every style turns on tabular numerals (`tnum`), so numbers in rows, tiles and charts line up.
 * UI text uses [NjFonts.ui]. Identifiers, console lines, hex and raw event rows use [mono] in
 * [NjFonts.mono]. No label is smaller than 13 sp, except [chartAxis].
 */
@Immutable
class NjType internal constructor(
    /** Screen headline. 28/34, regular. M3 headlineMedium. */
    val headline: TextStyle,
    /** Top app bar title. 22/28, regular. M3 titleLarge. */
    val topTitle: TextStyle,
    /** Header card title. 22/28, medium. */
    val heroTitle: TextStyle,
    /** Brand name in the top bar. 22/28, regular. */
    val brand: TextStyle,
    /** Card title and SIM name. 15/20, medium. M3 titleMedium. */
    val cardTitle: TextStyle,
    /** List row title. 15/20, medium. M3 titleSmall. */
    val rowTitle: TextStyle,
    /** Button label. 14/20, medium. M3 labelLarge. */
    val button: TextStyle,
    /** Body text. 14/20, regular. M3 bodyLarge. */
    val body: TextStyle,
    /** Sub-line under a title. 13/18, regular. M3 bodyMedium. */
    val sub: TextStyle,
    /** Section label. 14/20, medium, sentence case. */
    val section: TextStyle,
    /** Aside next to a section label, or a link in its place. 13/18, regular. */
    val sectionAside: TextStyle,
    /** List row supporting text. 13/18, regular. M3 bodySmall. */
    val rowSub: TextStyle,
    /** Chip and segment label. 14/20, medium. M3 labelMedium. */
    val chip: TextStyle,
    /** Chip and segment label when selected. 14/20, medium: the kit changes the fill, not the weight. */
    val chipSelected: TextStyle,
    /**
     * Label above a headline. The design language has no uppercase eyebrow, so this is the sentence
     * case section label (14/20, medium). It stays so that existing callers keep compiling until the
     * kit components move to [section].
     */
    val eyebrow: TextStyle,
    /** Tag label. 13/18, medium. M3 labelSmall. */
    val tag: TextStyle,
    /** Navigation bar label. 13/16, medium. */
    val navLabel: TextStyle,
    /** Navigation bar label of the active destination. 13/16, medium. */
    val navLabelActive: TextStyle,
    /** Network type chip label (5G, 4G, 3G, 2G). 13/16, medium. */
    val netType: TextStyle,
    /** Chart axis text. 11/14, regular. Few ticks (00, 12, 24). */
    val chartAxis: TextStyle,
    /** Identifiers, console lines, hex and raw event rows. 13/18, regular, Roboto Mono. */
    val mono: TextStyle,
    /** Large number in a tile or header. 34/38, regular, tabular. M3 displaySmall. */
    val bigNumber: TextStyle,
    /** Value in a SIM row, such as the dBm reading. 28/32, regular, tabular. */
    val simValue: TextStyle,
)

/**
 * The font families of the theme.
 *
 * The UI face is the Android system sans-serif face (Roboto), so nothing ships for it. Roboto Mono
 * ships inside the APK as a variable font, never as a download, and holds only logs, hex, YAML and raw
 * event rows. Each weight sets the `wght` axis explicitly. The licence text is in
 * `res/raw/font_licenses.txt`.
 */
object NjFonts {
    /** UI text family: the system sans-serif face. */
    val ui: FontFamily = FontFamily.SansSerif

    /** Monospace family for logs, hex, YAML and raw event rows. */
    val mono: FontFamily = FontFamily(
        variableFont(R.font.roboto_mono_variable, FontWeight.Normal),
        variableFont(R.font.roboto_mono_variable, FontWeight.Medium),
    )
}

/** One weight of a variable font resource, with the `wght` axis set to that weight. */
private fun variableFont(resId: Int, weight: FontWeight): Font = Font(
    resId = resId,
    weight = weight,
    variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)),
)

/** OpenType feature string that selects tabular (fixed-width) numerals. */
internal const val TABULAR_NUMERALS: String = "tnum"

private fun njStyle(
    size: Int,
    lineHeight: Int,
    weight: FontWeight,
    letterSpacing: TextUnit = 0.em,
    family: FontFamily = NjFonts.ui,
): TextStyle = TextStyle(
    fontFamily = family,
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = lineHeight.sp,
    letterSpacing = letterSpacing,
    fontFeatureSettings = TABULAR_NUMERALS,
    // The first strong letter of the text sets its direction, not the layout. English text with a
    // leading number or a final full stop keeps its order in a right-to-left layout.
    textDirection = TextDirection.Content,
)

/** The type styles. The light and dark themes share them. */
internal val njType: NjType = NjType(
    headline = njStyle(size = 28, lineHeight = 34, weight = FontWeight.Normal),
    topTitle = njStyle(size = 22, lineHeight = 28, weight = FontWeight.Normal),
    heroTitle = njStyle(size = 22, lineHeight = 28, weight = FontWeight.Medium),
    brand = njStyle(size = 22, lineHeight = 28, weight = FontWeight.Normal),
    cardTitle = njStyle(size = 15, lineHeight = 20, weight = FontWeight.Medium),
    rowTitle = njStyle(size = 15, lineHeight = 20, weight = FontWeight.Medium),
    button = njStyle(size = 14, lineHeight = 20, weight = FontWeight.Medium),
    body = njStyle(size = 14, lineHeight = 20, weight = FontWeight.Normal),
    sub = njStyle(size = 13, lineHeight = 18, weight = FontWeight.Normal),
    section = njStyle(size = 14, lineHeight = 20, weight = FontWeight.Medium),
    sectionAside = njStyle(size = 13, lineHeight = 18, weight = FontWeight.Normal),
    rowSub = njStyle(size = 13, lineHeight = 18, weight = FontWeight.Normal),
    chip = njStyle(size = 14, lineHeight = 20, weight = FontWeight.Medium),
    chipSelected = njStyle(size = 14, lineHeight = 20, weight = FontWeight.Medium),
    eyebrow = njStyle(size = 14, lineHeight = 20, weight = FontWeight.Medium),
    tag = njStyle(size = 13, lineHeight = 18, weight = FontWeight.Medium),
    navLabel = njStyle(size = 13, lineHeight = 16, weight = FontWeight.Medium),
    navLabelActive = njStyle(size = 13, lineHeight = 16, weight = FontWeight.Medium),
    netType = njStyle(size = 13, lineHeight = 16, weight = FontWeight.Medium),
    chartAxis = njStyle(size = 11, lineHeight = 14, weight = FontWeight.Normal),
    mono = njStyle(size = 13, lineHeight = 18, weight = FontWeight.Normal, family = NjFonts.mono),
    bigNumber = njStyle(size = 34, lineHeight = 38, weight = FontWeight.Normal),
    simValue = njStyle(size = 28, lineHeight = 32, weight = FontWeight.Normal),
)

/**
 * Maps the styles onto a Material 3 [Typography], so M3 primitives use the design language type.
 *
 * Roles the kit does not name keep their M3 size and get the UI family and tabular numerals.
 * Each emphasized role is its base role at weight 500 ([emphasized]), because the design language
 * uses only weights 400 and 500.
 */
internal fun NjType.toTypography(): Typography {
    val base = Typography()
    fun TextStyle.inKit(): TextStyle = copy(
        fontFamily = NjFonts.ui,
        fontFeatureSettings = TABULAR_NUMERALS,
        textDirection = TextDirection.Content,
    )
    val displayLarge = base.displayLarge.inKit()
    val displayMedium = base.displayMedium.inKit()
    val headlineLarge = base.headlineLarge.inKit()
    val headlineSmall = base.headlineSmall.inKit()
    return Typography(
        displayLarge = displayLarge,
        displayMedium = displayMedium,
        displaySmall = bigNumber,
        headlineLarge = headlineLarge,
        headlineMedium = headline,
        headlineSmall = headlineSmall,
        titleLarge = topTitle,
        titleMedium = cardTitle,
        titleSmall = rowTitle,
        bodyLarge = body,
        bodyMedium = sub,
        bodySmall = rowSub,
        labelLarge = button,
        labelMedium = chip,
        labelSmall = tag,
        displayLargeEmphasized = displayLarge.emphasized(),
        displayMediumEmphasized = displayMedium.emphasized(),
        displaySmallEmphasized = bigNumber.emphasized(),
        headlineLargeEmphasized = headlineLarge.emphasized(),
        headlineMediumEmphasized = headline.emphasized(),
        headlineSmallEmphasized = headlineSmall.emphasized(),
        titleLargeEmphasized = topTitle.emphasized(),
        titleMediumEmphasized = cardTitle.emphasized(),
        titleSmallEmphasized = rowTitle.emphasized(),
        bodyLargeEmphasized = body.emphasized(),
        bodyMediumEmphasized = sub.emphasized(),
        bodySmallEmphasized = rowSub.emphasized(),
        labelLargeEmphasized = button.emphasized(),
        labelMediumEmphasized = chip.emphasized(),
        labelSmallEmphasized = tag.emphasized(),
    )
}

/**
 * The same style one weight step heavier, inside the two weights of the design language: regular
 * becomes medium, and medium stays medium.
 */
internal fun TextStyle.emphasized(): TextStyle {
    val current = fontWeight ?: FontWeight.Normal
    val heavier = if (current < FontWeight.Medium) FontWeight.Medium else current
    return copy(fontWeight = heavier)
}
