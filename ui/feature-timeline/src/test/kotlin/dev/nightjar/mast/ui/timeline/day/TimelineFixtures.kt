package dev.nightjar.mast.ui.timeline.day

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeOutcome
import dev.nightjar.mast.core.api.read.ChangeSource
import dev.nightjar.mast.core.api.read.NetSegment
import dev.nightjar.mast.core.api.read.SimTrack
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.TimelineEvent
import dev.nightjar.mast.core.api.read.TimelineEventKind
import dev.nightjar.mast.core.api.read.TowerRef
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.timeline.day.vm.TimelineClock
import nightjar.contract.v1.NetType
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** Fixed data for the timeline tests. The clock is Saturday 2026-11-21 15:00 UTC. */
internal object TimelineFixtures {
    const val NOW = 1_795_273_200_000L
    const val DAY_START = 1_795_219_200_000L
    const val MINUTE = 60_000L
    const val HOUR = 60 * MINUTE
    const val DAY = 24 * HOUR
    val TODAY: LocalDate = LocalDate.of(2026, 11, 21)
    val SIM0 = SimSlot(0)
    val SIM1 = SimSlot(1)

    val clock = object : TimelineClock {
        override fun nowMillis(): Long = NOW

        override fun zone(): ZoneId = ZoneOffset.UTC
    }

    val homeCell = TowerRef("lte:001-01:1:1", NetType.NET_TYPE_LTE, placeName = "Home", state = TowerState.KNOWN)
    val newCell = TowerRef("gsm:001-01:1:2", NetType.NET_TYPE_GSM, placeName = "River Road", state = TowerState.NEW)

    /** Midnight of [day] in UTC. */
    fun startOf(day: LocalDate): Long = DAY_START + (day.toEpochDay() - TODAY.toEpochDay()) * DAY

    fun incident(
        at: Long,
        id: Long,
        verdict: Verdict,
        type: IncidentType = IncidentType.FORCED_2G,
        sim: SimSlot = SIM0,
        blocked: Boolean = false,
    ) = TimelineEvent(
        atMs = at,
        kind = TimelineEventKind.INCIDENT,
        sim = sim,
        incidentId = IncidentId(id),
        incidentType = type,
        verdict = verdict,
        protectedByAction = blocked,
    )

    fun networkChange(at: Long, from: NetType, to: NetType, sim: SimSlot = SIM0) = TimelineEvent(
        atMs = at,
        kind = TimelineEventKind.NETWORK_CHANGE,
        sim = sim,
        fromNetType = from,
        toNetType = to,
    )

    fun cellChange(at: Long, tower: TowerRef = homeCell, sim: SimSlot = SIM0) = TimelineEvent(
        atMs = at,
        kind = TimelineEventKind.TOWER_CHANGE,
        sim = sim,
        tower = tower,
    )

    fun nightJarChange(at: Long, featureId: String = "block_2g", sim: SimSlot = SimSlot.DEVICE) = TimelineEvent(
        atMs = at,
        kind = TimelineEventKind.NIGHTJAR_CHANGE,
        sim = sim,
        change = ChangeEntry(
            atMs = at,
            featureId = featureId,
            sim = if (sim.isDevice) null else sim,
            toValue = "on",
            source = ChangeSource.YOU,
            outcome = ChangeOutcome.READ_BACK,
            readbackMs = at + 1_000L,
        ),
    )

    fun arrival(at: Long, mcc: String = "424", place: String? = "United Arab Emirates") = TimelineEvent(
        atMs = at,
        kind = TimelineEventKind.ARRIVAL,
        sim = SimSlot.DEVICE,
        arrivalMcc = mcc,
        arrivalPlace = place,
    )

    fun track(
        sim: SimSlot,
        carrier: String?,
        vararg segments: Triple<Long, Long, NetType>,
    ) = SimTrack(
        sim = sim,
        carrierName = carrier,
        segments = segments.map { (start, end, type) -> NetSegment(TimeSpan(start, end), type) },
        towers = emptyList(),
    )

    /** One SIM on 4G from midnight to [until]. */
    fun fourG(sim: SimSlot = SIM0, carrier: String? = "Test Net", from: Long = DAY_START, until: Long = NOW) =
        track(sim, carrier, Triple(from, until, NetType.NET_TYPE_LTE))

    fun day(
        day: LocalDate = TODAY,
        tracks: List<SimTrack> = listOf(fourG()),
        events: List<TimelineEvent> = emptyList(),
        blind: List<TimeSpan> = emptyList(),
    ) = TimelineDay(day, tracks, events.sortedBy { it.atMs }, blind)
}
