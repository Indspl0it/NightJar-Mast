package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.requireKnown
import dev.nightjar.mast.core.api.model.entity.TowerRecord
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import nightjar.contract.v1.NetType

/**
 * Reads towers and their trust checks for the tower and map screens.
 *
 * All tower data comes from the phone's own history. The reader makes no network lookups.
 *
 * @since apiLevel 1
 */
public interface TowerReader {
    /**
     * Emits one tower, or null when [cellKey] is not a canonical cell key (see
     * [CellKeys.isValid]) or the phone never saw that tower. A non-canonical key emits null and
     * never throws. A non-null value has `tower.cellKey` equal to [cellKey].
     *
     * @since apiLevel 1
     */
    public fun tower(cellKey: String): Flow<TowerDetail?>

    /**
     * Emits the towers that the phone used in [span] and that match [filter], at most
     * [ReadLimits.MAX_ITEMS] of them, the most recently used first.
     *
     * @since apiLevel 1
     */
    public fun towers(filter: TowerFilter, span: TimeSpan): Flow<List<MapTower>>
}

/**
 * The tower filters of the map screen.
 *
 * @since apiLevel 1
 */
public enum class TowerFilter {
    /** All towers. */
    ALL,

    /** Towers that the phone saw for the first time. */
    NEW,

    /** Towers that are linked to an incident. */
    ALERTS,
}

/**
 * One tower on the map.
 *
 * @property tower The tower.
 * @property lat The latitude to draw, or null when the phone has no position for the tower.
 * @property lon The longitude to draw, or null when the phone has no position for the tower.
 * @property rangeM The estimated range in metres, or null when not known.
 * @property linkedToIncident True when the tower is linked to an incident.
 * @property positionSource Where [lat] and [lon] come from, or null when there is no position.
 * @property positionUncertaintyM The radius in metres around the position where the tower can be, or
 *   null when there is no position. For an estimate this is the ring that the map draws.
 * @property sim The SIM that first used the tower in the span, or null when not known.
 * @property band The band of the tower as the radio reported it (for example "B3" or "n78"), or null.
 * @property seenFromMs When the phone first used the tower in the span, in UTC epoch milliseconds, or null.
 * @property seenToMs When the phone last used the tower, or null when not known.
 * @property trustReason Why [TowerRef.state] has its value, or null when not known.
 * @property incidentType The type of the incident that is linked to the tower, or null.
 * @since apiLevel 1
 */
public data class MapTower(
    public val tower: TowerRef,
    public val lat: Double? = null,
    public val lon: Double? = null,
    public val rangeM: Int? = null,
    public val linkedToIncident: Boolean = false,
    public val positionSource: PositionSource? = null,
    public val positionUncertaintyM: Int? = null,
    public val sim: SimSlot? = null,
    public val band: String? = null,
    public val seenFromMs: Long? = null,
    public val seenToMs: Long? = null,
    public val trustReason: TrustReason? = null,
    public val incidentType: IncidentType? = null,
) {
    init {
        require((lat == null) == (lon == null)) { "A position needs both latitude and longitude." }
        require(lat == null || lat in -90.0..90.0) { "A latitude is from -90 to 90: $lat" }
        require(lon == null || lon in -180.0..180.0) { "A longitude is from -180 to 180: $lon" }
        require(rangeM == null || rangeM >= 0) { "A range cannot be negative: $rangeM" }
        require(positionUncertaintyM == null || positionUncertaintyM >= 0) {
            "An uncertainty cannot be negative: $positionUncertaintyM"
        }
    }

    /** True when the position is an estimate that the map must not present as known. */
    public val positionIsEstimate: Boolean
        get() = positionSource != null && positionSource != PositionSource.DATABASE
}

/**
 * Why a tower has its [TowerRef.state]. Screens map each reason to a short phrase.
 *
 * @since apiLevel 1
 */
public enum class TrustReason {
    /** The user marked the tower as trusted. */
    USER_TRUSTED,

    /** The user marked the tower as untrusted. */
    USER_UNTRUSTED,

    /** The signals of the incidents that name the tower make Threat-level evidence on this tower. */
    LINKED_INCIDENT,

    /** The signals of the incidents that name the tower make Suspicious-level evidence on this tower. */
    SUSPECT_EVIDENCE,

    /** The app marked the tower as untrusted earlier. The mark stays until the user removes it. */
    APP_UNTRUSTED,

    /** The phone saw the tower on several separate calendar days. */
    FAMILIAR,

    /** The phone saw the tower on fewer calendar days than it needs to know the tower. */
    NEW_CELL,

    /** The phone has no sighting of the tower. */
    NOT_SEEN,
}

/**
 * Where the drawn position of a tower comes from.
 *
 * @since apiLevel 1
 */
public enum class PositionSource {
    /** The position in the downloaded cell data. */
    DATABASE,

    /** An estimate from the signal timing (timing advance) and the first position fix. */
    TIMING,

    /** An estimate from the signal strength and the first position fix. */
    SIGNAL,

    /** No timing or signal: a default distance from the first position fix. */
    DEFAULT,
}

/**
 * The trust checks of one tower.
 *
 * @since apiLevel 1
 */
public enum class TrustCheckKind {
    /** Did the phone see the tower here before? */
    SEEN_BEFORE,

    /** Does the distance from the signal timing match the distance that the tower claims? */
    DISTANCE,

