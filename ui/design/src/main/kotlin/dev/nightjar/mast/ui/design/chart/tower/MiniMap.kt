package dev.nightjar.mast.ui.design.chart.tower

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.chartSummary
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.theme.NjColors
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import kotlin.math.min

/** What the centre of the mini map marks. */
enum class MiniMapCentre {
    /** A cell this phone knows: a filled dot in the network colour. */
    Known,

    /** A cell the user marked untrusted: a neutral `text1` diamond (the header carries the one severity mark). */
    Untrusted,

    /** A cell seen once: a ring in the network colour. */
    New,
}

/** A saved place near the cell, for example "Home": a dashed circle with its label under it. */
@Immutable
data class MiniMapPlace(
    /** Offset of the place centre from the map centre in metres, east. */
    val eastMetres: Double,
    /** Offset of the place centre from the map centre in metres, north. */
    val northMetres: Double,
    /** Radius of the place in metres. */
    val radiusMetres: Double,
    /** The place name, drawn under the circle. */
    val label: String,
) {
    init {
        require(eastMetres.isFinite() && northMetres.isFinite()) { "The place offset must be finite" }
        require(radiusMetres.isFinite() && radiusMetres > 0.0) { "The place needs a positive radius" }
    }
}

/** Data of [MiniMap]. */
@Immutable
data class MiniMapData(
    /** Width of the preview in metres. Sets the scale of the circles and the scale bar. */
    val viewWidthMetres: Double,
    /** Radius of the position estimate in metres, drawn as a dashed, lightly filled circle. Null: no estimate circle. */
    val estimateRadiusMetres: Double?,
    /** What the centre marks. */
    val centre: MiniMapCentre,
    /** Other cells this phone saw, as offsets from the centre in metres (east, north). They draw as small dots. */
    val otherCells: List<Pair<Double, Double>> = emptyList(),
    /** Network type of the cell, for the colour of the centre marker. Null: the neutral chart colour. */
    val network: ChartNetworkType? = null,
    /** A saved place near the cell, or null. */
    val place: MiniMapPlace? = null,
) {
    init {
        require(viewWidthMetres.isFinite() && viewWidthMetres > 0.0) { "The view needs a positive width" }
        require(estimateRadiusMetres == null || (estimateRadiusMetres.isFinite() && estimateRadiusMetres >= 0.0)) {
            "The estimate radius must be finite and not negative"
        }
    }
}

private val SCALE_STEPS = intArrayOf(10, 20, 50, 100, 200, 500, 1_000, 2_000, 5_000, 10_000, 20_000, 50_000, 100_000)

/** The scale bar: its length in metres and in pixels. It is the longest step of at most [fraction] of the width. */
fun miniMapScaleBar(viewWidthMetres: Double, widthPx: Float, fraction: Float = 0.28f): Pair<Int, Float> {
    val target = viewWidthMetres * fraction
    val metres = SCALE_STEPS.lastOrNull { it <= target } ?: SCALE_STEPS.first()
    return metres to (metres / viewWidthMetres * widthPx).toFloat()
}

/** Pixel radius of [metres] on a preview that is [widthPx] wide and [viewWidthMetres] across. */
fun miniMapRadiusPx(metres: Double, viewWidthMetres: Double, widthPx: Float): Float =
    (metres / viewWidthMetres * widthPx).toFloat()

/* Mini map geometry of the kit (cell `#map`, viewBox 328 x 156). */
private const val KIT_WIDTH = 328f
private const val KIT_HEIGHT = 156f
private val CORNER = 22.dp
private val CENTRE_RADIUS = 7.5.dp
private val CENTRE_HALO = 2.5.dp
private val NEW_RING_STROKE = 2.4.dp
private val UNTRUSTED_SIDE = 14.dp
private val ESTIMATE_STROKE = 1.2.dp
private val ESTIMATE_DASH = 3.dp
private const val ESTIMATE_FILL_ALPHA = 0.07f
private val PLACE_STROKE = 1.dp
private val PLACE_DASH = 4.dp
private val OTHER_CELL_RADIUS = 2.5.dp
private val MAJOR_STREET = 7.dp
private val MINOR_STREET = 3.dp
private val SCALE_STROKE = 2.dp
private val SCALE_TICK = 4.dp
private val SCALE_INSET = 14.dp
private val SCALE_BOTTOM = 16.dp
private val SCALE_LABEL_GAP = 4.dp

