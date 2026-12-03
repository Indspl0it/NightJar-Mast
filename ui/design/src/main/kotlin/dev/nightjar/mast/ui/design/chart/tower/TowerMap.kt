package dev.nightjar.mast.ui.design.chart.tower

import android.content.res.Resources
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.chartSummary
import dev.nightjar.mast.ui.design.component.protect.TowerPinKind
import dev.nightjar.mast.ui.design.theme.NjColors
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import kotlin.math.roundToInt

/**
 * Where the phone is.
 *
 * @property position the location fix.
 * @property accuracyMetres the radius of the fix in metres. Null when not reported.
 * @property headingDegrees the direction the phone faces, 0 is north. Null hides the location wedge.
 * @property placeName a street or place near the fix, for the summary. Blank when not known.
 */
@Immutable
data class MapUser(
    val position: GeoPoint,
    val accuracyMetres: Double? = null,
    val headingDegrees: Double? = null,
    val placeName: String = "",
) {
    init {
        require(accuracyMetres == null || (accuracyMetres.isFinite() && accuracyMetres >= 0.0)) {
            "Accuracy must be finite and not negative"
        }
        require(headingDegrees == null || headingDegrees.isFinite()) { "Heading must be finite" }
    }
}

/**
 * One tower pin on the map.
 *
 * @property position where the tower is, from the cell database. A tower with no known place has no pin.
 * @property kind known, new or linked to an alert.
 * @property name the tower name for the summary, for example "Home tower". Blank when not known.
 * @property servingSims the SIM slots (1 or 2) that use this tower now. They get the dashed line.
 * @property focus true for the one tower that the screen is about. It gets a dotted line to the phone.
 * @property lastSeenMs when this phone last saw the tower, in UTC epoch milliseconds, or null when not
 *   known. Among alert towers it chooses the one pin that gets the severity glyph.
 */
@Immutable
data class MapTower(
    val position: GeoPoint,
    val kind: TowerPinKind,
    val name: String = "",
    val servingSims: Set<Int> = emptySet(),
    val focus: Boolean = false,
    val lastSeenMs: Long? = null,
) {
    init {
        require(servingSims.all { it in 1..MAX_SIMS }) { "A SIM slot is 1 to $MAX_SIMS" }
    }
}

/**
 * Data of the [TowerMap] overlay.
 *
 * @property areaName the name of the area on the map, for the summary. Blank when not known.
 * @property user the phone. Null when the location is not known: then no line, wedge or ring shows.
 * @property towers the tower pins.
 * @property seenCells other cells this phone saw on this map, drawn as small dots, with true for the
 * cells it used.
 * @property timingDistanceMetres the distance to the serving tower from signal timing. It draws a ring
 * around the phone. Null when not measured.
 */
@Immutable
data class TowerMapData(
    val areaName: String,
    val user: MapUser?,
    val towers: List<MapTower>,
    val seenCells: List<SeenCell> = emptyList(),
    val timingDistanceMetres: Double? = null,
) {
    init {
        require(towers.count { it.focus } <= 1) { "At most one tower is the focus" }
        require(timingDistanceMetres == null || (timingDistanceMetres.isFinite() && timingDistanceMetres >= 0.0)) {
            "Timing distance must be finite and not negative"
        }
        val sims = towers.flatMap { it.servingSims }
        require(sims.size == sims.toSet().size) { "A SIM uses one tower at a time" }
    }
}

/** A cell this phone saw. [used] is true when the phone used it. */
@Immutable
data class SeenCell(val position: GeoPoint, val used: Boolean)

/** The most SIM slots a phone has. */
private const val MAX_SIMS = 2

// ----- Summary.

/**
 * The TalkBack summary of [data] in the locale of [resources], for example "Map of Riverside. You are near
 * River Road. GPS accurate to 8 metres. SIM 1 uses Home tower, 340 metres south-west. One new tower,
 * not seen before, 450 metres north-east."
 */
