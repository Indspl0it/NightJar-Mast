package dev.nightjar.mast.ui.design.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/**
 * Colour tokens for the Map canvas: land, water, roads, labels and the location wedge.
 *
 * Map labels use neutral slate tones only. No severity hue appears on the map base layer.
 *
 * @since apiLevel 1
 */
@Immutable
class MapStyle internal constructor(
    /** Land, the base fill of the canvas. */
    val land: Color,
    /** Parks and green areas. */
    val park: Color,
    /** Rivers and lakes. */
    val water: Color,
    /** Minor roads. */
    val minorRoad: Color,
    /** Ordinary roads. */
    val road: Color,
    /** Major roads. */
    val majorRoad: Color,
    /** Highways. */
    val highway: Color,
    /** Place labels. */
    val label: Color,
    /** Labels of large places. */
    val labelStrong: Color,
    /** Labels of rivers and lakes. */
    val waterLabel: Color,
    /** Built-up areas. */
    val builtArea: Color,
    /** Location wedge, edge colour. */
    val locationWedgeEdge: Color,
    /** Location wedge, fill colour. */
    val locationWedgeFill: Color,
)

/**
 * The dark Map palette, built from the design language surfaces: land is `surface1`, built-up areas are
 * `surface2`, parks and minor roads are `surface3`, major roads are `surface4` and water is `bg`.
 * Labels use the two faint text tones. No severity hue appears on the base layer.
 */
internal val njDarkMapStyle: MapStyle = MapStyle(
    land = Color(0xFF191C21),
    park = Color(0xFF272B32),
    water = Color(0xFF111318),
    minorRoad = Color(0xFF272B32),
    road = Color(0xFF2C3037),
    majorRoad = Color(0xFF31363E),
    highway = Color(0xFF3A4049),
    label = Color(0xFF59606B),
    labelStrong = Color(0xFF808794),
    waterLabel = Color(0xFF5D7596),
    builtArea = Color(0xFF1E2228),
    locationWedgeEdge = Color(0xFF23395A),
    locationWedgeFill = Color(0xFF272D37),
)
