package dev.nightjar.mast.ui.status.vm

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.CheckSummary
import dev.nightjar.mast.core.api.read.Coverage
import dev.nightjar.mast.core.api.read.DayMark
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.core.api.read.MonitoringProblem
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.NetSegment
import dev.nightjar.mast.core.api.read.ProblemAction
import dev.nightjar.mast.core.api.read.ProblemCause
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.core.api.read.RadioLiveFeed
import dev.nightjar.mast.core.api.read.SimStatus
import dev.nightjar.mast.core.api.read.SimTrack
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.StatusSummary
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.TimelineEvent
import dev.nightjar.mast.core.api.read.TimelineEventKind
import dev.nightjar.mast.core.api.read.TimelineReader
import dev.nightjar.mast.core.api.read.VerdictFeed
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import nightjar.contract.v1.NetType

/**
 * Synthetic Status fixtures that follow the design Status screens: SIM 1 pushed from 5G to 2G with
 * encryption off at 14:02, and unusual identity requests on SIM 2. No real identifiers.
 */
internal object StatusFixtures {
    val ZONE: ZoneId = ZoneOffset.UTC
    val TODAY: LocalDate = LocalDate.of(2026, 11, 21)
    val SIM_1 = SimSlot(0)
    val SIM_2 = SimSlot(1)
    val ATTACK = IncidentId(1)
    val IDENTITY = IncidentId(2)
    val TYPE: IncidentType = IncidentType.entries.first()

    fun at(hour: Int, minute: Int): Long = TODAY.atTime(hour, minute).atZone(ZONE).toInstant().toEpochMilli()

    val ATTACK_MS = at(14, 2)
    val NOW_MS = at(14, 10)

    fun sims(encrypted: Boolean? = true) = listOf(
        SimStatus(SIM_1, 1, "Carrier A", NetType.NET_TYPE_NR_NSA, encrypted, inService = true),
        SimStatus(SIM_2, 2, "Carrier B", NetType.NET_TYPE_NR_NSA, encrypted, inService = true),
    )

    private fun rows(state: (CheckKind) -> CheckState): List<CheckSummary> =
        CheckKind.entries.flatMap { kind -> listOf(SIM_1, SIM_2).map { CheckSummary(kind, state(kind), sim = it) } }

    fun attack(): StatusSummary {
        val flagged = listOf(
            CheckSummary(
                CheckKind.ENCRYPTION, CheckState.FLAGGED, Verdict.LIKELY_ATTACK, SIM_1, ATTACK,
                atMs = ATTACK_MS, durationMs = 3 * 60_000L,
            ),
            CheckSummary(
                CheckKind.NETWORK_TYPE, CheckState.FLAGGED, Verdict.LIKELY_ATTACK, SIM_1, ATTACK,
                atMs = ATTACK_MS, fromNetType = NetType.NET_TYPE_NR_NSA, toNetType = NetType.NET_TYPE_GSM,
            ),
            CheckSummary(
                CheckKind.IDENTITY_REQUESTS, CheckState.FLAGGED, Verdict.WORTH_A_LOOK, SIM_2, IDENTITY,
                atMs = at(11, 40),
            ),
        )
        val checks = rows { CheckState.CLEAR }.map { row ->
            flagged.firstOrNull { it.kind == row.kind && it.sim == row.sim } ?: row
        }
        return StatusSummary(
            verdict = Verdict.LIKELY_ATTACK,
            leadIncident = ATTACK,
            protectedByAction = true,
            checks = checks,
            sims = sims(),
            monitoring = MonitoringState.LIVE,
            updatedMs = NOW_MS,
        )
    }

    fun watch(): StatusSummary {
        val base = attack()
        return base.copy(
            verdict = Verdict.WORTH_A_LOOK,
            leadIncident = IDENTITY,
            protectedByAction = false,
            checks = base.checks.map {
                if (it.verdict == Verdict.LIKELY_ATTACK) CheckSummary(it.kind, CheckState.CLEAR, sim = it.sim) else it
            },
        )
    }

    fun allClear() = StatusSummary(
        verdict = null,
        checks = rows { CheckState.CLEAR },
        sims = sims(),
        monitoring = MonitoringState.LIVE,
        updatedMs = at(18, 0),
    )

    fun partlyBlind() = StatusSummary(
        verdict = null,
        checks = rows { if (it == CheckKind.ENCRYPTION) CheckState.NOT_SEEN else CheckState.CLEAR },
        sims = sims(encrypted = null),
        monitoring = MonitoringState.DEGRADED,
        updatedMs = NOW_MS,
    )

    /** The last 7 days of lanes. Only today has a track. */
    fun week(): WeekSummary = StatusRules.week(
        days = (6 downTo 0).map { back ->
            TODAY.minusDays(back.toLong()) to (if (back == 0) day() else null)
        },
        nowMs = NOW_MS,
        today = TODAY,
    )

    fun guard() = GuardLine(
        facts = listOf(GuardFact(GuardFactKind.NETWORK_2G_OFF), GuardFact(GuardFactKind.REQUIRE_ENCRYPTION)),
        applied = 2,
        held = 0,
        failed = 0,
    )

    fun radio(first: SimSlot, second: SimSlot? = null): Map<SimSlot, SimRadio> =
        listOfNotNull(first, second).associateWith { StatusRules.radioOf(live(it), samples(it), NOW_MS) }

