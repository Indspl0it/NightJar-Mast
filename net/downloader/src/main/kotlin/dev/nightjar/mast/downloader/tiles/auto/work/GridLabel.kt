package dev.nightjar.mast.downloader.tiles.auto.work

import dev.nightjar.mast.downloader.tiles.plan.GeoBox
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Grid corner labels for an automatic box that has no city name, for example "12°N 77°E". Settings
 * puts them into `map_auto_grid_label`. The labels hold grid values only.
 */
public object GridLabel {

    /** The south-west and north-east corners of [box]. */
    public fun corners(box: GeoBox): Pair<String, String> = point(box.south, box.west) to point(box.north, box.east)

    /** The centre of [box], for example "12°N 77°E". The map data line names a downloading area by it. */
    public fun centre(box: GeoBox): String = point((box.south + box.north) / 2, (box.west + box.east) / 2)

    private fun point(lat: Double, lon: Double): String {
        val ns = if (lat < 0) "S" else "N"
        val ew = if (lon < 0) "W" else "E"
        return "${degrees(lat)}°$ns ${degrees(lon)}°$ew"
    }

    private fun degrees(value: Double): String {
        val rounded = (abs(value) * 2).roundToInt() / 2.0
        return if (rounded % 1.0 == 0.0) rounded.toInt().toString() else rounded.toString()
    }
}
