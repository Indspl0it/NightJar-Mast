package dev.nightjar.mast.ui.design.chart.tower

import android.content.res.Resources
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.budget.SeverityRole
import dev.nightjar.mast.ui.design.budget.SeverityRoleScope
import dev.nightjar.mast.ui.design.component.protect.TowerPinKind
import dev.nightjar.mast.ui.design.glyph.VerdictGlyph
import dev.nightjar.mast.ui.design.glyph.VerdictKind
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

/* Design map pin geometry, in dp, measured from the pin tip: a 15 dp head whose centre is 21 dp above the tip. */
internal val PIN_HEAD_RADIUS: Dp = 15.dp
internal val PIN_HEAD_ABOVE_TIP: Dp = 21.dp
internal val PIN_GLYPH: Dp = 20.dp

/** Distances under this many metres read as "at your location". */
internal const val HERE_METRES: Double = 10.0

/** First locale of these resources, the locale that summary sentences and labels use. */
internal fun Resources.towerChartLocale(): Locale {
    val locales = configuration.locales
    return if (locales.isEmpty) Locale.getDefault() else locales[0]
}

/**
 * A spoken distance: whole metres rounded to 10 m under 1 km ("340 metres"), else kilometres with at
 * most one decimal ("2.2 kilometres").
 */
internal fun spokenDistance(metres: Double, resources: Resources): String {
    require(metres.isFinite() && metres >= 0.0) { "A distance must be finite and not negative" }
    if (metres < KILOMETRE_FROM) {
        val rounded = roundedMetres(metres)
        return resources.getQuantityString(R.plurals.design_chart_tower_metres, rounded, rounded)
    }
    val km = kilometres(metres, resources.towerChartLocale())
    return if (km.second == 1.0) {
        resources.getString(R.string.design_chart_tower_kilometre_one)
    } else {
        resources.getString(R.string.design_chart_tower_kilometres, km.first)
    }
}

/** A short distance label for the chart: "300 m" or "2 km" / "2.2 km". */
internal fun shortDistance(metres: Double, resources: Resources): String {
    require(metres.isFinite() && metres >= 0.0) { "A distance must be finite and not negative" }
    if (metres < KILOMETRE_FROM) {
        return resources.getString(R.string.design_chart_tower_metres_short, roundedMetres(metres))
    }
    return resources.getString(
        R.string.design_chart_tower_kilometres_short,
        kilometres(metres, resources.towerChartLocale()).first,
    )
}

/** Metres from which a distance is written in kilometres: 995 m and more rounds to 1 km. */
private const val KILOMETRE_FROM = 995.0

private fun roundedMetres(metres: Double): Int = ((metres / 10.0).roundToInt() * 10).coerceAtLeast(0)

/** Kilometres with at most one decimal, as text in [locale] and as the rounded value. */
private fun kilometres(metres: Double, locale: Locale): Pair<String, Double> {
    val rounded = (metres / 100.0).roundToInt() / 10.0
    val format = NumberFormat.getNumberInstance(locale).apply {
        maximumFractionDigits = 1
        minimumFractionDigits = 0
    }
    return format.format(rounded) to rounded
}

/** The 8-point compass direction of [bearingDegrees] (0 is north, clockwise). */
internal fun compassDirection(bearingDegrees: Double, resources: Resources): String {
    val index = Math.floorMod((bearingDegrees / COMPASS_STEP).roundToInt(), COMPASS_RES.size)
    return resources.getString(COMPASS_RES[index])
}

private const val COMPASS_STEP = 45.0

private val COMPASS_RES = intArrayOf(
    R.string.design_chart_tower_dir_n,
    R.string.design_chart_tower_dir_ne,
    R.string.design_chart_tower_dir_e,
    R.string.design_chart_tower_dir_se,
    R.string.design_chart_tower_dir_s,
    R.string.design_chart_tower_dir_sw,
    R.string.design_chart_tower_dir_w,
    R.string.design_chart_tower_dir_nw,
)

/** "340 metres south-west", or "at your location" when closer than [HERE_METRES]. */
internal fun distanceAndDirection(metres: Double, bearingDegrees: Double, resources: Resources): String =
    if (metres < HERE_METRES) {
        resources.getString(R.string.design_chart_tower_here)
    } else {
        resources.getString(
            R.string.design_chart_tower_distance_direction,
            spokenDistance(metres, resources),
            compassDirection(bearingDegrees, resources),
        )
    }

