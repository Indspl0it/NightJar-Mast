package dev.nightjar.mast.core.api.read

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.NetType
import org.junit.Test
import java.time.LocalDate
import kotlin.test.assertFailsWith

/** The redesign read types keep their invariants. */
class RedesignModelsTest {

    private val sim1 = SimSlot(0)
    private val cellKey = "lte:001-01:1:256"

    // --- Check families ---

    @Test
    fun thereAreNineCheckFamiliesWithUniqueKeys() {
        assertThat(CheckKind.entries).hasSize(9)
        assertThat(CheckKind.entries.map { it.key }.toSet()).hasSize(9)
        assertThat(CheckKind.entries.map { it.key }).containsExactly(
            "encryption", "network", "identity", "location", "cell", "service", "sim", "call-forwarding", "modem",
        )
    }

    @Test
    fun aCheckFamilyIsFoundByItsKey() {
        CheckKind.entries.forEach { assertThat(CheckKind.fromKey(it.key)).isEqualTo(it) }
        assertThat(CheckKind.fromKey("Encryption")).isNull()
        assertThat(CheckKind.fromKey("")).isNull()
    }

    @Test
    fun theThreeOldFamiliesKeepTheirNames() {
        assertThat(CheckKind.valueOf("ENCRYPTION")).isEqualTo(CheckKind.ENCRYPTION)
        assertThat(CheckKind.valueOf("NETWORK_TYPE")).isEqualTo(CheckKind.NETWORK_TYPE)
        assertThat(CheckKind.valueOf("IDENTITY_REQUESTS")).isEqualTo(CheckKind.IDENTITY_REQUESTS)
    }

    // --- Timeline event kinds ---

    private fun change(atMs: Long, sim: SimSlot? = null) = ChangeEntry(
        atMs = atMs,
        featureId = "block-2g",
        sim = sim,
        fromValue = "off",
        toValue = "on",
        source = ChangeSource.YOU,
        outcome = ChangeOutcome.READ_BACK,
        readbackMs = atMs + 1,
    )

    @Test
    fun aChangeEventHoldsTheChangeAndMayBeForAllSims() {
        val all = TimelineEvent(atMs = 100, kind = TimelineEventKind.NIGHTJAR_CHANGE, sim = SimSlot.DEVICE, change = change(100))
        assertThat(all.change?.featureId).isEqualTo("block-2g")
        val one = TimelineEvent(atMs = 100, kind = TimelineEventKind.NIGHTJAR_CHANGE, sim = sim1, change = change(100, sim1))
        assertThat(one.sim).isEqualTo(sim1)
    }

    @Test
    fun aChangeEventNeedsAMatchingChange() {
        assertFailsWith<IllegalArgumentException> {
            TimelineEvent(atMs = 100, kind = TimelineEventKind.NIGHTJAR_CHANGE, sim = SimSlot.DEVICE)
        }
        assertFailsWith<IllegalArgumentException> {
            TimelineEvent(atMs = 100, kind = TimelineEventKind.NIGHTJAR_CHANGE, sim = SimSlot.DEVICE, change = change(101))
        }
        assertFailsWith<IllegalArgumentException> {
            TimelineEvent(atMs = 100, kind = TimelineEventKind.NIGHTJAR_CHANGE, sim = sim1, change = change(100))
        }
        assertFailsWith<IllegalArgumentException> {
            TimelineEvent(atMs = 100, kind = TimelineEventKind.NETWORK_CHANGE, sim = sim1, change = change(100, sim1),
                fromNetType = NetType.NET_TYPE_LTE, toNetType = NetType.NET_TYPE_GSM)
        }
    }

    @Test
    fun aModemRestartIsDeviceWide() {
        assertThat(TimelineEvent(atMs = 100, kind = TimelineEventKind.MODEM_RESTART, sim = SimSlot.DEVICE).sim)
            .isEqualTo(SimSlot.DEVICE)
        assertFailsWith<IllegalArgumentException> {
            TimelineEvent(atMs = 100, kind = TimelineEventKind.MODEM_RESTART, sim = sim1)
        }
    }