fun towerMapSummary(data: TowerMapData, resources: Resources): String {
    val parts = mutableListOf<String>()
    val area = data.areaName.trim()
    parts += if (area.isEmpty()) {
        resources.getString(R.string.design_chart_tower_map_no_area)
    } else {
        resources.getString(R.string.design_chart_tower_map_area, area)
    }
    val user = data.user
    if (user == null) {
        parts += resources.getString(R.string.design_chart_tower_map_no_location)
    } else {
        val place = user.placeName.trim()
        parts += if (place.isEmpty()) {
            resources.getString(R.string.design_chart_tower_map_you_unnamed)
        } else {
            resources.getString(R.string.design_chart_tower_map_you, place)
        }
        user.accuracyMetres?.let { accuracy ->
            val metres = accuracy.roundToInt().coerceAtLeast(1)
            parts += resources.getQuantityString(R.plurals.design_chart_tower_map_accuracy, metres, metres)
        }
    }
    val where = { tower: MapTower ->
        user?.let {
            distanceAndDirection(
                distanceMetres(it.position, tower.position),
                bearingDegrees(it.position, tower.position),
                resources,
            )
        }
    }
    data.towers
        .flatMap { tower -> tower.servingSims.map { sim -> sim to tower } }
        .sortedBy { it.first }
        .forEach { (sim, tower) ->
            val name = towerName(tower, resources, sentenceStart = false)
            val place = where(tower)
            parts += if (place == null) {
                resources.getString(R.string.design_chart_tower_map_serving_no_location, sim, name)
            } else {
                resources.getString(R.string.design_chart_tower_map_serving, sim, name, place)
            }
        }
    for (tower in data.towers.filter { it.kind == TowerPinKind.Alert }) {
        val name = towerName(tower, resources, sentenceStart = true)
        val place = where(tower)
        parts += if (place == null) {
            resources.getString(R.string.design_chart_tower_map_alert_no_location, name)
        } else {
            resources.getString(R.string.design_chart_tower_map_alert, name, place)
        }
    }
    parts += newTowersSentence(data, resources)
    val otherKnown = data.towers.count { it.kind == TowerPinKind.Known && it.servingSims.isEmpty() }
    if (otherKnown > 0) {
        parts += resources.getQuantityString(R.plurals.design_chart_tower_map_known, otherKnown, otherKnown)
    }
    val timing = data.timingDistanceMetres
    if (timing != null && user != null) {
        parts += resources.getString(R.string.design_chart_tower_map_timing, spokenDistance(timing, resources))
    }
    if (data.seenCells.isNotEmpty()) {
        val count = data.seenCells.size
        parts += resources.getQuantityString(R.plurals.design_chart_tower_map_cells, count, count)
    }
    return sentences(parts, resources)
}

private fun newTowersSentence(data: TowerMapData, resources: Resources): String {
    val newTowers = data.towers.filter { it.kind == TowerPinKind.New }
    val user = data.user
    if (newTowers.isEmpty()) return ""
    if (user == null) {
        return if (newTowers.size == 1) {
            resources.getString(R.string.design_chart_tower_map_new_one_no_location)
        } else {
            val count = newTowers.size
            resources.getQuantityString(R.plurals.design_chart_tower_map_new_many_no_location, count, count)
        }
    }
    val nearest = newTowers.minBy { distanceMetres(user.position, it.position) }
    val place = distanceAndDirection(
        distanceMetres(user.position, nearest.position),
        bearingDegrees(user.position, nearest.position),
        resources,
    )
    return if (newTowers.size == 1) {
        resources.getString(R.string.design_chart_tower_map_new_one, place)
    } else {
        resources.getQuantityString(R.plurals.design_chart_tower_map_new_many, newTowers.size, newTowers.size, place)
    }
}

private fun towerName(tower: MapTower, resources: Resources, sentenceStart: Boolean): String =
    tower.name.trim().ifEmpty {
        val res = if (sentenceStart) R.string.design_chart_tower_unnamed_start else R.string.design_chart_tower_unnamed
        resources.getString(res)
    }

// ----- Geometry.

/** A dashed serving line from the phone to a pin tip, with the SIM slots it serves. */
@Immutable
internal data class ServingLine(val from: Offset, val to: Offset, val sims: List<Int>) {
    val labelCentre: Offset get() = Offset((from.x + to.x) / 2f, (from.y + to.y) / 2f)
}

/** A pin placed on the view: the tower, its tip and the centre of its head. */
@Immutable
internal data class PlacedPin(val tower: MapTower, val tip: Offset, val head: Offset)

