package dev.nightjar.mast.app.wiring.recorder2

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentUpdate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Incident changes made from the lists of open incidents, for a build that has the incident store
 * but no incident change stream.
 *
 * - Like the change stream, nothing is replayed: the first list only sets what is known.
 * - An incident that is new in a later list is [IncidentChange.OPENED].
 * - An incident that is in both lists and changed is [IncidentChange.UPDATED], with its verdict in
 *   the list before as the previous verdict.
 * - An incident that left the list closed. The list does not hold the closed incident, so no
 *   change is given for it.
 * - An incident in the list that is not open is not part of the open set, and is skipped.
 * - When an ID is in one list twice, the last one counts.
 */
internal object OpenIncidentUpdates {
    fun from(open: Flow<List<Incident>>): Flow<IncidentUpdate> = flow {
        var known: Map<IncidentId, Incident>? = null
        open.collect { list ->
            val current = LinkedHashMap<IncidentId, Incident>()
            for (incident in list) {
                if (incident.open) current[incident.id] = incident
            }
            val before = known
            known = current
            if (before == null) return@collect
            for (incident in current.values) {
                val previous = before[incident.id]
                when {
                    previous == null -> emit(IncidentUpdate(incident, IncidentChange.OPENED))
                    previous != incident -> emit(IncidentUpdate(incident, IncidentChange.UPDATED, previous.verdict))
                }
            }
        }
    }
}
