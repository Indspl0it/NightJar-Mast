package dev.nightjar.mast.ui.design.theme

import androidx.compose.ui.graphics.Color
import dev.nightjar.mast.ui.design.glyph.VerdictKind

/**
 * The palette for [dark], outside a composition.
 *
 * For surfaces that the system draws, such as the home screen widget, which need the light and
 * the dark colour of a token at once. Screens read [NjMastTheme.colors] instead.
 *
 * @since apiLevel 1
 */
fun njColors(dark: Boolean): NjColors = njColorsFor(dark)

/**
 * The main fill colour of the verdict glyph of [kind], the same colour that [dev.nightjar.mast.ui.design.glyph.VerdictGlyph]
 * draws. Ok, Warn and Bad are severity hues: a surface uses at most one of them (one severity
 * mark, colour budget). Info, Fail and None are neutral.
 *
 * @since apiLevel 1
 */
fun NjColors.verdictShapeColor(kind: VerdictKind): Color = when (kind) {
    VerdictKind.Ok -> verdictOk
    VerdictKind.Warn -> verdictWarn
    VerdictKind.Bad -> verdictBad
    VerdictKind.Info -> text2
    VerdictKind.Fail -> text3
    VerdictKind.None -> controlOff
}

/**
 * The stripe and hatch colour of "not monitored" and "not encrypted" marks in charts: `text4`.
 * A hatch carries no severity, so it never uses a verdict hue.
 *
 * @since apiLevel 1
 */
val NjColors.hatch: Color
    get() = text4
