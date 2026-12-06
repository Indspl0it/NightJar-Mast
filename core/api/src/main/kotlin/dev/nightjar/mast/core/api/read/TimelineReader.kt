package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.detection.requireKnown
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import nightjar.contract.v1.NetType
import java.time.LocalDate

/**
 * Reads the day timeline for the timeline screen and the timeline strip on the status screen.
 *
 * Days are in the device time zone. Each function emits the current value first, then a new value
 * each time the data changes.
 *
 * @since apiLevel 1
 */
public interface TimelineReader {
    /**
     * Emits the timeline of one day. A day in the future, or a day with no data, emits a timeline
     * with no tracks and no events.
     *
     * @since apiLevel 1
     */
    public fun day(day: LocalDate): Flow<TimelineDay>

    /**
     * Emits one mark for each day from [from] to [to], both included, in day order.
     *
     * @throws IllegalArgumentException when the range is not valid (see [ReadLimits.days]).
     * @since apiLevel 1
     */
    public fun marks(from: LocalDate, to: LocalDate): Flow<List<DayMark>>

    /**
     * The first day on which the app was on this phone, in the device time zone, or null when it is not
     * known. A day before it reads "not installed", not "not monitored".
     *
     * @since apiLevel 1
     */
    public fun installedDay(): Flow<LocalDate?> = flowOf(null)
}

/**
 * One tower that a SIM used for a span of time.
 *
 * @property tower The tower.
 * @property span The time span.
 * @since apiLevel 1
 */
public data class TowerVisit(
    public val tower: TowerRef,
    public val span: TimeSpan,
)

/**
 * The network types and towers of one SIM on one day.
 *
 * @property sim The SIM. It cannot be [SimSlot.DEVICE].
 * @property carrierName The name of the carrier, or null when not known.
 * @property segments The network type segments, in time order, with no overlap.
 * @property towers The towers that the SIM used, in time order, with no overlap.
 * @property notEncrypted The spans in which the modem reported the connection as not encrypted, in
 *   time order, with no overlap. Empty when there were none or when the phone does not report it.
 * @property encryptionSeen True when the modem reported the encryption state (on or off) for some
 *   time of the day. False means [notEncrypted] carries no information.
 * @since apiLevel 1
 */
public data class SimTrack(
    public val sim: SimSlot,
    public val carrierName: String? = null,
    public val segments: List<NetSegment>,
    public val towers: List<TowerVisit>,
    public val notEncrypted: List<TimeSpan> = emptyList(),
    public val encryptionSeen: Boolean = false,
) {
    init {
        require(!sim.isDevice) { "A track belongs to one SIM." }
        requireOrdered(segments.map { it.span }, "Network type segments")
        requireOrdered(towers.map { it.span }, "Tower visits")
        requireOrdered(notEncrypted, "Not-encrypted spans")
        require(notEncrypted.isEmpty() || encryptionSeen) { "A not-encrypted span means the state was seen." }
    }
}

/**
 * The kinds of event on the timeline.
 *
 * @since apiLevel 1
 */
public enum class TimelineEventKind {
    /** An incident started. */
    INCIDENT,

    /** The SIM moved to another tower. */
    TOWER_CHANGE,

    /** The SIM moved to another network type. */
    NETWORK_CHANGE,

    /**
     * The phone arrived in a new place: service came back in another country, or far from the last
     * position, after a long time without service.
     */
    ARRIVAL,

    /** NightJar changed a setting on the phone. The journal is the source. */
    NIGHTJAR_CHANGE,

    /** The SIM lost service: it went from registered to no service. */
    SERVICE_LOST,

    /** The modem restarted. It belongs to the phone, not to one SIM. */
    MODEM_RESTART,

    /** The app could not see the modem for a span. The event marks where the span starts. */
    GAP,
}

/**
 * One event on the timeline.
 *
 * @property atMs When the event happened, in UTC epoch milliseconds.
 * @property kind The kind of event.
 * @property sim The SIM, or [SimSlot.DEVICE] for a device-wide incident.
 * @property incidentId The incident. Set only for [TimelineEventKind.INCIDENT].
 * @property incidentType The incident type. Set only for [TimelineEventKind.INCIDENT].
 * @property verdict The verdict of the incident. Set only for [TimelineEventKind.INCIDENT].
 * @property tower The new tower. Set only for [TimelineEventKind.TOWER_CHANGE].
 * @property fromNetType The network type before the change. Set only for
 *   [TimelineEventKind.NETWORK_CHANGE].
 * @property toNetType The network type after the change. Set only for
 *   [TimelineEventKind.NETWORK_CHANGE].
 * @property protectedByAction True when the app took a protective action for the incident. Only an
 *   incident event can be true.
 * @property arrivalMcc The mobile country code after the arrival. Set only for
 *   [TimelineEventKind.ARRIVAL].
 * @property arrivalPlace The country or city of the arrival, or null when the phone does not know
 *   it. The screen then shows the mobile country code. It never holds a position. Only for
 *   [TimelineEventKind.ARRIVAL].
 * @property change The change that NightJar made. Set only for [TimelineEventKind.NIGHTJAR_CHANGE].
 *   Its time is [atMs]. Its SIM is [sim], with [SimSlot.DEVICE] for all SIMs.
 * @property gapEndMs When the gap ended, in UTC epoch milliseconds, or null when the gap is not over.
 *   Set only for [TimelineEventKind.GAP]. A gap is device-wide.
 * @since apiLevel 1
 */
