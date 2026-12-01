package dev.nightjar.mast.ui.design.chart.core

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import dev.nightjar.mast.ui.design.budget.RecordChartMark
import dev.nightjar.mast.ui.design.budget.severityHue
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** Radius in dp of a filled incident dot (threat). */
const val INCIDENT_DOT_RADIUS_DP: Float = 4.5f

/** Outer radius in dp of an incident ring (suspicious). */
const val INCIDENT_RING_RADIUS_DP: Float = 4f

/** Stroke width in dp of an incident ring. */
const val INCIDENT_RING_STROKE_DP: Float = 1.8f

/** Stroke width in dp of the backdrop halo around an incident mark. */
const val INCIDENT_HALO_DP: Float = 1.5f

/** Width in dp of a NightJar change tick. */
const val CHANGE_TICK_WIDTH_DP: Float = 2.2f

/**
 * Colours of the incident marks of one chart instance. A chart has at most one set; the marks inside
 * it may repeat (for example, every incident of a timeline). Both levels use the one `chartMark`
 * token: a filled dot is a threat, a ring is suspicious.
 */
@Immutable
class IncidentMarkColors internal constructor(
    /** The colour of every mark of this chart. */
    val mark: Color,
    /** The colour behind a mark, so a mark that sits on a bar keeps a clean edge. */
    val halo: Color,
    /** How many marks the chart carries. */
    val count: Int,
)

/**
 * Resolves the mark colour for one chart instance and records its [levels] for the colour budget as
 * one chart that carries marks. A null level means "no incident" and is not counted.
 */
@Composable
fun rememberIncidentMarkColors(levels: List<ChartMarkLevel?>): IncidentMarkColors {
    val colors = NjMastTheme.colors
    val count = levels.count { it != null }
    val top = levels.filterNotNull().maxByOrNull { it.ordinal }
    RecordChartMark(top?.severityHue(), count)
    return remember(colors, count) { IncidentMarkColors(colors.chartMark, colors.surface1, count) }
}

/** Same as [rememberIncidentMarkColors], with a [halo] chosen by the chart for its own backdrop. */
@Composable
fun rememberIncidentMarkColors(levels: List<ChartMarkLevel?>, halo: Color): IncidentMarkColors {
    val base = rememberIncidentMarkColors(levels)
    return remember(base, halo) { IncidentMarkColors(base.mark, halo, base.count) }
}

/** Radius in px of the mark at [level], for hit and clearance maths. */
fun incidentMarkRadius(level: ChartMarkLevel, density: Float): Float = when (level) {
    ChartMarkLevel.Bad -> INCIDENT_DOT_RADIUS_DP * density
    ChartMarkLevel.Warn -> INCIDENT_RING_RADIUS_DP * density
}

/** Size of an incident mark, in dp. The defaults are the day rows and the calendar. */
class IncidentMarkSize(
    /** Radius of the filled dot. */
    val dotRadiusDp: Float = INCIDENT_DOT_RADIUS_DP,
    /** Radius of the centre line of the ring stroke. */
    val ringRadiusDp: Float = 3.8f,
    /** Stroke width of the ring. */
    val ringStrokeDp: Float = INCIDENT_RING_STROKE_DP,
    /** Width of the backdrop stroke around the mark. */
    val haloDp: Float = INCIDENT_HALO_DP,
) {
    companion object {
        /** The large mark of the ladders: dot radius 6 with a 2.5 dp backdrop stroke. */
        val Ladder = IncidentMarkSize(dotRadiusDp = 6f, ringRadiusDp = 5f, ringStrokeDp = 2.5f, haloDp = 2.5f)
    }
}

/**
 * Draws one incident mark: a filled dot for [ChartMarkLevel.Bad] (threat) and a ring for
 * [ChartMarkLevel.Warn] (suspicious). The backdrop stroke draws first, so the mark keeps its edge on
 * a bar. The ring has a backdrop fill, so a line behind it does not show through.
 */
fun DrawScope.drawIncidentMark(
    centre: Offset,
    level: ChartMarkLevel,
    colors: IncidentMarkColors,
    size: IncidentMarkSize = IncidentMarkSize(),
) {
    val halo = size.haloDp * density
    when (level) {
        ChartMarkLevel.Bad -> {
            val r = size.dotRadiusDp * density
            drawCircle(colors.halo, radius = r + halo, center = centre)
            drawCircle(colors.mark, radius = r, center = centre)
        }
        ChartMarkLevel.Warn -> {
            val stroke = size.ringStrokeDp * density
            val r = size.ringRadiusDp * density
            drawCircle(colors.halo, radius = r + stroke / 2f + halo, center = centre)
            drawCircle(colors.mark, radius = r, center = centre, style = Stroke(width = stroke))
        }
    }
}

/** A NightJar change: a thin accent tick from [top] to [bottom] at [x]. */
fun DrawScope.drawChangeTick(x: Float, top: Float, bottom: Float, accent: Color) {
    val w = CHANGE_TICK_WIDTH_DP * density
    drawRoundRect(
        color = accent,
        topLeft = Offset(x - w / 2f, top),
        size = androidx.compose.ui.geometry.Size(w, (bottom - top).coerceAtLeast(0f)),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(w / 2f),
    )
}

/** The bounds of an incident mark centred on [centre], used to keep marks inside the chart. */
fun incidentMarkBounds(centre: Offset, level: ChartMarkLevel, density: Float): Rect {
    val r = incidentMarkRadius(level, density) + INCIDENT_HALO_DP * density
    return Rect(centre.x - r, centre.y - r, centre.x + r, centre.y + r)
}