/** A seen cell placed on the view. */
@Immutable
internal data class PlacedCell(val centre: Offset, val used: Boolean)

/** Everything the overlay draws, in view pixels. Built once per data, camera and view size. */
@Immutable
internal data class TowerMapGeometry(
    val user: Offset?,
    val accuracyRadius: Float,
    val wedge: Path?,
    val timingRadius: Float?,
    val focusLine: Pair<Offset, Offset>?,
    val servingLines: List<ServingLine>,
    val pins: List<PlacedPin>,
    val cells: List<PlacedCell>,
)

/* Overlay geometry from the design Map screen, in dp. */
private val MIN_ACCURACY_RADIUS = 14.dp
private val WEDGE_RADIUS = 76.dp
private const val WEDGE_HALF_ANGLE = 22f
private val CULL_MARGIN = 48.dp

/**
 * The overlay geometry of [data] for [camera] in a view of [size] pixels, with [pixelsPerDp] pixels per
 * dp. Pins and cells far outside the view are left out. Pins draw in the order known, new, alert, so
 * the pin that matters most is on top.
 */
internal fun towerMapGeometry(data: TowerMapData, camera: MapCamera, size: Size, pixelsPerDp: Float): TowerMapGeometry {
    fun px(dp: Dp) = dp.value * pixelsPerDp
    val margin = px(CULL_MARGIN)
    val view = Rect(-margin, -margin, size.width + margin, size.height + margin)
    val user = data.user
    val userAt = user?.let { camera.toScreen(it.position, size, pixelsPerDp) }
    val accuracy = if (user?.accuracyMetres != null && userAt != null) {
        camera.metresToPixels(user.accuracyMetres, user.position, pixelsPerDp).coerceAtLeast(px(MIN_ACCURACY_RADIUS))
    } else {
        0f
    }
    val heading = user?.headingDegrees
    val wedge = if (heading != null && userAt != null) wedgePath(userAt, px(WEDGE_RADIUS), heading.toFloat()) else null
    val timing = data.timingDistanceMetres
    val timingRadius = if (timing != null && user != null) {
        camera.metresToPixels(timing, user.position, pixelsPerDp)
    } else {
        null
    }
    val headAbove = px(PIN_HEAD_ABOVE_TIP)
    val order = listOf(TowerPinKind.Known, TowerPinKind.New, TowerPinKind.Alert)
    val allPins = data.towers
        .sortedBy { order.indexOf(it.kind) }
        .map { tower ->
            val tip = camera.toScreen(tower.position, size, pixelsPerDp)
            PlacedPin(tower, tip, Offset(tip.x, tip.y - headAbove))
        }
    val servingLines = if (userAt == null) {
        emptyList()
    } else {
        allPins
            .filter { it.tower.servingSims.isNotEmpty() }
            .map { ServingLine(userAt, it.tip, it.tower.servingSims.sorted()) }
    }
    val focus = allPins.firstOrNull { it.tower.focus }
    val focusLine = if (focus != null && userAt != null) userAt to focus.tip else null
    val cells = data.seenCells.mapNotNull { cell ->
        val at = camera.toScreen(cell.position, size, pixelsPerDp)
        if (view.contains(at)) PlacedCell(at, cell.used) else null
    }
    return TowerMapGeometry(
        user = userAt,
        accuracyRadius = accuracy,
        wedge = wedge,
        timingRadius = timingRadius,
        focusLine = focusLine,
        servingLines = servingLines,
        pins = allPins.filter { view.contains(it.tip) },
        cells = cells,
    )
}

/** The location wedge: a sector of [radius] around [heading] (0 is north, clockwise) from [centre]. */
private fun wedgePath(centre: Offset, radius: Float, heading: Float): Path = Path().apply {
    moveTo(centre.x, centre.y)
    // Compose angles start at the positive x axis (east) and turn clockwise; headings start at north.
    arcTo(
        rect = Rect(center = centre, radius = radius),
        startAngleDegrees = heading - QUARTER_TURN - WEDGE_HALF_ANGLE,
        sweepAngleDegrees = WEDGE_HALF_ANGLE * 2f,
        forceMoveTo = false,
    )
    close()
}

