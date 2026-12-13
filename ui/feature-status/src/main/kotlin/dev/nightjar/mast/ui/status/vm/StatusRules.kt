package dev.nightjar.mast.ui.status.vm

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.CheckSummary
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.core.api.read.MonitoringProblem
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.ProblemCause
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.core.api.read.SignalSteps
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.StatusSummary
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.TimelineEventKind
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.component.verdict.SimBar
import java.time.LocalDate
import java.time.ZoneId
import nightjar.contract.v1.NetType

/** The pure rules that turn the read models into [StatusUiState]. No I/O, so tests run it directly. */
object StatusRules {
    /** The 9 check families, in the order of the tile grid. */
    val CHECK_ORDER: List<CheckKind> = CheckKind.entries.toList()

    /** The number of bars of the SIM row chart. Each bar is [BAR_MS] long. */
    const val BAR_COUNT: Int = 30
    const val BAR_MS: Long = 2L * 60_000L

    /**
     * Builds the screen state.
     *
     * @param health the monitoring source. The pill and the hero follow it. When there is no health feed
     *   the monitoring of [summary] stands in.
     * @param radio the latest reading of each SIM.
     * @param guard what is applied now, or null when the journal is not available.
     * @param off the check families whose detectors are all switched off.
     */
    @Suppress("LongParameterList")
    fun build(
        summary: StatusSummary,
        week: WeekSummary,
        health: HealthStatus?,
        radio: Map<SimSlot, SimRadio>,
        guard: GuardLine?,
        off: Set<CheckKind>,
        todayDate: LocalDate,
        nowMs: Long,
        lockdown: Boolean = false,
        modemLogsEncrypted: Boolean = false,
    ): StatusUiState {
        val monitoring = health?.monitoring ?: summary.monitoring
        val starting = monitoring == MonitoringState.STARTING
        val sims = summary.sims.filter { !it.sim.isDevice }.sortedBy { it.sim.index }.map { status ->
            val reading = radio[status.sim]
            SimLine(
                sim = status.sim,
                number = status.sim.index + 1,
                carrier = status.carrierName?.takeIf { it.isNotBlank() },
                netType = chartType(status.netType),
                encrypted = status.encrypted,
                inService = status.inService,
                subId = status.subId,
                dbm = reading?.dbm,
                bars = reading?.bars.orEmpty(),
                cell = cellLabel(reading?.cellKey),
                state = reading?.state,
                stale = starting || reading?.stale == true,
            )
        }
        val checks = CHECK_ORDER.map { kind ->
            mergeCheck(kind, summary.checks.filter { it.kind == kind }, sims, kind in off)
        }
        val androidOnly = health?.modemData == SourceState.NOT_AVAILABLE
        val body = StatusBody(
            verdict = summary.verdict,
            monitoring = monitoring,
            leadIncident = summary.leadIncident,
            protectedByAction = summary.protectedByAction,
            sentence = sentence(summary, monitoring, health, checks, sims, androidOnly, nowMs),
            checks = checks,
            sims = sims,
            guard = if (androidOnly) {
                GuardLine(emptyList(), applied = 0, held = 0, failed = 0, needsRoot = true)
            } else {
                guard?.copy(lockdown = lockdown)
            },
            week = week,
            todayDate = todayDate,
            health = healthLine(monitoring, health),
            updatedMs = summary.updatedMs,
            nowMs = nowMs,
            modemLogsEncrypted = modemLogsEncrypted,
        )
        val strongest = (listOfNotNull(summary.verdict) + checks.mapNotNull { it.verdict }).maxByOrNull { it.code }
        return when (strongest) {
            Verdict.LIKELY_ATTACK -> StatusUiState.Attack(body)
            Verdict.WORTH_A_LOOK -> StatusUiState.Watch(body)
            Verdict.INFO, null -> StatusUiState.Clear(body)
        }
    }

    fun healthLine(monitoring: MonitoringState?, health: HealthStatus?): HealthLine =
        HealthLine(monitoring = health?.monitoring ?: monitoring, modem = health?.modemData)

    internal fun mergeCheck(
        kind: CheckKind,
        results: List<CheckSummary>,
        sims: List<SimLine>,
        off: Boolean = false,
    ): CheckLine {
        val flagged = results.filter { it.state == CheckState.FLAGGED }
            .maxWithOrNull(compareBy<CheckSummary> { it.verdict?.code ?: -1 }.thenBy { it.atMs ?: 0L })
        if (flagged != null) {
            return CheckLine(
                kind = kind,
                state = CheckLineState.FLAGGED,
                verdict = flagged.verdict,
                sim = flagged.sim,
                incidentId = flagged.incidentId,
                atMs = flagged.atMs,
                durationMs = flagged.durationMs,
                from = chartType(flagged.fromNetType),
                to = chartType(flagged.toNetType),
                simCount = sims.size,
            )
        }
        if (off) return CheckLine(kind, CheckLineState.OFF, simCount = sims.size)
        if (results.isEmpty() || results.any { it.state == CheckState.NOT_SEEN }) {
            return CheckLine(kind, CheckLineState.UNKNOWN, simCount = sims.size)
        }
        val types = sims.mapNotNull { it.netType }.toSet()
        return CheckLine(
            kind = kind,
            state = CheckLineState.CLEAR,
            atMs = results.mapNotNull { it.atMs }.maxOrNull(),
            simCount = sims.size,
            commonNetType = types.singleOrNull()?.takeIf { sims.all { sim -> sim.netType != null } },
        )
    }

