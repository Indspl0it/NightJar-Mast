package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.TimeSpan
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * An in-memory [IncidentReader].
 *
 * Lists are newest first by wall-clock start. Incidents with the same start are ordered by ID,
 * the highest first, so the order is stable. Each flow emits again only when its own value
 * changes. A bad limit throws at the call, before a flow exists.
 */
public class FakeIncidentReader(
    incidents: List<Incident> = emptyList(),
) : IncidentReader {
    private val state = MutableStateFlow(toMap(incidents))

    /** The stored incidents, newest first. */
    public val all: List<Incident>
        get() = sorted(state.value.values)

    override fun incident(id: IncidentId): Flow<Incident?> =
        state.map { it[id] }.distinctUntilChanged()

    override fun incidents(span: TimeSpan): Flow<List<Incident>> =
        state.map { map ->
            sorted(map.values.filter { it.startEpochMs in span }).take(ReadLimits.MAX_ITEMS)
        }.distinctUntilChanged()

    override fun recent(limit: Int): Flow<List<Incident>> {
        val count = ReadLimits.items(limit)
        return state.map { sorted(it.values).take(count) }.distinctUntilChanged()
    }

    /** Adds [incident], or replaces the stored incident with the same ID. */
    public fun upsert(incident: Incident) {
        state.update { it + (incident.id to incident) }
    }

    /** Removes the incident with [id]. Removing an unknown ID changes nothing. */
    public fun remove(id: IncidentId) {
        state.update { it - id }
    }

    /**
     * Replaces all incidents.
     *
     * @throws IllegalArgumentException when two incidents have the same ID.
     */
    public fun setIncidents(incidents: List<Incident>) {
        state.value = toMap(incidents)
    }

    public companion object {
        /**
         * A reader seeded with the four design incidents: the 14:02 attack, the 11:40 paging burst and
         * two earlier ones.
         */
        public fun seeded(): FakeIncidentReader = FakeIncidentReader(DesignSeed.incidents())

        private fun toMap(incidents: List<Incident>): Map<IncidentId, Incident> {
            val map = incidents.associateBy { it.id }
            require(map.size == incidents.size) { "Each incident ID appears once." }
            return map
        }

        private fun sorted(incidents: Collection<Incident>): List<Incident> =
            incidents.sortedWith(compareByDescending<Incident> { it.startEpochMs }.thenByDescending { it.id.value })
    }
}
