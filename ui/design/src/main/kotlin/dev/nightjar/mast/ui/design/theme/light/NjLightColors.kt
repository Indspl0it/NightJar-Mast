package dev.nightjar.mast.ui.design.theme.light

import androidx.compose.ui.graphics.Color
import dev.nightjar.mast.ui.design.theme.MapStyle
import dev.nightjar.mast.ui.design.theme.NjColors

/** Alpha of the sheet scrim in the light palette. */
private const val LIGHT_SCRIM_ALPHA = 0.40f

/** Alpha of the line token, the main text colour at 10%. */
private const val LIGHT_LINE_ALPHA = 0.10f

/**
 * The light palette. It uses the same token names as the dark palette, so no screen branches on the theme.
 *
 * The design language freezes only the dark values. The light set is derived from the same seed with
 * the Material 3 tonal method: the neutral and primary tones of the blue seed at their light steps
 * (surface `F9F9FF`, primary `415F91`, primary container `D6E3FF`). The surface tones step darker
 * from `bg` to `surface4`, the way the dark tones step lighter. The severity and network hues keep the
 * dark hues at a darker tone. Each text and glyph token passes the contrast check of the design
 * module. `text3` reaches 4.5:1 on `surface3` and `surface4` as well, where tags and flagged tiles sit.
 * The ramp keeps its distance from the severity hues.
 */
internal val njLightColors: NjColors = NjColors(
    bg = Color(0xFFF9F9FF),
    surface1 = Color(0xFFF3F3F9),
    surface2 = Color(0xFFECEDF4),
    surface3 = Color(0xFFE2E4EC),
    surface4 = Color(0xFFD8DBE4),
    line = Color(0xFF191C21).copy(alpha = LIGHT_LINE_ALPHA),
    outline = Color(0xFF757A86),
    text1 = Color(0xFF191C21),
    text2 = Color(0xFF44474E),
    text3 = Color(0xFF585D69),
    text4 = Color(0xFF757A86),
    primary = Color(0xFF415F91),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD6E3FF),
    okContainer = Color(0xFFD4E0D8),
    net5G = Color(0xFF6A4FD6),
    net4G = Color(0xFF2B6ED4),
    net3G = Color(0xFF00796B),
    net2G = Color(0xFF5E6A7D),
    netNone = Color(0xFFE2E4EC),
    navBg = Color(0xFFF3F3F9),
    navBorder = Color(0xFFF3F3F9),
    controlOff = Color(0xFF757A86),
    chartNeutral = Color(0xFF757A86),
    badgeNewText = Color(0xFFFFFFFF),
    scrim = Color(0xFF000000).copy(alpha = LIGHT_SCRIM_ALPHA),
    verdictOk = Color(0xFF2F7A2B),
    verdictWarn = Color(0xFF7C5400),
    verdictBad = Color(0xFFB53A22),
    chartMark = Color(0xFFB53A22),
    isDark = false,
)

/** The light Map palette. Neutral slate tones only. No severity hue appears on the base layer. */
internal val njLightMapStyle: MapStyle = MapStyle(
    land = Color(0xFFF3F3F9),
    park = Color(0xFFE2E4EC),
    water = Color(0xFFD9E3F0),
    minorRoad = Color(0xFFFFFFFF),
    road = Color(0xFFE9EAF1),
    majorRoad = Color(0xFFD8DBE4),
    highway = Color(0xFFC4C9D6),
    label = Color(0xFF585D69),
    labelStrong = Color(0xFF3A3F4A),
    waterLabel = Color(0xFF38588F),
    builtArea = Color(0xFFECEDF4),
    locationWedgeEdge = Color(0xFF9DB8EE),
    locationWedgeFill = Color(0xFFD6E3FF),
)
