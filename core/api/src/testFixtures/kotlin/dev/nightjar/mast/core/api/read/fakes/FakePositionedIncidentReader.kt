package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.read.PositionedIncident
import dev.nightjar.mast.core.api.read.PositionedIncidentReader
import dev.nightjar.mast.core.api.read.PositionedIncidents
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.TimeSpan
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * An in-memory [PositionedIncidentReader]. A read keeps the incidents that started inside the span,
 * newest first, and leaves out the ones over [ReadLimits.MAX_ITEMS] (counted in `dropped`).
 */
public class FakePositionedIncidentReader(
    incidents: List<PositionedIncident> = emptyList(),
    withoutPosition: Int = 0,
) : PositionedIncidentReader {
    private val state = MutableStateFlow(incidents to withoutPosition)

    override fun incidents(span: TimeSpan): Flow<PositionedIncidents> = state.map { (all, without) ->
        val inside = all.filter { it.openedMs in span }
            .sortedWith(compareByDescending<PositionedIncident> { it.openedMs }.thenByDescending { it.incidentId })
        val kept = inside.take(ReadLimits.MAX_ITEMS)
        PositionedIncidents(kept, withoutPosition = without, dropped = inside.size - kept.size)
    }.distinctUntilChanged()

    /** Replaces the incidents and the count of incidents without a position. */
    public fun set(incidents: List<PositionedIncident>, withoutPosition: Int = 0) {
        state.update { incidents to withoutPosition }
    }
}
