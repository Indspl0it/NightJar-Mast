package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.detection.Verdict
import kotlinx.coroutines.flow.Flow

/**
 * Reads the incidents of a span that have a place on the earth, for the pins of the Map tab.
 *
 * Positions stay on the phone. The function emits the current value first, then a new value each
 * time the incidents change.
 *
 * @since apiLevel 1
 */
public interface PositionedIncidentReader {

    /**
     * Emits the incidents that started in [span] and that have a position, newest first, at most
     * [ReadLimits.MAX_ITEMS] of them. The position of an incident is the nearest fix of the phone
     * when there is one close in time, else the saved position of its primary cell.
     *
     * @since apiLevel 1
     */
    public fun incidents(span: TimeSpan): Flow<PositionedIncidents>
}

/**
 * Where the position of an incident comes from.
 *
 * @since apiLevel 1
 */
public enum class IncidentPositionSource {
    /** A fix of the phone, taken close to the time when the incident started. */
    PHONE_FIX,

    /** The saved position of the serving cell that the incident names. */
    CELL,
}

/**
 * One incident with a position.
 *
 * @property incidentId The ID of the incident.
 * @property kind The incident type key.
 * @property verdict The verdict of the incident.
 * @property openedMs When the incident started, in UTC epoch milliseconds.
 * @property position Where it happened.
 * @property accuracyM The accuracy of the position in metres, or null when not known.
 * @property source Where the position comes from.
 * @property family The check family of the incident, decided the same way as on the Status screen
 *   (by its strongest finding, then by its type). Null for a note that no family owns, or when the
 *   reader does not know the family; a consumer then falls back to the incident type.
 * @since apiLevel 1
 */
public data class PositionedIncident(
    public val incidentId: Long,
    public val kind: String,
    public val verdict: Verdict,
    public val openedMs: Long,
    public val position: MapPosition,
    public val accuracyM: Int?,
    public val source: IncidentPositionSource,
    public val family: CheckKind? = null,
) {
    init {
        require(openedMs >= 0) { "A time cannot be negative: $openedMs" }
        require(accuracyM == null || accuracyM >= 0) { "An accuracy cannot be negative: $accuracyM" }
    }
}

/**
 * The positioned incidents of a span.
 *
 * @property incidents The incidents with a position, newest first.
 * @property withoutPosition The number of incidents in the span that have no position. The
 *   incident list still shows them.
 * @property dropped The number of older incidents that are left out because of the limit.
 * @since apiLevel 1
 */
public data class PositionedIncidents(
    public val incidents: List<PositionedIncident> = emptyList(),
    public val withoutPosition: Int = 0,
    public val dropped: Int = 0,
) {
    init {
        require(incidents.size <= ReadLimits.MAX_ITEMS) { "A list has ${ReadLimits.MAX_ITEMS} incidents or less." }
        require(withoutPosition >= 0 && dropped >= 0) { "Counts cannot be negative." }
    }
}