private const val QUARTER_TURN = 90f

/** Keeps the geometry of the last view size, so drawing and layout build it once per size. */
private class GeometryCache(val data: TowerMapData, val camera: MapCamera, val pixelsPerDp: Float) {
    private var size: Size? = null
    private var geometry: TowerMapGeometry? = null

    fun at(viewSize: Size): TowerMapGeometry {
        val cached = geometry
        if (cached != null && size == viewSize) return cached
        return towerMapGeometry(data, camera, viewSize, pixelsPerDp).also {
            geometry = it
            size = viewSize
        }
    }
}

// ----- Composables.

/**
 * A map with towers (design Map screen and the incident tower card): the base map from [baseMap] with
 * the [TowerMapOverlay] on top. The design module never draws streets. The map module passes a
 * MapLibre base map. Screenshot goldens use [EmptyMapTileSource].
 */
@Composable
fun TowerMap(
    data: TowerMapData,
    camera: MapCamera,
    modifier: Modifier = Modifier,
    baseMap: MapTileSource = EmptyMapTileSource,
) {
    Box(modifier) {
        baseMap.BaseMap(camera, Modifier.matchParentSize())
        TowerMapOverlay(data, camera, Modifier.matchParentSize())
    }
}

/**
 * The tower map overlay on a transparent background: seen cells as dots, the signal timing ring, a
 * dashed `primary` line from the phone to each serving tower with its SIM label, a dotted line to the
 * focus tower, the location wedge, the phone with its accuracy circle, and the tower pins.
 *
 * Pins show the ok tick (known), the neutral fail glyph with a NEW badge (new) or the burst (linked to
 * an alert). The burst is the one severity mark of the chart. Network types never use a severity hue.
 * The overlay is one TalkBack element with the summary sentence. Map positions never mirror in a
 * right-to-left layout. Only the NEW badge moves to the other side of its pin.
 *
 * Give the overlay a bounded size. The geometry is built once per data, camera and size.
 */
@Composable
fun TowerMapOverlay(data: TowerMapData, camera: MapCamera, modifier: Modifier = Modifier) {
    val resources = LocalResources.current
    val configuration = LocalConfiguration.current
    val summary = remember(data, resources, configuration) { towerMapSummary(data, resources) }
    val density = LocalDensity.current.density
    val cache = remember(data, camera, density) { GeometryCache(data, camera, density) }
    val labels = remember(data, resources, configuration) { overlayLabels(data, resources) }
    val markTower = remember(data) { selectChartMark(data.towers) }
    val colors = NjMastTheme.colors
    val labelStyle = NjMastTheme.type.tag.copy(fontWeight = FontWeight.Bold)
    val measurer = rememberTextMeasurer()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    BoxWithConstraints(modifier.chartSummary(summary)) {
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
        val height = if (constraints.hasBoundedHeight) constraints.maxHeight else constraints.minHeight
        val geometry = cache.at(Size(width.toFloat(), height.toFloat()))
        Canvas(Modifier.matchParentSize()) {
            drawTowerOverlay(geometry, markTower, colors, labels, measurer, labelStyle, rtl)
        }
        PinGlyphs(
            glyphs = remember(geometry, markTower) {
                geometry.pins.map { PlacedGlyph(pinGlyphFor(it.tower, markTower), it.head) }
            },
            modifier = Modifier.matchParentSize(),
        )
    }
}

/** Text drawn on the overlay. */
@Immutable
private data class OverlayLabels(
    val sims: Map<List<Int>, String>,
    val timing: String?,
    val newBadge: String,
    val alertBadge: String,
)

private fun overlayLabels(data: TowerMapData, resources: Resources): OverlayLabels {
    val sims = data.towers
        .filter { it.servingSims.isNotEmpty() }
        .map { it.servingSims.sorted() }
        .associateWith { list ->
            list.joinToString(SIM_SEPARATOR) { resources.getString(R.string.design_chart_tower_map_sim_label, it) }
        }
    val timing = data.timingDistanceMetres?.let {
        resources.getString(R.string.design_chart_tower_map_timing_label, shortDistance(it, resources))
    }
    return OverlayLabels(
        sims,
        timing,
        resources.getString(R.string.design_protect_pin_new_badge),
        resources.getString(R.string.design_chart_tower_map_alert_badge),
    )
}