    @Test
    fun aGapIsDeviceWideAndMayBeOpen() {
        assertThat(TimelineEvent(atMs = 100, kind = TimelineEventKind.GAP, sim = SimSlot.DEVICE).gapEndMs).isNull()
        assertThat(TimelineEvent(atMs = 100, kind = TimelineEventKind.GAP, sim = SimSlot.DEVICE, gapEndMs = 100).gapEndMs)
            .isEqualTo(100L)
        assertFailsWith<IllegalArgumentException> {
            TimelineEvent(atMs = 100, kind = TimelineEventKind.GAP, sim = SimSlot.DEVICE, gapEndMs = 99)
        }
        assertFailsWith<IllegalArgumentException> { TimelineEvent(atMs = 100, kind = TimelineEventKind.GAP, sim = sim1) }
    }

    @Test
    fun onlyAGapHasAGapEnd() {
        assertFailsWith<IllegalArgumentException> {
            TimelineEvent(atMs = 100, kind = TimelineEventKind.ARRIVAL, sim = SimSlot.DEVICE, arrivalMcc = "001", gapEndMs = 200)
        }
    }

    @Test
    fun theOldEventKindsKeepTheirRules() {
        val incident = TimelineEvent(
            atMs = 1,
            kind = TimelineEventKind.INCIDENT,
            sim = SimSlot.DEVICE,
            incidentId = IncidentId(1),
            incidentType = IncidentType.entries.first(),
            verdict = Verdict.WORTH_A_LOOK,
        )
        assertThat(incident.change).isNull()
        assertThat(incident.gapEndMs).isNull()
        assertFailsWith<IllegalArgumentException> {
            TimelineEvent(atMs = 1, kind = TimelineEventKind.NETWORK_CHANGE, sim = SimSlot.DEVICE,
                fromNetType = NetType.NET_TYPE_LTE, toNetType = NetType.NET_TYPE_GSM)
        }
    }

    // --- Journal read model ---

    @Test
    fun anAppliedRowKeepsTheStateRules() {
        assertThat(AppliedRow("block-2g", sim1, AppliedState.APPLIED, sinceMs = 1, readbackMs = 2).state)
            .isEqualTo(AppliedState.APPLIED)
        AppliedRow("x", null, AppliedState.HELD, sinceMs = 1, heldReason = HeldReason.CALL_ACTIVE)
        AppliedRow("x", null, AppliedState.FAILED, sinceMs = 1, failureReason = "readback-mismatch")
        AppliedRow("x", null, AppliedState.PAUSED, sinceMs = 1)

        assertFailsWith<IllegalArgumentException> { AppliedRow("x", null, AppliedState.APPLIED, sinceMs = 1) }
        assertFailsWith<IllegalArgumentException> { AppliedRow("x", null, AppliedState.HELD, sinceMs = 1) }
        assertFailsWith<IllegalArgumentException> {
            AppliedRow("x", null, AppliedState.PAUSED, sinceMs = 1, heldReason = HeldReason.CALL_ACTIVE)
        }
        assertFailsWith<IllegalArgumentException> { AppliedRow("x", null, AppliedState.FAILED, sinceMs = 1) }
        assertFailsWith<IllegalArgumentException> {
            AppliedRow("x", null, AppliedState.FAILED, sinceMs = 1, failureReason = " ")
        }
        assertFailsWith<IllegalArgumentException> { AppliedRow(" ", null, AppliedState.PAUSED, sinceMs = 1) }
        assertFailsWith<IllegalArgumentException> { AppliedRow("x", SimSlot.DEVICE, AppliedState.PAUSED, sinceMs = 1) }
        assertFailsWith<IllegalArgumentException> { AppliedRow("x", null, AppliedState.PAUSED, sinceMs = -1) }
    }

    @Test
    fun anAllowedMatrixHasOneRowForEachSimAndReadsUnlistedGenerationsAsUnknown() {
        val row = AllowedRow(sim1, mapOf(RadioGeneration.G2 to AllowState.BLOCKED))
        assertThat(row.stateOf(RadioGeneration.G2)).isEqualTo(AllowState.BLOCKED)
        assertThat(row.stateOf(RadioGeneration.G5)).isEqualTo(AllowState.UNKNOWN)
        assertThat(row.requireEncryption).isNull()
        assertThat(row.wifiCalling).isNull()
        assertFailsWith<IllegalArgumentException> { AllowedNow(listOf(row, row)) }
        assertFailsWith<IllegalArgumentException> { AllowedRow(SimSlot.DEVICE, emptyMap()) }
        assertFailsWith<IllegalArgumentException> { AllowedNow(emptyList(), avoidedCells = -1) }
        assertThat(AllowedNow(emptyList()).checkedMs).isNull()
    }

