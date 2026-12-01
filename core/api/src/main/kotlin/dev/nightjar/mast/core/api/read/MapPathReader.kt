package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.requireKnown
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import nightjar.contract.v1.NetType

/**
 * Reads where the phone went, for the Map tab: the path for a short range and the hex layer for
 * a long range.
 *
 * Positions stay on the phone. Each function emits the current value first, then a new value each
 * time the data changes.
 *
 * @since apiLevel 1
 */
public interface MapPathReader {

    /**
     * Emits the path of the phone inside [span], oldest point first, at most
     * [MapPathLimits.MAX_POINTS] points. When there are more points, the producer thins them out
     * evenly and sets [MapPath.thinned].
     *
     * @param sim One SIM, or null for the path of the phone. The network type of a point is then
     *   the one of the data SIM. [SimSlot.DEVICE] is refused.
     * @throws IllegalArgumentException when [sim] is [SimSlot.DEVICE].
     * @since apiLevel 1
     */
    public fun path(span: TimeSpan, sim: SimSlot? = null): Flow<MapPath>

    /**
     * Emits the hex layer for [span]: the time on each network type in each hex cell, at most
     * [MapPathLimits.MAX_HEXES] cells. The layer replaces the path for the 30-day range.
     *
     * @param sim One SIM, or null for all SIMs. [SimSlot.DEVICE] is refused.
     * @throws IllegalArgumentException when [sim] is [SimSlot.DEVICE].
     * @since apiLevel 1
     */
    public fun hexes(span: TimeSpan, sim: SimSlot? = null): Flow<HexLayer>
}

/**
 * The limits of the map path reads.
 *
 * @since apiLevel 1
 */
public object MapPathLimits {
    /**
     * The most points in one [MapPath].
     *
     * @since apiLevel 1
     */
    public const val MAX_POINTS: Int = 5_000

    /**
     * The most cells in one [HexLayer].
     *
     * @since apiLevel 1
     */
    public const val MAX_HEXES: Int = 2_000

    /**
     * The edge of one hex cell in metres. A cell is about 1.2 km across corner to corner, which
     * suits a map of a month.
     *
     * @since apiLevel 1
     */
    public const val HEX_EDGE_METRES: Double = 600.0
}

/**
 * One point on the path.
 *
 * @property atMs When the phone was there, in UTC epoch milliseconds.
 * @property lat The latitude, from -90 to 90.
 * @property lon The longitude, from -180 to 180.
 * @property netType The network type at that time.
 * @property encrypted Whether the connection was encrypted, or null when NightJar could not see it.
 *   The map draws an unencrypted span dashed.
 * @property cellKey The serving cell, or null when not known.
 * @since apiLevel 1
 */
public data class PathPoint(
    public val atMs: Long,
    public val lat: Double,
    public val lon: Double,
    public val netType: NetType,
    public val encrypted: Boolean? = null,
    public val cellKey: String? = null,
) {
    init {
        require(atMs >= 0) { "A time cannot be negative: $atMs" }
        require(lat.isFinite() && lat in -90.0..90.0) { "A latitude is from -90 to 90: $lat" }
        require(lon.isFinite() && lon in -180.0..180.0) { "A longitude is from -180 to 180: $lon" }
        requireKnown(netType, "network type")
        require(cellKey == null || CellKeys.isValid(cellKey)) { "A cell needs a canonical cell key: $cellKey" }
    }
}

/**
 * The path of the phone.
 *
 * @property span The span that was asked for.
 * @property points The points, in time order, at most [MapPathLimits.MAX_POINTS].
 * @property thinned True when the producer dropped points to stay inside the limit.
 * @property locationAvailable False when the phone has no location access. Then [points] is empty
 *   and the screen shows cells at their saved positions.
 * @since apiLevel 1
 */
public data class MapPath(
    public val span: TimeSpan,
    public val points: List<PathPoint>,
    public val thinned: Boolean = false,
    public val locationAvailable: Boolean = true,
) {
    init {
        require(points.size <= MapPathLimits.MAX_POINTS) { "A path has ${MapPathLimits.MAX_POINTS} points or less." }
        points.zipWithNext().forEach { (a, b) ->
            require(b.atMs >= a.atMs) { "Path points must be in time order." }
        }
        require(locationAvailable || points.isEmpty()) { "A phone with no location access has no path." }
    }
}

/**
 * A point on the earth, in degrees.
 *
 * @property lat The latitude, from -90 to 90.
 * @property lon The longitude, from -180 to 180.
 * @since apiLevel 1
 */
public data class MapPosition(
    public val lat: Double,
    public val lon: Double,
) {
    init {
        require(lat.isFinite() && lat in -90.0..90.0) { "A latitude is from -90 to 90: $lat" }
        require(lon.isFinite() && lon in -180.0..180.0) { "A longitude is from -180 to 180: $lon" }
    }
}

/**
 * One cell of the hex layer.
 *
 * The screen draws [corners] as they are. It does not know the grid.
 *
 * @property gridIndex The index of the cell in the layer grid. The same cell always has the same
 *   index. The index has no meaning outside the grid.
 * @property centre The centre of the cell.
 * @property corners The six corners of the cell, in order around it.
 * @property timeByNetType The time on each network type of each SIM in this cell, each pair of SIM
 *   and network type at most once. The time of two SIMs is never added: a phone with two SIMs shows
 *   one entry for each SIM.
 * @since apiLevel 1
 */
public data class HexCell(
    public val gridIndex: Long,
    public val centre: MapPosition,
    public val corners: List<MapPosition>,
    public val timeByNetType: List<NetTypeTime>,
) {
    init {
        require(corners.size == HEX_CORNERS) { "A hex cell has $HEX_CORNERS corners: ${corners.size}" }
        require(timeByNetType.map { it.sim to it.netType }.toSet().size == timeByNetType.size) {
            "Each SIM and network type pair appears once."
        }
    }

    private companion object {
        const val HEX_CORNERS: Int = 6
    }
}

/**
 * The hex layer for a range.
 *
 * @property edgeMetres The edge of each cell in metres, more than 0.
 * @property cells The cells, each cell once, at most [MapPathLimits.MAX_HEXES].
 * @property thinned True when the producer dropped cells to stay inside the limit.
 * @since apiLevel 1
 */
public data class HexLayer(
    public val edgeMetres: Double = MapPathLimits.HEX_EDGE_METRES,
    public val cells: List<HexCell>,
    public val thinned: Boolean = false,
) {
    init {
        require(edgeMetres.isFinite() && edgeMetres > 0.0) { "A cell edge is more than 0 metres: $edgeMetres" }
        require(cells.size <= MapPathLimits.MAX_HEXES) { "A layer has ${MapPathLimits.MAX_HEXES} cells or less." }
        require(cells.map { it.gridIndex }.toSet().size == cells.size) { "Each hex cell appears once." }
    }
}