    @Suppress("LongParameterList")
    private fun sentence(
        summary: StatusSummary,
        monitoring: MonitoringState,
        health: HealthStatus?,
        checks: List<CheckLine>,
        sims: List<SimLine>,
        androidOnly: Boolean,
        nowMs: Long,
    ): HeroSentence {
        val flagged = checks.filter { it.state == CheckLineState.FLAGGED && it.verdict != Verdict.INFO }
        if (summary.verdict != null && summary.verdict != Verdict.INFO || flagged.isNotEmpty()) {
            val reasons = flagged
                .sortedWith(compareByDescending<CheckLine> { it.verdict?.code ?: -1 }.thenBy { it.atMs ?: Long.MAX_VALUE })
                .map { HeroReason(it.kind, it.atMs, it.to) }
            // The sentence names a SIM when the strongest flagged checks all sit on one SIM.
            val strongestCode = flagged.maxOfOrNull { it.verdict?.code ?: -1 }
            val simSet = flagged.filter { (it.verdict?.code ?: -1) == strongestCode }.map { it.sim }.toSet()
            val sim = simSet.singleOrNull()?.let { it.index + 1 }
            return HeroSentence.Flagged(sim, reasons, summary.protectedByAction)
        }
        return when (monitoring) {
            MonitoringState.STARTING -> HeroSentence.Starting
            MonitoringState.BLIND, MonitoringState.DEGRADED -> when {
                sims.isEmpty() -> HeroSentence.NoSim
                androidOnly -> HeroSentence.AndroidOnly(summary.updatedMs)
                else -> HeroSentence.Partial(blindCause(health))
            }
            MonitoringState.LIVE -> {
                if (sims.isEmpty()) {
                    HeroSentence.NoSim
                } else if (androidOnly) {
                    HeroSentence.AndroidOnly(summary.updatedMs)
                } else {
                    val types = sims.map { it.netType }.toSet()
                    val encrypted = when {
                        sims.any { it.encrypted == null } -> null
                        else -> sims.all { it.encrypted == true }
                    }
                    HeroSentence.Quiet(sims.size, encrypted, types.singleOrNull(), maxOf(summary.updatedMs, 0L).coerceAtMost(nowMs))
                }
            }
        }
    }

    /** The first typed problem, in the order of the monitoring parts, as a cause the hero can name. */
    fun blindCause(health: HealthStatus?): BlindCause? {
        val problems = health?.problems.orEmpty()
        val problem = problems.minByOrNull { it.part.ordinal } ?: return null
        return BlindCause(
            kind = causeKind(problem),
            sinceMs = problem.sinceMs,
            action = problem.action,
            part = problem.part,
            failing = problems.mapTo(mutableSetOf()) { it.part },
        )
    }

    private fun causeKind(problem: MonitoringProblem): BlindCauseKind = when (problem.cause) {
        ProblemCause.NOT_GRANTED ->
            if (problem.part == MonitoringPart.ROOT) BlindCauseKind.ROOT_NOT_GRANTED else BlindCauseKind.STOPPED
        ProblemCause.STOPPED -> BlindCauseKind.STOPPED
        ProblemCause.FAILED_TO_START -> BlindCauseKind.FAILED_TO_START
        ProblemCause.LINK_DOWN -> BlindCauseKind.LINK_DOWN
        ProblemCause.NO_DATA -> BlindCauseKind.NO_DATA
        ProblemCause.PARTLY_FAILING -> BlindCauseKind.PARTLY_FAILING
    }