    /** Is the band usual for the carrier? */
    BAND,

    /** Does the tower advertise neighbour towers? */
    NEIGHBOURS,

    /** Does the tower offer encryption? */
    ENCRYPTION,
}

/**
 * The result of one check.
 *
 * @since apiLevel 1
 */
public enum class CheckResult {
    /** The check passed. */
    PASS,

    /** The check failed. */
    FAIL,

    /** The app could not do the check, for example because a data source is not available. */
    NOT_CHECKED,

    /**
     * The phone cannot show the value that the check needs. This is a limit of the phone, not a
     * fault of the tower: for example, the cipher of a 5G connection is visible only in modem logs.
     * Neutral: it never counts as a failure.
     */
    UNAVAILABLE,

    /**
     * Seen before: the phone saw the tower for the first time today, so it has no earlier history to
     * compare with. Neutral: it is neither a pass nor a failure.
     */
    FIRST_SEEN_TODAY,
}

/**
 * The result of one trust check.
 *
 * @property kind The check.
 * @property result The result.
 * @since apiLevel 1
 */
public data class TrustCheck(
    public val kind: TrustCheckKind,
    public val result: CheckResult,
)

/**
 * One span of time when a SIM used a tower.
 *
 * @property sim The SIM. It cannot be [SimSlot.DEVICE].
 * @property span The time span.
 * @property netType The network type in that span.
 * @since apiLevel 1
 */
public data class TowerUse(
    public val sim: SimSlot,
    public val span: TimeSpan,
    public val netType: NetType,
) {
    init {
        require(!sim.isDevice) { "A tower use belongs to one SIM." }
        requireKnown(netType, "network type")
    }
}

/**
 * Everything that the tower screen shows for one tower.
 *
 * @property tower The tower.
 * @property record The stored tower record, or null when the store has no record yet.
 * @property checks The trust checks, each check at most once.
 * @property linkedIncidents The incidents that involve this tower, newest first.
 * @property uses The spans when a SIM used this tower, in time order.
 * @property measuredDistanceM The distance from the signal timing (timing advance) in metres, or null
 *   when the radio gave no usable timing for this cell.
 * @property claimedDistanceM The distance in metres from the phone position fix to the position of the
 *   tower in the downloaded cell data, or null when the phone has no fix or the data has no position.
 * @property positionUncertaintyM The radius of the uncertainty circle around the tower position in
 *   metres, or null when the tower has no position. The screen shows it as "position +/- n km".
 * @property position The position to draw, or null when the phone has none. This is not the
 *   position in [record]: that one is where the phone was while the tower served it.
 * @property positionSource Where [position] comes from, or null when there is none.
 * @property trustReason Why the tower has its trust, or null when not known.
 * @property incidentType The type of the newest incident that names the tower, or null.
 * @property band The band as the radio reported it, or null.
 * @property arfcn The channel number from the newest stored sample of the cell, or null when not known.
 * @property pci The physical cell identity from the newest stored sample of the cell, or null when not known.
 * @property neighbourCount The most neighbour cells that one stored measurement report listed with
 *   this cell as the serving cell, near the end of the last use. The reports come from Android's cell
 *   info and from modem logs. 0 when the phone stored samples of the cell in that time but no report
 *   listed a neighbour. Null when nothing of that time is stored.
 * @property seenDays The number of distinct calendar days on which the phone saw the tower, with or
 *   without a position fix, or null when not known.
 * @property stateAreaKey The area where the app marked the tower as untrusted, or null when the app
 *   made no mark or knew no area then.
 * @since apiLevel 1
 */
public data class TowerDetail(
    public val tower: TowerRef,
    public val record: TowerRecord? = null,
    public val checks: List<TrustCheck>,
    public val linkedIncidents: List<IncidentId> = emptyList(),
    public val uses: List<TowerUse> = emptyList(),
    public val measuredDistanceM: Int? = null,
    public val claimedDistanceM: Int? = null,
    public val positionUncertaintyM: Int? = null,
    public val position: MapPosition? = null,
    public val positionSource: PositionSource? = null,
    public val trustReason: TrustReason? = null,
    public val incidentType: IncidentType? = null,
    public val band: String? = null,
    public val arfcn: Int? = null,
    public val pci: Int? = null,
    public val neighbourCount: Int? = null,
    public val seenDays: Int? = null,
    public val stateAreaKey: AreaKey? = null,
) {
    init {
        require(checks.map { it.kind }.toSet().size == checks.size) { "Each check appears once." }
        require(neighbourCount == null || neighbourCount >= 0) { "A count cannot be negative." }
        require(seenDays == null || seenDays >= 0) { "A count of days cannot be negative." }
        require(linkedIncidents.toSet().size == linkedIncidents.size) { "Each incident appears once." }
        uses.zipWithNext().forEach { (a, b) ->
            require(b.span.startMs >= a.span.startMs) { "Tower uses must be in time order." }
        }
        require(measuredDistanceM == null || measuredDistanceM >= 0) { "A distance cannot be negative." }
        require(claimedDistanceM == null || claimedDistanceM >= 0) { "A distance cannot be negative." }
        require(positionUncertaintyM == null || positionUncertaintyM >= 0) { "An uncertainty cannot be negative." }
    }

    /**
     * The number of checks that failed.
     *
     * @since apiLevel 1
     */
    public val failedChecks: Int
        get() = checks.count { it.result == CheckResult.FAIL }
}