    @Test
    fun aChangeEntryKeepsTheOutcomeRules() {
        assertFailsWith<IllegalArgumentException> {
            ChangeEntry(1, "x", null, "off", "on", ChangeSource.YOU, outcome = ChangeOutcome.READ_BACK)
        }
        assertFailsWith<IllegalArgumentException> {
            ChangeEntry(1, "x", null, "off", "on", ChangeSource.YOU, outcome = ChangeOutcome.HELD)
        }
        assertFailsWith<IllegalArgumentException> {
            ChangeEntry(1, "x", null, "off", "on", ChangeSource.YOU, outcome = ChangeOutcome.FAILED)
        }
        assertFailsWith<IllegalArgumentException> {
            ChangeEntry(1, "x", null, "off", "on", ChangeSource.YOU, outcome = ChangeOutcome.FAILED,
                failureReason = "boom", readbackMs = 2)
        }
        assertFailsWith<IllegalArgumentException> {
            ChangeEntry(1, "x", null, "off", " ", ChangeSource.YOU, outcome = ChangeOutcome.HELD, heldReason = HeldReason.CALL_ACTIVE)
        }
        val unknownBefore = ChangeEntry(
            1, "x", null, null, "on", ChangeSource.LEVEL, outcome = ChangeOutcome.HELD, heldReason = HeldReason.WAITING_FOR_HOOK,
        )
        assertThat(unknownBefore.fromValue).isNull()
    }

    @Test
    fun aChangeLogIsNewestFirstAndCountsTheChangesTheUserMade() {
        val newer = change(200).copy(source = ChangeSource.YOU)
        val older = change(100).copy(source = ChangeSource.RULE, sourceDetail = "left Office")
        val log = ChangeLog(listOf(newer, older), revertibleCount = 2)
        assertThat(log.byYouCount).isEqualTo(1)
        assertThat(log.keptLimit).isEqualTo(200)
        assertFailsWith<IllegalArgumentException> { ChangeLog(listOf(older, newer)) }
        assertFailsWith<IllegalArgumentException> { ChangeLog(emptyList(), revertibleCount = -1) }
        assertFailsWith<IllegalArgumentException> { ChangeLog(emptyList(), keptLimit = 0) }
    }

    // --- Health ---

    private fun health(problems: List<MonitoringProblem> = emptyList(), since: Long? = null) = HealthStatus(
        monitoring = MonitoringState.LIVE,
        bridge = SourceState.LIVE,
        modemData = SourceState.LIVE,
        updatedMs = 5,
        problems = problems,
        monitoringSinceMs = since,
    )

    @Test
    fun aHealthStatusStartsWithNoProblemAndNoStartTime() {
        val plain = HealthStatus(MonitoringState.LIVE, SourceState.LIVE, SourceState.LIVE, updatedMs = 5)
        assertThat(plain.problems).isEmpty()
        assertThat(plain.monitoringSinceMs).isNull()
    }

    @Test
    fun aProblemNamesThePartTheCauseTheTimeAndTheAction() {
        val problem = MonitoringProblem(MonitoringPart.CORRELATOR, ProblemCause.STOPPED, sinceMs = 3, action = ProblemAction.RESTART_MONITORING)
        val status = health(listOf(problem), since = 1)
        assertThat(status.problems).containsExactly(problem)
        assertThat(status.monitoringSinceMs).isEqualTo(1L)
        assertThat(MonitoringProblem(MonitoringPart.ROOT, ProblemCause.NOT_GRANTED, 0).action).isEqualTo(ProblemAction.NONE)
    }

    @Test
    fun checksAndProtectionCanBePartlyFailing() {
        val checks = MonitoringProblem(MonitoringPart.CHECKS, ProblemCause.PARTLY_FAILING, 5, ProblemAction.RESTART_MONITORING)
        val protection = MonitoringProblem(MonitoringPart.PROTECTION, ProblemCause.PARTLY_FAILING, 6, ProblemAction.RESTART_MONITORING)
        assertThat(health(listOf(checks, protection)).problems).containsExactly(checks, protection).inOrder()
    }

    @Test
    fun eachPartHasAtMostOneProblem() {
        val a = MonitoringProblem(MonitoringPart.BRIDGE, ProblemCause.STOPPED, 1)
        val b = MonitoringProblem(MonitoringPart.BRIDGE, ProblemCause.LINK_DOWN, 2)
        assertFailsWith<IllegalArgumentException> { health(listOf(a, b)) }
        assertFailsWith<IllegalArgumentException> { health(since = -1) }
        assertFailsWith<IllegalArgumentException> { MonitoringProblem(MonitoringPart.ROOT, ProblemCause.STOPPED, -1) }
    }