    /**
     * The last 7 days from the [days] (today first). A day with no data is an empty row. The facts count
     * incidents, the minutes on 2G (a minute with two SIMs on 2G counts once) and the distinct cells.
     */
    fun week(days: List<Pair<LocalDate, TimelineDay?>>, nowMs: Long, today: LocalDate): WeekSummary {
        if (days.isEmpty()) return WeekSummary.EMPTY
        val rows = days.map { (date, day) ->
            WeekDayLine(
                date = date,
                lanes = day?.tracks.orEmpty().sortedBy { it.sim.index }.map { track ->
                    track.segments.map { LaneSegment(it.span.startMs, it.span.endMs, chartType(it.netType)) }
                },
                marks = day?.events.orEmpty()
                    .filter { it.kind == TimelineEventKind.INCIDENT && it.verdict != null && it.verdict != Verdict.INFO }
                    .mapNotNull { event -> event.verdict?.let { WeekMark(event.atMs, it) } },
                changes = day?.events.orEmpty().filter { it.kind == TimelineEventKind.NETWORK_CHANGE }.map { it.atMs },
                observedUntilMs = if (date == today) nowMs else null,
            )
        }
        val present = days.mapNotNull { it.second }
        val twoG = present.sumOf { day ->
            mergedLength(
                day.tracks.flatMap { track ->
                    track.segments.filter { it.netType == NetType.NET_TYPE_GSM }.map { it.span.startMs to it.span.endMs }
                },
            )
        }
        return WeekSummary(
            rows = rows,
            facts = WeekFacts(
                // An alert is a Suspicious or Threat incident, as on the marks above. An Info incident is not counted.
                incidents = present.sumOf { day ->
                    day.events.count { it.kind == TimelineEventKind.INCIDENT && it.verdict != null && it.verdict != Verdict.INFO }
                },
                twoGMs = twoG,
                cells = present.flatMap { day -> day.tracks.flatMap { track -> track.towers.map { it.tower.cellKey } } }
                    .toSet().size,
            ),
        )
    }

    private fun mergedLength(spans: List<Pair<Long, Long>>): Long {
        var total = 0L
        var end = Long.MIN_VALUE
        for ((from, to) in spans.sortedBy { it.first }) {
            if (to <= from) continue
            val start = maxOf(from, end)
            if (to > start) total += to - start
            end = maxOf(end, to)
        }
        return total
    }

    /** Names the cell of a canonical key: the decoded global ID, else the PCI, else nothing. */
    fun cellLabel(key: String?): CellLabel? {
        val proto = key?.takeIf { CellKeys.isValid(it) }?.let { CellKeys.toProto(it) } ?: return null
        val id = proto.cell_id.takeIf { it > 0L }
        val pci = proto.pci?.takeIf { it >= 0 }
        return if (id == null && pci == null) null else CellLabel(id, pci)
    }

    /**
     * The latest reading of one SIM. The bars cover the last hour in [BAR_COUNT] steps of [BAR_MS]: the
     * mean signal of the step, and the network type of its last sample. A sample holds until the next
     * one (the phone reports the signal only when it changes, and not while the screen is off), so a
     * step with no sample holds the sample that was current at its start. Only a step in or after a
     * gap of [steps] (no service, monitoring off) is an empty bar. The state of an unknown serving
     * cell is null, so the row shows no state word.
     */
    fun radioOf(live: RadioLive?, samples: List<CellSample>, nowMs: Long): SimRadio =
        radioOf(live, SignalSteps(samples), nowMs)

    fun radioOf(live: RadioLive?, steps: SignalSteps, nowMs: Long): SimRadio {
        val sorted = steps.samples.sortedBy { it.tsMs }
        val first = nowMs - BAR_COUNT * BAR_MS
        val bars = if (steps.isEmpty) {
            emptyList()
        } else {
            (0 until BAR_COUNT).map { index ->
                val from = first + index * BAR_MS
                val inStep = sorted.filter { it.tsMs >= from && it.tsMs < from + BAR_MS }
                    .ifEmpty { listOfNotNull(steps.heldAt(from)) }
                val values = inStep.mapNotNull { it.rsrp?.takeIf { value -> value.isFinite() } }
                SimBar(
                    dbm = values.takeIf { it.isNotEmpty() }?.average()?.let { Math.round(it).toInt() },
                    network = inStep.lastOrNull()?.let { chartType(it.netType) },
                )
            }
        }
        val serving = live?.serving ?: sorted.lastOrNull()
        val rsrp = serving?.rsrp?.takeIf { it.isFinite() }
        val state = live?.tower?.state
        return SimRadio(
            dbm = rsrp?.let { Math.round(it).toInt() },
            bars = bars,
            cellKey = live?.tower?.cellKey ?: serving?.cellKey,
            state = state,
            stale = live?.stale == true,
        )
    }

    fun chartType(type: NetType?): ChartNetworkType? = when (type) {
        NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA, NetType.NET_TYPE_NTN_NR -> ChartNetworkType.FiveG
        NetType.NET_TYPE_LTE, NetType.NET_TYPE_NTN_NB_IOT -> ChartNetworkType.FourG
        NetType.NET_TYPE_UMTS -> ChartNetworkType.ThreeG
        NetType.NET_TYPE_GSM -> ChartNetworkType.TwoG
        NetType.NET_TYPE_UNSPECIFIED, NetType.NET_TYPE_IWLAN, NetType.NET_TYPE_NONE, null -> null
    }
}