public data class TimelineEvent(
    public val atMs: Long,
    public val kind: TimelineEventKind,
    public val sim: SimSlot,
    public val incidentId: IncidentId? = null,
    public val incidentType: IncidentType? = null,
    public val verdict: Verdict? = null,
    public val tower: TowerRef? = null,
    public val fromNetType: NetType? = null,
    public val toNetType: NetType? = null,
    public val protectedByAction: Boolean = false,
    public val arrivalMcc: String? = null,
    public val arrivalPlace: String? = null,
    public val change: ChangeEntry? = null,
    public val gapEndMs: Long? = null,
) {
    init {
        require(atMs >= 0) { "An event time cannot be negative: $atMs" }
        requireKnown(fromNetType, "network type")
        requireKnown(toNetType, "network type")
        val isIncident = kind == TimelineEventKind.INCIDENT
        require(isIncident || !protectedByAction) { "Only an incident event has a protective action." }
        require(isIncident == (incidentId != null)) { "Only an incident event has an incident ID." }
        require(isIncident == (incidentType != null)) { "Only an incident event has an incident type." }
        require(isIncident == (verdict != null)) { "Only an incident event has a verdict." }
        val isDeviceLevel = isIncident || kind == TimelineEventKind.ARRIVAL ||
            kind == TimelineEventKind.NIGHTJAR_CHANGE || kind == TimelineEventKind.GAP ||
            kind == TimelineEventKind.MODEM_RESTART
        require(isDeviceLevel || !sim.isDevice) { "A tower or network change belongs to one SIM." }
        require(kind != TimelineEventKind.MODEM_RESTART || sim.isDevice) { "A modem restart is device-wide." }
        require((kind == TimelineEventKind.TOWER_CHANGE) == (tower != null)) {
            "Only a tower change has a tower."
        }
        val isNetworkChange = kind == TimelineEventKind.NETWORK_CHANGE
        require(isNetworkChange == (fromNetType != null) && isNetworkChange == (toNetType != null)) {
            "Only a network change has network types."
        }
        val isArrival = kind == TimelineEventKind.ARRIVAL
        require(isArrival == (arrivalMcc != null)) { "Only an arrival has a mobile country code." }
        require(isArrival || arrivalPlace == null) { "Only an arrival has a place." }
        require((kind == TimelineEventKind.NIGHTJAR_CHANGE) == (change != null)) {
            "Only a NightJar change event has a change."
        }
        require(change == null || change.atMs == atMs) { "The change time must match the event time." }
        require(change == null || (change.sim ?: SimSlot.DEVICE) == sim) {
            "The change SIM must match the event SIM."
        }
        require(kind == TimelineEventKind.GAP || gapEndMs == null) { "Only a gap has a gap end." }
        require(gapEndMs == null || gapEndMs >= atMs) { "A gap cannot end before it starts." }
        require(kind != TimelineEventKind.GAP || sim.isDevice) { "A gap is device-wide." }
    }
}

/**
 * The timeline of one day.
 *
 * @property day The day, in the device time zone.
 * @property tracks One track for each SIM, each SIM at most once.
 * @property events The events of the day, in time order.
 * @property blindSpans The spans when the app could not see the modem, in time order, with no
 *   overlap. The screen shows these, so that a quiet span is not taken as a safe span.
 * @property readFailed True when the first read of this day failed. The day then has no tracks and no
 *   events, and that does not mean that nothing happened: the screen shows the day as not read, or
 *   shows "not available" when no day of the range was read. The next change of the data reads the
 *   day again.
 * @since apiLevel 1
 */
public data class TimelineDay(
    public val day: LocalDate,
    public val tracks: List<SimTrack>,
    public val events: List<TimelineEvent>,
    public val blindSpans: List<TimeSpan> = emptyList(),
    public val readFailed: Boolean = false,
) {
    init {
        require(!readFailed || (tracks.isEmpty() && events.isEmpty() && blindSpans.isEmpty())) {
            "A day that was not read has no tracks, events or blind spans."
        }
        require(tracks.map { it.sim }.toSet().size == tracks.size) { "Each SIM has one track." }
        events.zipWithNext().forEach { (a, b) ->
            require(b.atMs >= a.atMs) { "Events must be in time order." }
        }
        requireOrdered(blindSpans, "Blind spans")
    }

    /**
     * The number of incidents on this day with [verdict].
     *
     * @since apiLevel 1
     */
    public fun incidentCount(verdict: Verdict): Int =
        events.count { it.kind == TimelineEventKind.INCIDENT && it.verdict == verdict }
}

/**
 * The mark of one day in a day strip or calendar.
 *
 * @property day The day.
 * @property verdict The strongest incident verdict of the day, or null when the day had no incident.
 * @property monitored True when the app could see the modem for some of the day. A day with no
 *   incident and no monitoring is not a safe day.
 * @since apiLevel 1
 */
public data class DayMark(
    public val day: LocalDate,
    public val verdict: Verdict? = null,
    public val monitored: Boolean,
) {
    init {
        require(monitored || verdict == null) { "A day with no monitoring has no incident." }
    }
}