    // --- Tower position uncertainty ---

    @Test
    fun aTowerDetailHoldsThePositionUncertaintyAndRefusesANegativeOne() {
        val tower = TowerRef(cellKey, NetType.NET_TYPE_LTE, state = TowerState.NEW)
        assertThat(TowerDetail(tower, checks = emptyList()).positionUncertaintyM).isNull()
        assertThat(TowerDetail(tower, checks = emptyList(), positionUncertaintyM = 600).positionUncertaintyM).isEqualTo(600)
        assertThat(TowerDetail(tower, checks = emptyList(), positionUncertaintyM = 0).positionUncertaintyM).isEqualTo(0)
        assertFailsWith<IllegalArgumentException> { TowerDetail(tower, checks = emptyList(), positionUncertaintyM = -1) }
    }

    // --- Range summary ---

    private val day1 = LocalDate.of(2026, 11, 1)

    @Test
    fun aRangeSummaryIsConsecutiveFromItsStart() {
        val days = (0L..2L).map { RangeDay(day1.plusDays(it), monitored = true) }
        val summary = RangeSummary(day1, days, RangeTotals())
        assertThat(summary.to).isEqualTo(day1.plusDays(2))
        assertThat(summary.previous).isNull()
        assertFailsWith<IllegalArgumentException> { RangeSummary(day1, emptyList(), RangeTotals()) }
        assertFailsWith<IllegalArgumentException> { RangeSummary(day1, listOf(days[0], days[2]), RangeTotals()) }
        assertFailsWith<IllegalArgumentException> { RangeSummary(day1.plusDays(1), days, RangeTotals()) }
    }

    @Test
    fun aRangeDayKeepsTheVerdictAndMonitoringRules() {
        RangeDay(day1, monitored = true, verdict = Verdict.WORTH_A_LOOK, incidentCount = 2)
        assertFailsWith<IllegalArgumentException> { RangeDay(day1, monitored = false, verdict = Verdict.WORTH_A_LOOK, incidentCount = 1) }
        assertFailsWith<IllegalArgumentException> { RangeDay(day1, monitored = true, incidentCount = 1) }
        assertFailsWith<IllegalArgumentException> { RangeDay(day1, monitored = true, verdict = Verdict.WORTH_A_LOOK) }
        assertFailsWith<IllegalArgumentException> { RangeDay(day1, monitored = true, changeCount = -1) }
        assertFailsWith<IllegalArgumentException> {
            RangeDay(day1, monitored = true, timeOnNetwork = listOf(NetTypeTime(NetType.NET_TYPE_LTE, 1), NetTypeTime(NetType.NET_TYPE_LTE, 2)))
        }
        assertFailsWith<IllegalArgumentException> { RangeTotals(blindMs = -1) }
    }

    // --- Map path and hexes ---

    @Test
    fun aPathPointKeepsItsRanges() {
        PathPoint(1, 0.0, 0.0, NetType.NET_TYPE_LTE, encrypted = false, cellKey = cellKey)
        assertFailsWith<IllegalArgumentException> { PathPoint(1, 91.0, 0.0, NetType.NET_TYPE_LTE) }
        assertFailsWith<IllegalArgumentException> { PathPoint(1, 0.0, 181.0, NetType.NET_TYPE_LTE) }
        assertFailsWith<IllegalArgumentException> { PathPoint(1, Double.NaN, 0.0, NetType.NET_TYPE_LTE) }
        assertFailsWith<IllegalArgumentException> { PathPoint(-1, 0.0, 0.0, NetType.NET_TYPE_LTE) }
        assertFailsWith<IllegalArgumentException> { PathPoint(1, 0.0, 0.0, NetType.NET_TYPE_LTE, cellKey = "bad") }
    }

    @Test
    fun aPathIsInTimeOrderAndEmptyWithoutLocation() {
        val a = PathPoint(1, 0.0, 0.0, NetType.NET_TYPE_LTE)
        val b = PathPoint(2, 0.0, 0.0, NetType.NET_TYPE_LTE)
        val span = TimeSpan(0, 10)
        MapPath(span, listOf(a, b))
        assertFailsWith<IllegalArgumentException> { MapPath(span, listOf(b, a)) }
        assertFailsWith<IllegalArgumentException> { MapPath(span, listOf(a), locationAvailable = false) }
        assertThat(MapPath(span, emptyList(), locationAvailable = false).points).isEmpty()
    }