/**
 * A small map preview with a position estimate (kit cell `#map`). With no base map it draws the kit's
 * abstract streets: wide `surface4` roads, narrow `surface3` lanes and one `surface3` block on the
 * `surface2` ground. On top: an optional saved place as a dashed `text3` circle with its label, the
 * estimate as a `text1` 7 % fill with a dashed `text2` edge, small `text3` dots for other cells, the
 * centre marker (known: dot in the network colour; new: ring in the network colour; untrusted: neutral
 * diamond), each with a `bg` halo, and a `text2` scale bar with a Roboto Mono label. It does not move
 * or zoom. Tap handling belongs to the caller.
 */
@Composable
fun MiniMap(
    data: MiniMapData,
    modifier: Modifier = Modifier,
    camera: MapCamera? = null,
    baseMap: MapTileSource = EmptyMapTileSource,
    aspect: Float = KIT_WIDTH / KIT_HEIGHT,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val resources = LocalContext.current.resources
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val measurer = rememberTextMeasurer()
    val summary = remember(data, resources) { miniMapSummary(data, resources) }
    val scaleStyle = type.mono.copy(fontSize = 10.sp, color = colors.text2)
    val placeStyle = type.chartAxis.copy(color = colors.text3)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(aspect)
            .clip(RoundedCornerShape(CORNER))
            .background(colors.surface2)
            .chartSummary(summary),
    ) {
        if (camera != null) baseMap.BaseMap(camera, Modifier.matchParentSize())
        Canvas(Modifier.matchParentSize()) {
            if (camera == null) drawKitStreets(colors, rtl)
            val centre = Offset(size.width / 2f, size.height / 2f)
            val pxPerMetre = size.width / data.viewWidthMetres.toFloat()
            fun at(east: Double, north: Double): Offset {
                val dx = (east * pxPerMetre).toFloat()
                return Offset(centre.x + if (rtl) -dx else dx, centre.y - (north * pxPerMetre).toFloat())
            }
            data.place?.let { place ->
                val p = at(place.eastMetres, place.northMetres)
                val r = min(miniMapRadiusPx(place.radiusMetres, data.viewWidthMetres, size.width), size.maxDimension)
                drawCircle(
                    colors.text3, r, p,
                    style = Stroke(PLACE_STROKE.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(PLACE_DASH.toPx(), PLACE_DASH.toPx()))),
                )
                val label = measurer.measure(place.label, placeStyle)
                // The label sits just under the circle, held inside the map (kit: "Home" under the place ring).
                val ly = (p.y + r + 2.dp.toPx()).coerceIn(0f, size.height - label.size.height)
                drawText(label, topLeft = Offset((p.x - label.size.width / 2f).coerceIn(0f, size.width - label.size.width), ly))
            }
            data.estimateRadiusMetres?.let {
                val r = min(miniMapRadiusPx(it, data.viewWidthMetres, size.width), size.maxDimension)
                drawCircle(colors.text1.copy(alpha = ESTIMATE_FILL_ALPHA), r, centre)
                drawCircle(
                    colors.text2, r, centre,
                    style = Stroke(ESTIMATE_STROKE.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(ESTIMATE_DASH.toPx(), ESTIMATE_DASH.toPx()))),
                )
            }
            for ((east, north) in data.otherCells) {
                val p = at(east, north)
                if (p.x in 0f..size.width && p.y in 0f..size.height) drawCircle(colors.text3, OTHER_CELL_RADIUS.toPx(), p)
            }
            val hue = data.network?.let { colors.networkRampColor(it) } ?: colors.chartNeutral
            drawCentre(data.centre, centre, hue, colors)
        }
        Canvas(Modifier.matchParentSize()) {
            val (m, bar) = miniMapScaleBar(data.viewWidthMetres, size.width)
            val label = measurer.measure(scaleLabel(m, resources), scaleStyle)
            val inset = SCALE_INSET.toPx()
            val y = size.height - SCALE_BOTTOM.toPx()
            val tick = SCALE_TICK.toPx()
            val stroke = SCALE_STROKE.toPx()
            val x0 = if (rtl) size.width - inset - bar else inset
            drawLine(colors.text2, Offset(x0, y), Offset(x0 + bar, y), strokeWidth = stroke)
            drawLine(colors.text2, Offset(x0, y - tick), Offset(x0, y + tick), strokeWidth = stroke)
            drawLine(colors.text2, Offset(x0 + bar, y - tick), Offset(x0 + bar, y + tick), strokeWidth = stroke)
            val lx = if (rtl) x0 + bar - label.size.width else x0
            drawText(label, topLeft = Offset(lx, y - tick - SCALE_LABEL_GAP.toPx() - label.size.height))
        }
    }
}

