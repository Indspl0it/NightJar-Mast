package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.read.MapTower
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TowerDetail
import dev.nightjar.mast.core.api.read.TowerFilter
import dev.nightjar.mast.core.api.read.TowerReader
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * An in-memory [TowerReader].
 *
 * Each tower is stored as a pair of its map entry and its tower screen detail, with the same cell
 * key. The towers that the phone "used in a span" are the towers with a [TowerDetail.uses] span
 * that overlaps it. They are listed by their latest use in the span, the latest first, then by
 * cell key. The filters work as follows:
 * - [TowerFilter.ALL]: every used tower.
 * - [TowerFilter.NEW]: towers with state [TowerState.NEW], or with a first sighting in the span.
 * - [TowerFilter.ALERTS]: towers linked to an incident.
 *
 * [tower] with a key that is not canonical emits null and never throws.
 */
public class FakeTowerReader(
    towers: List<Pair<MapTower, TowerDetail>> = emptyList(),
) : TowerReader {
    private val state = MutableStateFlow(toMap(towers))

    override fun tower(cellKey: String): Flow<TowerDetail?> {
        if (!CellKeys.isValid(cellKey)) return flowOf(null)
        return state.map { it[cellKey]?.second }.distinctUntilChanged()
    }

    override fun towers(filter: TowerFilter, span: TimeSpan): Flow<List<MapTower>> =
        state.map { map ->
            map.values
                .mapNotNull { (mapTower, detail) ->
                    val lastUse = detail.uses
                        .filter { it.span.overlaps(span) }
                        .maxOfOrNull { minOf(it.span.endMs, span.endMs) }
                    if (lastUse == null || !matches(filter, mapTower, detail, span)) null else Used(mapTower, lastUse)
                }
                .sortedWith(compareByDescending<Used> { it.lastUseMs }.thenBy { it.tower.tower.cellKey })
                .take(ReadLimits.MAX_ITEMS)
                .map { it.tower }
        }.distinctUntilChanged()

    /**
     * Adds one tower, or replaces the stored tower with the same cell key.
     *
     * @throws IllegalArgumentException when [map] and [detail] have different towers.
     */
    public fun setTower(map: MapTower, detail: TowerDetail) {
        checkPair(map, detail)
        state.update { it + (detail.tower.cellKey to (map to detail)) }
    }

    /** Removes the tower with [cellKey]. Removing an unknown key changes nothing. */
    public fun removeTower(cellKey: String) {
        state.update { it - cellKey }
    }

    private data class Used(val tower: MapTower, val lastUseMs: Long)

    public companion object {
        /** A reader seeded with the design towers: the untrusted 2G tower of the attack and the towers of both SIMs. */
        public fun seeded(): FakeTowerReader = FakeTowerReader(DesignSeed.towers())

        private fun checkPair(map: MapTower, detail: TowerDetail) {
            require(map.tower == detail.tower) { "The map entry and the detail must have the same tower." }
        }

        private fun toMap(towers: List<Pair<MapTower, TowerDetail>>): Map<String, Pair<MapTower, TowerDetail>> {
            towers.forEach { (map, detail) -> checkPair(map, detail) }
            val map = towers.associateBy { it.second.tower.cellKey }
            require(map.size == towers.size) { "Each cell key appears once." }
            return map
        }

        private fun matches(filter: TowerFilter, map: MapTower, detail: TowerDetail, span: TimeSpan): Boolean =
            when (filter) {
                TowerFilter.ALL -> true
                TowerFilter.NEW -> detail.tower.state == TowerState.NEW ||
                    detail.record?.firstSeenMs?.let { it in span } == true
                TowerFilter.ALERTS -> map.linkedToIncident || detail.linkedIncidents.isNotEmpty()
            }
    }
}
