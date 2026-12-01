package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import kotlinx.coroutines.flow.Flow

/**
 * Reads stored incidents for the incident, evidence, timeline and week screens.
 *
 * Each function emits the current value first, then a new value each time the stored data changes.
 * Times on the screens come from [Incident.startEpochMs] and [Incident.endEpochMs].
 *
 * @since apiLevel 1
 */
public interface IncidentReader {
    /**
     * Emits one incident, or null when no incident has [id] (for example, the user deleted it).
     *
     * @since apiLevel 1
     */
    public fun incident(id: IncidentId): Flow<Incident?>

    /**
     * Emits the incidents whose wall-clock start is in [span], newest first. Emits an empty list
     * when there are none. The list holds at most [ReadLimits.MAX_ITEMS] incidents.
     *
     * @since apiLevel 1
     */
    public fun incidents(span: TimeSpan): Flow<List<Incident>>

    /**
     * Emits the newest incidents, newest first, at most [limit] of them (capped by
     * [ReadLimits.items]).
     *
     * @throws IllegalArgumentException when [limit] is less than 1.
     * @since apiLevel 1
     */
    public fun recent(limit: Int): Flow<List<Incident>>
}
