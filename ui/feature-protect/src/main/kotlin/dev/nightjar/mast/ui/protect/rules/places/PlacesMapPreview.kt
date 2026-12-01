package dev.nightjar.mast.ui.protect.rules.places

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.ui.design.theme.NjColors
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * One circle of the map preview.
 *
 * @property name The label under the circle.
 * @property radiusLabel The size label under the name, for example "500 m".
 * @property level The level of the place, or null for a set of shield values.
 * @property enabled False while the place is off. An off place is drawn without a fill.
 */
data class PlacesMapItem(
    val lat: Double,
    val lon: Double,
    val radiusM: Int,
    val name: String,
    val radiusLabel: String,
    val level: Level?,
    val enabled: Boolean,
)

/** One circle in pixels. */
internal data class MapCircle(val cx: Float, val cy: Float, val radius: Float)

/**
 * The circles in pixels and the scale they use.
 *
 * @property pxPerMetre Pixels for one metre on the map.
 */
internal data class MapLayout(val circles: List<MapCircle>, val pxPerMetre: Float)

private const val METRES_PER_DEGREE_LAT = 110_540.0
private const val METRES_PER_DEGREE_LON_EQUATOR = 111_320.0
private const val DEGREES_PER_RADIAN_PI = 180.0

/**
 * Lays out [items] in a view of [width] by [height] pixels. The map is flat (equirectangular around
 * the mean of the centres), north is up, and every circle fits in the view with [pad] pixels at each
 * side. [labelRoom] pixels at the bottom stay free for the labels under the circles. Radii are to
 * scale, but a circle never gets a radius under [minRadius] pixels, so a small place next to a big
 * one stays visible. An empty list, or a view with no room, gives no circles.
 */
internal fun layoutPlaces(
    items: List<PlacesMapItem>,
    width: Float,
    height: Float,
    pad: Float,
    labelRoom: Float,
    minRadius: Float,
): MapLayout {
    val availW = width - 2 * pad
    val availH = height - 2 * pad - labelRoom
    if (items.isEmpty() || availW <= 0f || availH <= 0f) return MapLayout(emptyList(), 0f)
    val lat0 = items.map { it.lat }.average()
    val lon0 = items.map { it.lon }.average()
    val metresPerDegreeLon = METRES_PER_DEGREE_LON_EQUATOR * cos(lat0 * PI / DEGREES_PER_RADIAN_PI)
    val xs = items.map { (it.lon - lon0) * metresPerDegreeLon }
    // Screen y grows downwards, so north (larger latitude) gets a smaller y.
    val ys = items.map { -(it.lat - lat0) * METRES_PER_DEGREE_LAT }
    val radii = items.map { it.radiusM.toDouble() }
    val minX = xs.indices.minOf { xs[it] - radii[it] }
    val maxX = xs.indices.maxOf { xs[it] + radii[it] }
    val minY = ys.indices.minOf { ys[it] - radii[it] }
    val maxY = ys.indices.maxOf { ys[it] + radii[it] }
    val boxW = max(maxX - minX, 1.0)
    val boxH = max(maxY - minY, 1.0)
    val scale = min(availW / boxW, availH / boxH)
    val offsetX = pad + (availW - boxW * scale) / 2.0 - minX * scale
    val offsetY = pad + (availH - boxH * scale) / 2.0 - minY * scale
    val circles = items.indices.map { i ->
        MapCircle(
            cx = (xs[i] * scale + offsetX).toFloat(),
            cy = (ys[i] * scale + offsetY).toFloat(),
            radius = max((radii[i] * scale).toFloat(), minRadius),
        )
    }
    return MapLayout(circles, scale.toFloat())
}

/**
 * The longest round length (1, 2 or 5 times a power of ten, in metres) that is at most [maxMetres].
 * It gives 0 when [maxMetres] is under one metre or is not a finite number.
 */
internal fun niceScaleMetres(maxMetres: Double): Int {
    if (!maxMetres.isFinite() || maxMetres < 1.0) return 0
    var power = 0
    while (10.0.pow(power + 1) <= maxMetres) power++
    val base = 10.0.pow(power)
    val step = listOf(5.0, 2.0, 1.0).first { it * base <= maxMetres }
    return (step * base).toInt()
}

private val MAP_HEIGHT = 230.dp
private val MAP_PAD = 14.dp
private val LABEL_ROOM = 50.dp
private val MIN_RADIUS = 5.dp
private val STROKE = 1.5.dp
private const val DASH_ON = 10f
private const val DASH_OFF = 8f
private const val SCALE_BAR_SHARE = 0.3f
private const val NAME_WIDTH_SHARE = 0.4f