/** Separates two SIM labels on one serving line: "SIM 1 · SIM 2". */
private const val SIM_SEPARATOR = " · "

/* Design stroke, dot and label sizes. */
private val CELL_RADIUS_USED = 5.dp
private val CELL_RADIUS_OTHER = 4.dp
private val CELL_STROKE = 1.5.dp
private val TIMING_BAND = 22.dp
private val TIMING_STROKE = 1.5.dp
private val SERVING_STROKE = 2.dp
private val FOCUS_STROKE = 1.dp
private val HALO_RADIUS = 24.dp
private val USER_DOT = 8.dp
private val USER_DOT_STROKE = 3.dp
private val PIN_STROKE = 2.dp
private val PIN_STROKE_SERVING = 2.5.dp
private val BADGE_GAP_FROM_HEAD = 18.dp
private val BADGE_HEIGHT = 20.dp
private val BADGE_MIN_WIDTH = 40.dp
private val BADGE_RADIUS = 6.dp
private val LABEL_HEIGHT = 22.dp
private val LABEL_MIN_WIDTH = 52.dp
private val LABEL_PADDING = 10.dp
private val SHADOW_RX = 5.dp
private val SHADOW_RY = 2.dp

@Suppress("LongParameterList")
private fun DrawScope.drawTowerOverlay(
    geometry: TowerMapGeometry,
    markTower: MapTower?,
    colors: NjColors,
    labels: OverlayLabels,
    measurer: TextMeasurer,
    labelStyle: TextStyle,
    rtl: Boolean,
) {
    for (cell in geometry.cells) {
        val radius = (if (cell.used) CELL_RADIUS_USED else CELL_RADIUS_OTHER).toPx()
        drawCircle(if (cell.used) colors.text2 else colors.text3, radius, cell.centre)
        drawCircle(colors.bg, radius, cell.centre, style = Stroke(CELL_STROKE.toPx()))
    }
    val user = geometry.user
    val timing = geometry.timingRadius
    if (user != null && timing != null) {
        drawCircle(colors.text2.copy(alpha = 0.08f), timing, user, style = Stroke(TIMING_BAND.toPx()))
        drawCircle(
            colors.text2,
            timing,
            user,
            style = Stroke(
                TIMING_STROKE.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx())),
            ),
        )
        labels.timing?.let { text ->
            val layout = measurer.measure(text, labelStyle.copy(color = colors.text1))
            val topLeft = Offset(user.x - timing + LABEL_PADDING.toPx(), user.y - LABEL_HEIGHT.toPx() - 4.dp.toPx())
            drawRoundRect(
                colors.surface1.copy(alpha = 0.9f),
                topLeft,
                Size(layout.size.width + LABEL_PADDING.toPx(), LABEL_HEIGHT.toPx()),
                CornerRadius(BADGE_RADIUS.toPx()),
            )
            drawText(
                layout,
                topLeft = Offset(
                    topLeft.x + LABEL_PADDING.toPx() / 2f,
                    topLeft.y + (LABEL_HEIGHT.toPx() - layout.size.height) / 2f,
                ),
            )
        }
    }
    geometry.focusLine?.let { (from, to) ->
        drawLine(
            colors.text2.copy(alpha = 0.8f),
            from,
            to,
            FOCUS_STROKE.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.dp.toPx())),
        )
    }
    for (line in geometry.servingLines) {
        drawLine(
            colors.primary,
            line.from,
            line.to,
            SERVING_STROKE.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx())),
        )
    }
    for (pin in geometry.pins) {
        if (pin.tower.servingSims.isNotEmpty()) {
            drawCircle(colors.primary.copy(alpha = 0.14f), HALO_RADIUS.toPx(), pin.head)
        }
    }
    geometry.wedge?.let { wedge ->
        if (user != null) {
            drawPath(
                wedge,
                Brush.radialGradient(
                    0f to colors.primary.copy(alpha = 0.35f),
                    1f to colors.primary.copy(alpha = 0f),
                    center = user,
                    radius = WEDGE_RADIUS.toPx(),
                ),
            )
        }
    }
    if (user != null) {
        if (geometry.accuracyRadius > 0f) {
            drawCircle(colors.primary.copy(alpha = 0.10f), geometry.accuracyRadius, user)
            drawCircle(colors.primary.copy(alpha = 0.35f), geometry.accuracyRadius, user, style = Stroke(1.dp.toPx()))
        }
        drawCircle(colors.primary, USER_DOT.toPx(), user)
        drawCircle(colors.bg, USER_DOT.toPx(), user, style = Stroke(USER_DOT_STROKE.toPx()))
    }
    for (pin in geometry.pins) {
        val badge = when {
            pin.tower.kind == TowerPinKind.New -> PinBadge(labels.newBadge, colors.net2G, colors.badgeNewText)
            // Only one alert pin carries the severity glyph. The others get a neutral glyph and this label.
            pin.tower.kind == TowerPinKind.Alert && pin.tower !== markTower ->
                PinBadge(labels.alertBadge, colors.surface2, colors.text1, colors.outline)
            else -> null
        }
        drawPin(pin, colors, badge, measurer, labelStyle, rtl)
    }
    for (line in geometry.servingLines) {
        val text = labels.sims[line.sims] ?: continue
        val layout = measurer.measure(text, labelStyle.copy(color = colors.text1))
        val width = maxOf(LABEL_MIN_WIDTH.toPx(), layout.size.width + LABEL_PADDING.toPx() * 2f)
        val height = LABEL_HEIGHT.toPx()
        val topLeft = Offset(line.labelCentre.x - width / 2f, line.labelCentre.y - height / 2f)
        val radius = CornerRadius(height / 2f)
        drawRoundRect(colors.primaryContainer, topLeft, Size(width, height), radius)
        drawRoundRect(colors.primary, topLeft, Size(width, height), radius, style = Stroke(1.dp.toPx()))
        drawText(
            layout,
            topLeft = Offset(line.labelCentre.x - layout.size.width / 2f, line.labelCentre.y - layout.size.height / 2f),
        )
    }
}

