package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.read.HexCell
import dev.nightjar.mast.core.api.read.HexLayer
import dev.nightjar.mast.core.api.read.MapPath
import dev.nightjar.mast.core.api.read.MapPathLimits
import dev.nightjar.mast.core.api.read.MapPathReader
import dev.nightjar.mast.core.api.read.PathPoint
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * An in-memory [MapPathReader].
 *
 * The fake holds points and hex cells for each SIM, and under the null key for a read with no SIM.
 * A path read keeps the points inside the span and thins them out evenly when there are more than
 * [MapPathLimits.MAX_POINTS]. A hex read ignores the span: hex cells are totals for a range that the
 * fake does not recompute. When [locationAvailable] is false, every path is empty. A read with
 * [SimSlot.DEVICE] throws at the call, before a flow exists.
 */
public class FakeMapPathReader(
    points: Map<SimSlot?, List<PathPoint>> = emptyMap(),
    hexes: Map<SimSlot?, List<HexCell>> = emptyMap(),
    locationAvailable: Boolean = true,
) : MapPathReader {
    private val state = MutableStateFlow(Data(points, hexes, locationAvailable))

    override fun path(span: TimeSpan, sim: SimSlot?): Flow<MapPath> {
        require(sim == null || !sim.isDevice) { "This read needs one SIM slot, not the device." }
        return state.map { data ->
            if (!data.locationAvailable) {
                MapPath(span, emptyList(), locationAvailable = false)
            } else {
                val inside = data.points[sim].orEmpty().filter { it.atMs in span }.sortedBy { it.atMs }
                val thin = inside.size > MapPathLimits.MAX_POINTS
                MapPath(span, if (thin) thinOut(inside) else inside, thinned = thin)
            }
        }.distinctUntilChanged()
    }

    override fun hexes(span: TimeSpan, sim: SimSlot?): Flow<HexLayer> {
        require(sim == null || !sim.isDevice) { "This read needs one SIM slot, not the device." }
        return state.map { data ->
            val cells = data.hexes[sim].orEmpty()
            val thin = cells.size > MapPathLimits.MAX_HEXES
            HexLayer(cells = if (thin) cells.take(MapPathLimits.MAX_HEXES) else cells, thinned = thin)
        }.distinctUntilChanged()
    }

    /** Replaces the points for [sim], or for a read with no SIM when [sim] is null. */
    public fun setPoints(sim: SimSlot?, points: List<PathPoint>) {
        state.update { it.copy(points = it.points + (sim to points)) }
    }

    /** Turns location access on or off. When it is off, every path is empty. */
    public fun setLocationAvailable(available: Boolean) {
        state.update { it.copy(locationAvailable = available) }
    }

    private fun thinOut(points: List<PathPoint>): List<PathPoint> {
        val step = points.size.toDouble() / MapPathLimits.MAX_POINTS
        return (0 until MapPathLimits.MAX_POINTS).map { points[(it * step).toInt()] }
    }

    private data class Data(
        val points: Map<SimSlot?, List<PathPoint>>,
        val hexes: Map<SimSlot?, List<HexCell>>,
        val locationAvailable: Boolean,
    )

    public companion object {
        /** A reader seeded with a short walk for each SIM and the hex cells of a month. */
        public fun seeded(): FakeMapPathReader = FakeMapPathReader(
            points = ReadModelSeed.pathPoints(),
            hexes = mapOf(null to ReadModelSeed.hexCells()),
        )
    }
}