/** Fill of a place circle: the level tokens of the kit level bars at low alpha. Stricter is darker. */
private fun NjColors.placeFill(level: Level?, enabled: Boolean): Color = when {
    !enabled -> Color.Transparent
    level == Level.WATCH -> surface4.copy(alpha = 0.55f)
    level == Level.GUARD -> text3.copy(alpha = 0.30f)
    level == Level.LOCKDOWN -> text1.copy(alpha = 0.22f)
    else -> surface3.copy(alpha = 0.60f)
}

/**
 * Map preview of the places rules: every saved place as a dashed circle with its radius to scale,
 * its name and its size under it, on a flat `surface2` background with a scale bar. The fill is
 * darker for a stricter level. No absolute coordinate is drawn. The view draws nothing for an empty
 * list. [scaleLabel] turns the length of the scale bar in metres into text, for example "500 m".
 */
@Composable
fun PlacesMapPreview(
    items: List<PlacesMapItem>,
    scaleLabel: (Int) -> String,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val measurer = rememberTextMeasurer()
    Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(MAP_HEIGHT)
            .clip(NjMastTheme.shapes.mapPreview)
            .background(colors.surface2)
            .drawWithCache {
                val layout = layoutPlaces(
                    items = items,
                    width = size.width,
                    height = size.height,
                    pad = MAP_PAD.toPx(),
                    labelRoom = LABEL_ROOM.toPx(),
                    minRadius = MIN_RADIUS.toPx(),
                )
                val dash = Stroke(
                    width = STROKE.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(DASH_ON, DASH_OFF)),
                )
                val nameWidth = (size.width * NAME_WIDTH_SHARE).toInt()
                val labels = items.map { item ->
                    val limit = Constraints(maxWidth = nameWidth)
                    val name = measurer.measure(
                        item.name,
                        type.sub.copy(color = colors.text1),
                        overflow = TextOverflow.Ellipsis,
                        maxLines = 1,
                        constraints = limit,
                    )
                    val radius = measurer.measure(
                        item.radiusLabel,
                        type.mono.copy(color = colors.text3),
                        maxLines = 1,
                        constraints = limit,
                    )
                    name to radius
                }
                val barMetres = niceScaleMetres(SCALE_BAR_SHARE * size.width / layout.pxPerMetre.coerceAtLeast(Float.MIN_VALUE).toDouble())
                val barLabel = if (barMetres > 0) measurer.measure(scaleLabel(barMetres), type.mono.copy(color = colors.text3)) else null
                onDrawBehind {
                    val pad = MAP_PAD.toPx()
                    layout.circles.forEachIndexed { i, circle ->
                        val item = items[i]
                        val center = Offset(circle.cx, circle.cy)
                        val fill = colors.placeFill(item.level, item.enabled)
                        if (fill != Color.Transparent) drawCircle(fill, circle.radius, center)
                        drawCircle(colors.text2.copy(alpha = if (item.enabled) 1f else 0.5f), circle.radius, center, style = dash)
                        val (name, radius) = labels[i]
                        val top = circle.cy + circle.radius + 4.dp.toPx()
                        val nameX = (circle.cx - name.size.width / 2f).coerceIn(pad, max(pad, size.width - pad - name.size.width))
                        val radiusX = (circle.cx - radius.size.width / 2f).coerceIn(pad, max(pad, size.width - pad - radius.size.width))
                        drawText(name, topLeft = Offset(nameX, top))
                        drawText(radius, topLeft = Offset(radiusX, top + name.size.height))
                    }
                    if (barLabel != null) {
                        val barPx = barMetres * layout.pxPerMetre
                        val y = size.height - pad
                        val x0 = pad
                        drawLine(colors.text3, Offset(x0, y), Offset(x0 + barPx, y), strokeWidth = STROKE.toPx())
                        drawLine(colors.text3, Offset(x0, y - 4.dp.toPx()), Offset(x0, y), strokeWidth = STROKE.toPx())
                        drawLine(colors.text3, Offset(x0 + barPx, y - 4.dp.toPx()), Offset(x0 + barPx, y), strokeWidth = STROKE.toPx())
                        drawText(barLabel, topLeft = Offset(x0 + barPx + 6.dp.toPx(), y - barLabel.size.height / 2f))
                    }
                }
            },
    )
}