private fun scaleLabel(metres: Int, resources: android.content.res.Resources): String =
    if (metres >= 1_000) {
        resources.getString(R.string.design_chart_kit_map_scale_km, metres / 1_000)
    } else {
        resources.getString(R.string.design_chart_kit_map_scale_m, metres)
    }

private fun miniMapSummary(data: MiniMapData, resources: android.content.res.Resources): String {
    val centre = resources.getString(
        when (data.centre) {
            MiniMapCentre.Known -> R.string.design_chart_kit_map_centre_known
            MiniMapCentre.Untrusted -> R.string.design_chart_kit_map_centre_untrusted
            MiniMapCentre.New -> R.string.design_chart_kit_map_centre_new
        },
    )
    val estimate = data.estimateRadiusMetres
    return if (estimate == null) {
        resources.getString(R.string.design_chart_kit_map_summary_no_estimate, centre)
    } else {
        resources.getString(R.string.design_chart_kit_map_summary, centre, scaleLabel(roundedMetres(estimate), resources))
    }
}

private fun roundedMetres(metres: Double): Int = (metres / 10.0).toInt().coerceAtLeast(1) * 10

/**
 * The kit's abstract streets (cell `#map`), scaled from its 328 x 156 view to the canvas: one `surface3`
 * block, three wide `surface4` roads and five narrow `surface3` lanes, round caps. Mirrored in RTL.
 */
private fun DrawScope.drawKitStreets(colors: NjColors, rtl: Boolean) {
    val sx = size.width / KIT_WIDTH
    val sy = size.height / KIT_HEIGHT
    fun x(v: Float) = if (rtl) size.width - v * sx else v * sx
    fun p(vararg pts: Float): Path = Path().apply {
        moveTo(x(pts[0]), pts[1] * sy)
        var i = 2
        while (i + 1 < pts.size) {
            lineTo(x(pts[i]), pts[i + 1] * sy)
            i += 2
        }
    }
    val blockLeft = if (rtl) size.width - (196f + 86f) * sx else 196f * sx
    drawRoundRect(colors.surface3, Offset(blockLeft, 14f * sy), Size(86f * sx, 44f * sy), CornerRadius(6.dp.toPx()))
    val major = Stroke(MAJOR_STREET.toPx(), cap = StrokeCap.Round)
    drawPath(p(-10f, 112f, 120f, 92f, 226f, 100f, 340f, 70f), colors.surface4, style = major)
    drawPath(p(92f, -10f, 112f, 170f), colors.surface4, style = major)
    drawPath(p(250f, -10f, 214f, 170f), colors.surface4, style = major)
    val minor = Stroke(MINOR_STREET.toPx(), cap = StrokeCap.Round)
    drawPath(p(-10f, 40f, 110f, 48f, 340f, 30f), colors.surface3, style = minor)
    drawPath(p(160f, -10f, 168f, 170f), colors.surface3, style = minor)
    drawPath(p(-10f, 142f, 340f, 134f), colors.surface3, style = minor)
    drawPath(p(300f, -10f, 286f, 170f), colors.surface3, style = minor)
    drawPath(p(30f, -10f, 46f, 170f), colors.surface3, style = minor)
}

private fun DrawScope.drawCentre(kind: MiniMapCentre, centre: Offset, hue: Color, colors: NjColors) {
    val halo = CENTRE_HALO.toPx()
    when (kind) {
        MiniMapCentre.Known -> {
            val r = CENTRE_RADIUS.toPx()
            drawCircle(colors.bg, r + halo / 2f, centre)
            drawCircle(hue, r - halo / 2f, centre)
        }
        MiniMapCentre.New -> {
            val r = CENTRE_RADIUS.toPx()
            val ring = NEW_RING_STROKE.toPx()
            drawCircle(colors.bg, r + ring / 2f + halo / 2f, centre)
            drawCircle(hue, r, centre, style = Stroke(ring))
        }
        MiniMapCentre.Untrusted -> {
            // A 14 dp square turned 45 degrees: centre to corner is side / sqrt(2).
            val half = UNTRUSTED_SIDE.toPx() * 0.7071f
            val d = Path().apply {
                moveTo(centre.x, centre.y - half)
                lineTo(centre.x + half, centre.y)
                lineTo(centre.x, centre.y + half)
                lineTo(centre.x - half, centre.y)
                close()
            }
            drawPath(d, colors.bg, style = Stroke(halo))
            drawPath(d, colors.text1)
        }
    }
}