/** Joins [items] as "A", "A and B" or "A, B and C" with the tower chart strings. */
internal fun joinList(items: List<String>, resources: Resources): String = when (items.size) {
    0 -> ""
    1 -> items[0]
    else -> {
        var head = items[0]
        for (index in 1 until items.size - 1) {
            head = resources.getString(R.string.design_chart_tower_list_comma, head, items[index])
        }
        resources.getString(R.string.design_chart_tower_list_and, head, items.last())
    }
}

/** Joins sentences with a space. Blank sentences are left out. */
internal fun sentences(parts: List<String>, resources: Resources): String =
    parts.filter { it.isNotBlank() }.reduceOrNull { acc, next ->
        resources.getString(R.string.design_chart_tower_sentences, acc, next)
    }.orEmpty()

/* The glyph in the head of a pin of this kind. */
/**
 * The one alert tower whose pin gets the severity glyph, so a map keeps one chart mark: a serving
 * alert tower first, then the one seen most recently, then the first in the list. Null when the map
 * has no alert tower. The summary still lists every alert tower.
 */
internal fun selectChartMark(towers: List<MapTower>): MapTower? = towers
    .filter { it.kind == TowerPinKind.Alert }
    .sortedWith(
        compareByDescending<MapTower> { it.servingSims.isNotEmpty() }
            .thenByDescending { it.lastSeenMs ?: Long.MIN_VALUE },
    )
    .firstOrNull()

/** The glyph of [tower]: an alert tower that is not [markTower] gets the neutral information glyph. */
internal fun pinGlyphFor(tower: MapTower, markTower: MapTower?): VerdictKind =
    if (tower.kind == TowerPinKind.Alert && tower !== markTower) VerdictKind.Info else tower.kind.pinGlyph()

internal fun TowerPinKind.pinGlyph(): VerdictKind = when (this) {
    TowerPinKind.Known -> VerdictKind.Ok
    TowerPinKind.New -> VerdictKind.Fail
    TowerPinKind.Alert -> VerdictKind.Bad
}

/**
 * The design map pin outline with its tip at [tip]: a drop with a round head of radius [headRadius] whose
 * centre is [headAboveTip] above the tip. All values in pixels.
 */
internal fun pinPath(tip: Offset, headRadius: Float, headAboveTip: Float): Path {
    // The design curve control points, as fractions of the 15 px head radius.
    val unit = headRadius / REFERENCE_HEAD_RADIUS
    val headY = tip.y - headAboveTip
    return Path().apply {
        moveTo(tip.x, tip.y)
        cubicTo(
            tip.x - 4f * unit,
            tip.y - 5f * unit,
            tip.x - headRadius,
            headY + 9.3f * unit,
            tip.x - headRadius,
            headY,
        )
        arcTo(
            rect = Rect(center = Offset(tip.x, headY), radius = headRadius),
            startAngleDegrees = HALF_TURN,
            sweepAngleDegrees = HALF_TURN,
            forceMoveTo = false,
        )
        cubicTo(tip.x + headRadius, headY + 9.3f * unit, tip.x + 4f * unit, tip.y - 5f * unit, tip.x, tip.y)
        close()
    }
}

private const val REFERENCE_HEAD_RADIUS = 15f
private const val HALF_TURN = 180f

/** One glyph to place over a canvas: its kind and the centre of the glyph, in canvas pixels. */
@Immutable
internal data class PlacedGlyph(val kind: VerdictKind, val centre: Offset)

/**
 * Places a [PIN_GLYPH] verdict glyph at each centre of [glyphs]. Positions are map positions, so they
 * never mirror in a right-to-left layout. The layout takes all the space it is given.
 */
@Composable
internal fun PinGlyphs(glyphs: List<PlacedGlyph>, modifier: Modifier = Modifier) {
    Layout(
        content = {
            for (glyph in glyphs) {
                // An alert pin is the one chart mark of its chart under the colour budget.
                Box { SeverityRoleScope(SeverityRole.ChartMark) { VerdictGlyph(kind = glyph.kind, size = PIN_GLYPH) } }
            }
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val placeables = measurables.map { it.measure(Constraints()) }
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
        val height = if (constraints.hasBoundedHeight) constraints.maxHeight else constraints.minHeight
        layout(width, height) {
            placeables.forEachIndexed { index, placeable ->
                val centre = glyphs.getOrNull(index)?.centre ?: return@forEachIndexed
                placeable.place(
                    (centre.x - placeable.width / 2f).roundToInt(),
                    (centre.y - placeable.height / 2f).roundToInt(),
                )
            }
        }
    }
}