    @Test
    fun aHexLayerHoldsEachCellOnceWithAValidEdge() {
        val cell = hexCell(1, emptyList())
        assertThat(HexLayer(cells = listOf(cell)).edgeMetres).isEqualTo(MapPathLimits.HEX_EDGE_METRES)
        assertFailsWith<IllegalArgumentException> { HexLayer(cells = listOf(cell, cell)) }
        assertFailsWith<IllegalArgumentException> { HexLayer(edgeMetres = 0.0, cells = emptyList()) }
        assertFailsWith<IllegalArgumentException> { HexLayer(edgeMetres = Double.NaN, cells = emptyList()) }
    }

    @Test
    fun aHexCellNeedsSixCornersAndOneEntryForEachSimAndType() {
        val centre = MapPosition(1.0, 2.0)
        assertFailsWith<IllegalArgumentException> { HexCell(1, centre, List(5) { centre }, emptyList()) }
        assertFailsWith<IllegalArgumentException> {
            hexCell(1, listOf(NetTypeTime(NetType.NET_TYPE_LTE, 1), NetTypeTime(NetType.NET_TYPE_LTE, 2)))
        }
        // The same type on two SIMs is two entries, never one sum.
        val perSim = hexCell(
            1,
            listOf(
                NetTypeTime(NetType.NET_TYPE_LTE, 1, SimSlot(0)),
                NetTypeTime(NetType.NET_TYPE_LTE, 2, SimSlot(1)),
            ),
        )
        assertThat(perSim.timeByNetType).hasSize(2)
    }

    @Test
    fun aPositionIsOnTheEarth() {
        assertFailsWith<IllegalArgumentException> { MapPosition(91.0, 0.0) }
        assertFailsWith<IllegalArgumentException> { MapPosition(0.0, -181.0) }
        assertFailsWith<IllegalArgumentException> { MapPosition(Double.NaN, 0.0) }
    }

    private fun hexCell(index: Long, times: List<NetTypeTime>): HexCell {
        val centre = MapPosition(1.0, 2.0)
        return HexCell(index, centre, List(6) { centre }, times)
    }

    // --- Map data status ---

    @Test
    fun theMapDataStatesKeepTheirRanges() {
        MapDataStatus.Downloading("Test region", 0)
        MapDataStatus.Downloading("Test region", 100)
        assertFailsWith<IllegalArgumentException> { MapDataStatus.Downloading("Test region", 101) }
        assertFailsWith<IllegalArgumentException> { MapDataStatus.Downloading("Test region", -1) }
        assertFailsWith<IllegalArgumentException> { MapDataStatus.Downloading(" ", 5) }
        assertFailsWith<IllegalArgumentException> { MapDataStatus.NeedsStorage(0) }
        assertThat(MapDataStatus.NotDownloaded(online = false)).isNotEqualTo(MapDataStatus.NotDownloaded(online = true))
    }

    // --- Places, baselines, check detail ---

    @Test
    fun aPlaceKeepsItsRanges() {
        PlaceSummary("home", "Home", 0.0, 0.0, 100)
        assertFailsWith<IllegalArgumentException> { PlaceSummary("", "Home", 0.0, 0.0, 100) }
        assertFailsWith<IllegalArgumentException> { PlaceSummary("h", " ", 0.0, 0.0, 100) }
        assertFailsWith<IllegalArgumentException> { PlaceSummary("h", "Home", 90.1, 0.0, 100) }
        assertFailsWith<IllegalArgumentException> { PlaceSummary("h", "Home", 0.0, 180.1, 100) }
        assertFailsWith<IllegalArgumentException> { PlaceSummary("h", "Home", 0.0, 0.0, 0) }
    }

    @Test
    fun aNormalBandKeepsItsOrderAndContainsItsEnds() {
        val band = NormalBand(-105.0, -85.0)
        assertThat(-105.0 in band).isTrue()
        assertThat(-85.0 in band).isTrue()
        assertThat(-84.9 in band).isFalse()
        assertFailsWith<IllegalArgumentException> { NormalBand(2.0, 1.0) }
        assertFailsWith<IllegalArgumentException> { NormalBand(Double.NaN, 1.0) }
        assertFailsWith<IllegalArgumentException> { NormalBand(0.0, Double.POSITIVE_INFINITY) }
    }

