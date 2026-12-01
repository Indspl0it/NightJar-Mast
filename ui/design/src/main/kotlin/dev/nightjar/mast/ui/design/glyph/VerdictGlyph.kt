package dev.nightjar.mast.ui.design.glyph

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.budget.RecordSeverityUse
import dev.nightjar.mast.ui.design.budget.severityHue
import dev.nightjar.mast.ui.design.theme.NjColors
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** The outcome a [VerdictGlyph] shows. Each kind has its own shape, so colour never carries meaning alone. */
enum class VerdictKind {
    /** Secure: a circle with a tick. */
    Ok,

    /** Suspicious: a rounded triangle with a bar and a dot. */
    Warn,

    /** Threat: a 12 point burst with a bar and a dot. */
    Bad,

    /** Information: a ring. */
    Info,

    /** The check failed: a cross in an outlined circle. Neutral colours only. */
    Fail,

    /** No result: a small dot. */
    None,
}

/** Edge of the glyph viewBox. */
private const val VIEW_BOX = 24f

/** Mark stroke width of the ok, warn and bad glyphs. */
private const val MARK_STROKE = 2.4f

/** Cross stroke width of the fail glyph. */
private const val CROSS_STROKE = 2f

private const val TICK_PATH = "M7.5 12.3l3 3 6-6.3"
private const val WARN_PATH =
    "M12 2.6c.6 0 1.1.3 1.4.8l8.7 15.3c.6 1.1-.2 2.4-1.4 2.4H3.3c-1.2 0-2-1.3-1.4-2.4L10.6 3.4c.3-.5.8-.8 1.4-.8z"

/**
 * Draws a verdict shape on the 24 unit design viewBox, scaled to [size].
 *
 * The glyph has a spoken description. It is never the only carrier of meaning: put the verdict text
 * beside it. Use one of the sizes in the theme size list: 14, 16, 18, 22, 24, 28, 32, 40 or 64 dp.
 *
 * Colours: ok, warn and bad use the severity hues of the theme. Inner marks use `bg`. Info uses `text2`.
 * Fail and none use neutral tokens. A screen shows at most one severity glyph at full strength.
 *
 * @param kind the outcome to draw.
 * @param size edge length of the square.
 * @param modifier modifier for the glyph. The spoken description is set here.
 */
@Composable
fun VerdictGlyph(kind: VerdictKind, size: Dp = 24.dp, modifier: Modifier = Modifier) {
    val colors = NjMastTheme.colors
    val description = stringResource(kind.descriptionRes())
    RecordSeverityUse(kind.severityHue())
    val warnPath = remember { PathParser().parsePathString(WARN_PATH).toPath() }
    val burstPath = remember {
        pathOf(GlyphGeometry.burst(12f, 12f, GlyphGeometry.GLYPH_BURST_OUTER, GlyphGeometry.GLYPH_BURST_INNER))
    }
    val tickPath = remember { PathParser().parsePathString(TICK_PATH).toPath() }
    Canvas(
        modifier = modifier
            .size(size)
            .semantics {
                role = Role.Image
                contentDescription = description
            },
    ) {
        scale(scale = this.size.width / VIEW_BOX, pivot = Offset.Zero) {
            drawGlyph(kind, colors, warnPath, burstPath, tickPath)
        }
    }
}

/** Resource of the spoken description of this kind. */
internal fun VerdictKind.descriptionRes(): Int = when (this) {
    VerdictKind.Ok -> R.string.glyph_ok
    VerdictKind.Warn -> R.string.glyph_warn
    VerdictKind.Bad -> R.string.glyph_bad
    VerdictKind.Info -> R.string.glyph_info
    VerdictKind.Fail -> R.string.glyph_fail
    VerdictKind.None -> R.string.glyph_none
}

private fun DrawScope.drawGlyph(
    kind: VerdictKind,
    c: NjColors,
    warnPath: Path,
    burstPath: Path,
    tickPath: Path,
) {
    val mark = Stroke(width = MARK_STROKE, cap = StrokeCap.Round, join = StrokeJoin.Round)
    when (kind) {
        VerdictKind.Ok -> {
            drawCircle(c.verdictOk, radius = 10f, center = Offset(12f, 12f))
            drawPath(tickPath, c.bg, style = mark)
        }
        VerdictKind.Warn -> {
            drawPath(warnPath, c.verdictWarn)
            drawBarAndDot(c.bg, barTop = 9f, barBottom = 13.6f, dotY = 17.2f)
        }
        VerdictKind.Bad -> {
            drawPath(burstPath, c.verdictBad)
            drawPath(burstPath, c.verdictBad, style = Stroke(width = 1.2f, join = StrokeJoin.Round))
            drawBarAndDot(c.bg, barTop = 7.2f, barBottom = 12.6f, dotY = 16.3f)
        }
        VerdictKind.Info -> {
            drawCircle(c.text2, radius = 8.6f, center = Offset(12f, 12f), style = Stroke(width = 2.6f))
        }
        VerdictKind.Fail -> {
            drawCircle(c.surface3, radius = 9.6f, center = Offset(12f, 12f))
            drawCircle(c.text3, radius = 9.6f, center = Offset(12f, 12f), style = Stroke(width = 1.4f))
            drawLine(c.text1, Offset(8.8f, 8.8f), Offset(15.2f, 15.2f), CROSS_STROKE, StrokeCap.Round)
            drawLine(c.text1, Offset(15.2f, 8.8f), Offset(8.8f, 15.2f), CROSS_STROKE, StrokeCap.Round)
        }
        VerdictKind.None -> {
            drawCircle(c.controlOff, radius = 5f, center = Offset(12f, 12f))
        }
    }
}

private fun DrawScope.drawBarAndDot(
    color: Color,
    barTop: Float,
    barBottom: Float,
    dotY: Float,
) {
    drawLine(color, Offset(12f, barTop), Offset(12f, barBottom), MARK_STROKE, StrokeCap.Round)
    drawCircle(color, radius = 1.4f, center = Offset(12f, dotY))
}

/** Builds a closed polygon path from x, y pairs. */
internal fun pathOf(points: FloatArray): Path = Path().also { fillPath(it, points) }

/** Clears [path] and fills it with a closed polygon of x, y pairs. Allocates nothing. */
internal fun fillPath(path: Path, points: FloatArray) {
    path.rewind()
    var i = 0
    while (i + 1 < points.size) {
        if (i == 0) path.moveTo(points[i], points[i + 1]) else path.lineTo(points[i], points[i + 1])
        i += 2
    }
    path.close()
}