    fun healthWith(
        monitoring: MonitoringState = MonitoringState.LIVE,
        modem: SourceState = SourceState.LIVE,
        bridge: SourceState = SourceState.LIVE,
        problems: List<MonitoringProblem> = emptyList(),
    ) = HealthStatus(
        monitoring = monitoring,
        bridge = bridge,
        modemData = modem,
        updatedMs = NOW_MS,
        problems = problems,
    )

    /** The screen state for [summary] with both SIMs reading. */
    fun state(
        summary: StatusSummary,
        health: HealthStatus? = health(),
        off: Set<CheckKind> = emptySet(),
        guard: GuardLine? = guard(),
        radio: Map<SimSlot, SimRadio> = radio(SIM_1, SIM_2),
        lockdown: Boolean = false,
    ): StatusUiState = StatusRules.build(
        summary = summary,
        week = week(),
        health = health,
        radio = radio,
        guard = guard,
        off = off,
        todayDate = TODAY,
        nowMs = NOW_MS,
        lockdown = lockdown,
    )

    /** One SIM only. */
    fun oneSim(): StatusSummary = allClear().let { base ->
        base.copy(
            sims = base.sims.take(1),
            checks = base.checks.filter { it.sim == SIM_1 },
        )
    }

    /** No SIM in the phone. */
    fun noSim(): StatusSummary = allClear().copy(sims = emptyList(), checks = emptyList())

    /** The monitoring did not start: no data from the modem. */
    fun starting(): StatusSummary = allClear().copy(monitoring = MonitoringState.STARTING)

    fun problem(
        cause: ProblemCause,
        action: ProblemAction = ProblemAction.NONE,
        part: MonitoringPart = MonitoringPart.BRIDGE,
    ) =
        MonitoringProblem(part, cause, sinceMs = at(13, 0), action = action)

    fun day(): TimelineDay = TimelineDay(
        day = TODAY,
        tracks = listOf(
            SimTrack(
                SIM_1,
                "Carrier A",
                listOf(
                    NetSegment(TimeSpan(at(0, 0), at(14, 2)), NetType.NET_TYPE_NR_NSA),
                    NetSegment(TimeSpan(at(14, 2), at(14, 5)), NetType.NET_TYPE_GSM),
                    NetSegment(TimeSpan(at(14, 5), NOW_MS), NetType.NET_TYPE_NR_NSA),
                ),
                emptyList(),
            ),
            SimTrack(
                SIM_2,
                "Carrier B",
                listOf(NetSegment(TimeSpan(at(0, 0), NOW_MS), NetType.NET_TYPE_NR_NSA)),
                emptyList(),
            ),
        ),
        events = listOf(
            TimelineEvent(
                at(11, 40), TimelineEventKind.INCIDENT, SIM_2, IDENTITY, TYPE, Verdict.WORTH_A_LOOK,
            ),
            TimelineEvent(
                ATTACK_MS, TimelineEventKind.INCIDENT, SIM_1, ATTACK, TYPE, Verdict.LIKELY_ATTACK,
                protectedByAction = true,
            ),
        ),
    )

    fun marks(): List<DayMark> = (13 downTo 0).map { back ->
        val date = TODAY.minusDays(back.toLong())
        DayMark(date, verdict = if (back == 0) Verdict.LIKELY_ATTACK else null, monitored = back < 12)
    }

    fun health() = HealthStatus(
        monitoring = MonitoringState.LIVE,
        bridge = SourceState.LIVE,
        modemData = SourceState.LIVE,
        updatedMs = NOW_MS,
    )

    fun samples(sim: SimSlot): List<CellSample> = (0 until 60).map { minute ->
        CellSample(
            tsMs = NOW_MS - (60 - minute) * 60_000L,
            sim = sim,
            netType = NetType.NET_TYPE_NR_NSA,
            rsrp = -95.0 + (minute % 7),
            screenOn = true,
        )
    }

    fun live(sim: SimSlot) = RadioLive(sim = sim, subId = sim.index + 1, carrierName = "Carrier A", updatedMs = NOW_MS)
}

internal class TestVerdictFeed(initial: StatusSummary) : VerdictFeed {
    val state = MutableStateFlow(initial)
    override fun status(): Flow<StatusSummary> = state
}

internal class TestTimelineReader(private val day: TimelineDay, private val marks: List<DayMark>) : TimelineReader {
    override fun day(day: LocalDate): Flow<TimelineDay> = flowOf(this.day)
    override fun marks(from: LocalDate, to: LocalDate): Flow<List<DayMark>> = flowOf(marks)
}

internal class TestHealthFeed(private val status: HealthStatus) : HealthFeed {
    override fun health(): Flow<HealthStatus> = flowOf(status)
    override fun coverage(from: LocalDate, to: LocalDate): Flow<Coverage> = flowOf(Coverage(from, to, 0L, emptyList(), 0L, 0L))
}

internal class TestRadioFeed(live: Map<SimSlot, RadioLive>, private val samples: List<CellSample>) : RadioLiveFeed {
    val liveState = MutableStateFlow(live)
    override fun live(sim: SimSlot): Flow<RadioLive> =
        liveState.map { it[sim] ?: RadioLive(sim = sim, updatedMs = StatusFixtures.NOW_MS, stale = true) }
    /** How many times a screen asked for the history. */
    var historyReads: Int = 0
        private set

    override fun signalHistory(sim: SimSlot, span: TimeSpan): Flow<List<CellSample>> {
        historyReads++
        return flowOf(samples.filter { it.sim == sim && it.tsMs in span })
    }
}