    @Test
    fun anIdentityBaselineKeepsItsRules() {
        val normal = listOf(HourBand(0, NormalBand(0.0, 3.0)), HourBand(23, NormalBand(0.0, 3.0)))
        IdentityRateBaseline(sim1, normal, listOf(HourCount(0, 1), HourCount(3_600_000, 2)), learningDays = 9, learning = false)
        assertFailsWith<IllegalArgumentException> { HourBand(24, NormalBand(0.0, 1.0)) }
        assertFailsWith<IllegalArgumentException> { HourBand(0, NormalBand(-1.0, 1.0)) }
        assertFailsWith<IllegalArgumentException> { IdentityRateBaseline(sim1, normal + normal, emptyList(), 0, true) }
        assertFailsWith<IllegalArgumentException> { IdentityRateBaseline(SimSlot.DEVICE, normal, emptyList(), 0, true) }
        assertFailsWith<IllegalArgumentException> { IdentityRateBaseline(sim1, normal, emptyList(), -1, true) }
        assertFailsWith<IllegalArgumentException> {
            IdentityRateBaseline(sim1, normal, listOf(HourCount(5, 1), HourCount(5, 1)), 0, true)
        }
        assertFailsWith<IllegalArgumentException> {
            IdentityRateBaseline(sim1, normal, (0..168).map { HourCount(it * 3_600_000L, 0) }, 0, true)
        }
        assertFailsWith<IllegalArgumentException> { HourCount(-1, 0) }
        assertFailsWith<IllegalArgumentException> { HourCount(0, -1) }
    }

    @Test
    fun aSignalBaselineNeedsACanonicalCellAndOneSim() {
        SignalBaseline(cellKey, sim1, mapOf(SignalMetric.RSRP to NormalBand(-100.0, -80.0)), sampleCount = 3)
        assertFailsWith<IllegalArgumentException> { SignalBaseline("bad", sim1, emptyMap(), 0) }
        assertFailsWith<IllegalArgumentException> { SignalBaseline(cellKey, SimSlot.DEVICE, emptyMap(), 0) }
        assertFailsWith<IllegalArgumentException> { SignalBaseline(cellKey, sim1, emptyMap(), -1) }
    }

    @Test
    fun aDetectorHasAReasonOnlyWhenItIsNotAvailable() {
        DetectorRow("d", DetectorSource.MODEM_LOGS, DetectorState.RUNNING)
        DetectorRow("d", DetectorSource.MODEM_LOGS, DetectorState.OFF)
        DetectorRow("d", DetectorSource.FRAMEWORK, DetectorState.NOT_AVAILABLE, UnavailableReason.NEEDS_LSPOSED)
        assertFailsWith<IllegalArgumentException> { DetectorRow("d", DetectorSource.FRAMEWORK, DetectorState.NOT_AVAILABLE) }
        assertFailsWith<IllegalArgumentException> {
            DetectorRow("d", DetectorSource.FRAMEWORK, DetectorState.RUNNING, UnavailableReason.NEEDS_LSPOSED)
        }
        assertFailsWith<IllegalArgumentException> { DetectorRow(" ", DetectorSource.FRAMEWORK, DetectorState.RUNNING) }
    }

    @Test
    fun aCheckDetailCountsRunningDetectorsAndKeepsEachItemOnce() {
        val running = DetectorRow("a", DetectorSource.MODEM_LOGS, DetectorState.RUNNING)
        val off = DetectorRow("b", DetectorSource.MODEM_LOGS, DetectorState.OFF)
        val detail = CheckDetail(CheckKind.MODEM, CheckState.CLEAR, listOf(running, off))
        assertThat(detail.runningCount).isEqualTo(1)
        assertThat(detail.mute).isNull()
        assertFailsWith<IllegalArgumentException> { CheckDetail(CheckKind.MODEM, CheckState.CLEAR, listOf(running, running)) }
        assertFailsWith<IllegalArgumentException> {
            CheckDetail(CheckKind.MODEM, CheckState.CLEAR, emptyList(), incidents = listOf(IncidentId(1), IncidentId(1)))
        }
        assertFailsWith<IllegalArgumentException> {
            CheckDetail(CheckKind.MODEM, CheckState.CLEAR, emptyList(), relatedFeatureIds = listOf("a", "a"))
        }
        assertFailsWith<IllegalArgumentException> { CheckMute(untilMs = -1) }
        assertThat(CheckMute().untilMs).isNull()
    }
}