@Suppress("LongParameterList")
/* A text badge beside a pin head, in neutral or network colours, never a severity hue. */
private class PinBadge(val text: String, val fill: Color, val textColor: Color, val border: Color? = null)

private fun DrawScope.drawPin(
    pin: PlacedPin,
    colors: NjColors,
    badge: PinBadge?,
    measurer: TextMeasurer,
    labelStyle: TextStyle,
    rtl: Boolean,
) {
    drawOval(
        colors.scrim.copy(alpha = 0.45f),
        topLeft = Offset(pin.tip.x - SHADOW_RX.toPx(), pin.tip.y - SHADOW_RY.toPx()),
        size = Size(SHADOW_RX.toPx() * 2f, SHADOW_RY.toPx() * 2f),
    )
    val outline = pinPath(pin.tip, PIN_HEAD_RADIUS.toPx(), PIN_HEAD_ABOVE_TIP.toPx())
    val serving = pin.tower.servingSims.isNotEmpty()
    drawPath(outline, colors.surface2)
    drawPath(
        outline,
        if (serving) colors.primary else colors.text2,
        style = Stroke(if (serving) PIN_STROKE_SERVING.toPx() else PIN_STROKE.toPx()),
    )
    if (badge != null) {
        val layout = measurer.measure(badge.text, labelStyle.copy(color = badge.textColor))
        val width = maxOf(BADGE_MIN_WIDTH.toPx(), layout.size.width + 12.dp.toPx())
        val height = BADGE_HEIGHT.toPx()
        val gap = BADGE_GAP_FROM_HEAD.toPx()
        val left = if (rtl) pin.head.x - gap - width else pin.head.x + gap
        val top = pin.head.y - height / 2f
        val corner = CornerRadius(BADGE_RADIUS.toPx())
        drawRoundRect(badge.fill, Offset(left, top), Size(width, height), corner)
        badge.border?.let {
            drawRoundRect(it, Offset(left, top), Size(width, height), corner, style = Stroke(1.dp.toPx()))
        }
        drawText(
            layout,
            topLeft = Offset(left + (width - layout.size.width) / 2f, top + (height - layout.size.height) / 2f),
        )
    }
}
