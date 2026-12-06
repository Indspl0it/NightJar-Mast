package dev.nightjar.mast.core.api.read

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.NetType
import org.junit.Test
import java.time.LocalDate
import kotlin.test.assertFailsWith

class ScreenModelsTest {

    private val day = LocalDate.of(2026, 11, 21)

    /** 2026-11-21 11:40 UTC, a mid-morning moment of the synthetic day. */
    private val spikeMs = ATTACK_MS - (2 * 60 + 22) * 60_000L

    // Timeline

    private fun incidentEvent(atMs: Long, verdict: Verdict, sim: SimSlot = SIM0): TimelineEvent = TimelineEvent(
        atMs = atMs,
        kind = TimelineEventKind.INCIDENT,
        sim = sim,
        incidentId = IncidentId(atMs),
        incidentType = IncidentType.ENCRYPTION_OFF,
        verdict = verdict,
    )

    @Test
    fun timelineDayCountsIncidentsByVerdict() {
        val track = SimTrack(
            sim = SIM0,
            segments = listOf(
                NetSegment(TimeSpan(0, ATTACK_MS), NetType.NET_TYPE_NR_SA),
                NetSegment(TimeSpan(ATTACK_MS, ATTACK_MS + 180_000), NetType.NET_TYPE_GSM),
            ),
            towers = listOf(TowerVisit(testTower(), TimeSpan(0, ATTACK_MS))),
        )
        val timeline = TimelineDay(
            day = day,
            tracks = listOf(track),
            events = listOf(
                incidentEvent(spikeMs, Verdict.WORTH_A_LOOK, SIM1),
                incidentEvent(ATTACK_MS, Verdict.LIKELY_ATTACK),
            ),
        )
        assertThat(timeline.incidentCount(Verdict.LIKELY_ATTACK)).isEqualTo(1)
        assertThat(timeline.incidentCount(Verdict.WORTH_A_LOOK)).isEqualTo(1)
        assertThat(timeline.incidentCount(Verdict.INFO)).isEqualTo(0)
    }

    @Test
    fun anEmptyTimelineDayIsValid() {
        val empty = TimelineDay(day, tracks = emptyList(), events = emptyList())
        assertThat(empty.incidentCount(Verdict.LIKELY_ATTACK)).isEqualTo(0)
    }

    @Test
    fun timelineDayRejectsBadOrder() {
        val track = SimTrack(SIM0, segments = emptyList(), towers = emptyList())
        assertFailsWith<IllegalArgumentException> { TimelineDay(day, listOf(track, track), emptyList()) }
        assertFailsWith<IllegalArgumentException> {
            TimelineDay(day, emptyList(), listOf(incidentEvent(2, Verdict.INFO), incidentEvent(1, Verdict.INFO)))
        }
        assertFailsWith<IllegalArgumentException> {
            TimelineDay(day, emptyList(), emptyList(), blindSpans = listOf(TimeSpan(0, 10), TimeSpan(5, 20)))
        }
        assertFailsWith<IllegalArgumentException> {
            SimTrack(SIM0, segments = listOf(
                NetSegment(TimeSpan(0, 10), NetType.NET_TYPE_LTE),
                NetSegment(TimeSpan(9, 20), NetType.NET_TYPE_GSM),
            ), towers = emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            SimTrack(SimSlot.DEVICE, segments = emptyList(), towers = emptyList())
        }
    }

    @Test
    fun timelineEventFieldsMatchItsKind() {
        val towerChange = TimelineEvent(1, TimelineEventKind.TOWER_CHANGE, SIM0, tower = testTower())
        val networkChange = TimelineEvent(
            1, TimelineEventKind.NETWORK_CHANGE, SIM0,
            fromNetType = NetType.NET_TYPE_NR_SA, toNetType = NetType.NET_TYPE_GSM,
        )
        val deviceIncident = incidentEvent(1, Verdict.INFO, SimSlot.DEVICE)
        assertThat(towerChange.tower).isNotNull()
        assertThat(networkChange.toNetType).isEqualTo(NetType.NET_TYPE_GSM)
        assertThat(deviceIncident.sim.isDevice).isTrue()

        assertFailsWith<IllegalArgumentException> { TimelineEvent(1, TimelineEventKind.INCIDENT, SIM0) }
        assertFailsWith<IllegalArgumentException> { TimelineEvent(1, TimelineEventKind.TOWER_CHANGE, SIM0) }
        assertFailsWith<IllegalArgumentException> {
            TimelineEvent(1, TimelineEventKind.TOWER_CHANGE, SimSlot.DEVICE, tower = testTower())
        }
        assertFailsWith<IllegalArgumentException> {
            TimelineEvent(1, TimelineEventKind.NETWORK_CHANGE, SIM0, fromNetType = NetType.NET_TYPE_LTE)
        }
        assertFailsWith<IllegalArgumentException> {
            TimelineEvent(1, TimelineEventKind.TOWER_CHANGE, SIM0, tower = testTower(), verdict = Verdict.INFO)
        }
        assertFailsWith<IllegalArgumentException> {
            TimelineEvent(-1, TimelineEventKind.TOWER_CHANGE, SIM0, tower = testTower())
        }
    }

    @Test
    fun anArrivalEventHasACountryCodeAndMayBeDeviceWide() {
        val named = TimelineEvent(
            1, TimelineEventKind.ARRIVAL, SIM0, arrivalMcc = "424", arrivalPlace = "United Arab Emirates",
        )
        val unnamed = TimelineEvent(1, TimelineEventKind.ARRIVAL, SimSlot.DEVICE, arrivalMcc = "525")
        assertThat(named.arrivalPlace).isEqualTo("United Arab Emirates")
        assertThat(unnamed.arrivalPlace).isNull()
        assertFailsWith<IllegalArgumentException> { TimelineEvent(1, TimelineEventKind.ARRIVAL, SIM0) }
        assertFailsWith<IllegalArgumentException> {
            TimelineEvent(1, TimelineEventKind.TOWER_CHANGE, SIM0, tower = testTower(), arrivalMcc = "424")
        }
        assertFailsWith<IllegalArgumentException> {
            TimelineEvent(1, TimelineEventKind.ARRIVAL, SIM0, arrivalMcc = "424", tower = testTower())
        }
    }

    @Test
    fun aDayWithNoMonitoringHasNoIncident() {
        assertThat(DayMark(day, verdict = null, monitored = false).verdict).isNull()
        assertThat(DayMark(day, Verdict.LIKELY_ATTACK, monitored = true).verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertFailsWith<IllegalArgumentException> { DayMark(day, Verdict.INFO, monitored = false) }
    }

    @Test
    fun onlyAnIncidentEventHasAProtectiveAction() {
        val blocked = incidentEvent(ATTACK_MS, Verdict.LIKELY_ATTACK).copy(protectedByAction = true)
        assertThat(blocked.protectedByAction).isTrue()
        assertFailsWith<IllegalArgumentException> {
            TimelineEvent(1, TimelineEventKind.TOWER_CHANGE, SIM0, tower = testTower(), protectedByAction = true)
        }
    }

    // Week

    private val weekStart = LocalDate.of(2026, 11, 15)

    private fun week(
        days: List<WeekDay> = (0L until 7L).map { WeekDay(weekStart.plusDays(it), emptyList(), emptyList()) },
        time: List<NetTypeTime> = listOf(
            NetTypeTime(NetType.NET_TYPE_NR_SA, 81),
            NetTypeTime(NetType.NET_TYPE_LTE, 17),
            NetTypeTime(NetType.NET_TYPE_UMTS, 1),
            NetTypeTime(NetType.NET_TYPE_GSM, 1),
        ),
        events: List<TimelineEvent> = listOf(
            incidentEvent(spikeMs, Verdict.WORTH_A_LOOK),
            incidentEvent(ATTACK_MS, Verdict.LIKELY_ATTACK),
        ),
    ): WeekSummary = WeekSummary(
        weekStart = weekStart,
        days = days,
        counts = WeekCounts(attacksBlocked = 1, worthALook = 2, newTowers = 2),
        previousCounts = WeekCounts(attacksBlocked = 0, worthALook = 1, newTowers = 4),
        timeOnNetwork = time,
        events = events,
    )

    @Test
    fun weekSummaryGivesTheShareOfEachNetworkType() {
        val summary = week()
        assertThat(summary.shareOf(NetType.NET_TYPE_NR_SA)).isWithin(1e-9).of(0.81)
        assertThat(summary.shareOf(NetType.NET_TYPE_GSM)).isWithin(1e-9).of(0.01)
        assertThat(summary.shareOf(NetType.NET_TYPE_IWLAN)).isWithin(1e-9).of(0.0)
    }

    @Test
    fun aWeekWithNoRecordedTimeHasNoShare() {
        assertThat(week(time = emptyList()).shareOf(NetType.NET_TYPE_LTE)).isNull()
        assertThat(week(time = listOf(NetTypeTime(NetType.NET_TYPE_LTE, 0))).shareOf(NetType.NET_TYPE_LTE)).isNull()
    }

    @Test
    fun theShareDoesNotOverflowOnHugeDurations() {
        val huge = week(
            time = listOf(
                NetTypeTime(NetType.NET_TYPE_LTE, Long.MAX_VALUE),
                NetTypeTime(NetType.NET_TYPE_GSM, Long.MAX_VALUE),
            ),
        )
        val share = huge.shareOf(NetType.NET_TYPE_LTE)
        assertThat(share).isNotNull()
        assertThat(share!!).isAtLeast(0.0)
        assertThat(share).isAtMost(1.0)
    }

    @Test
    fun weekSummaryRejectsBadDaysAndEvents() {
        assertFailsWith<IllegalArgumentException> { week(days = week().days.take(6)) }
        assertFailsWith<IllegalArgumentException> { week(days = week().days.reversed()) }
        assertFailsWith<IllegalArgumentException> {
            week(time = listOf(NetTypeTime(NetType.NET_TYPE_LTE, 1), NetTypeTime(NetType.NET_TYPE_LTE, 2)))
        }
        assertFailsWith<IllegalArgumentException> {
            week(events = listOf(TimelineEvent(1, TimelineEventKind.TOWER_CHANGE, SIM0, tower = testTower())))
        }
        assertFailsWith<IllegalArgumentException> {
            week(events = listOf(incidentEvent(2, Verdict.INFO), incidentEvent(1, Verdict.INFO)))
        }
        assertFailsWith<IllegalArgumentException> { WeekCounts(-1, 0, 0) }
        assertFailsWith<IllegalArgumentException> { NetTypeTime(NetType.NET_TYPE_LTE, -1) }
        assertFailsWith<IllegalArgumentException> { EventMark(-1, Verdict.INFO) }
        assertFailsWith<IllegalArgumentException> {
            WeekDay(weekStart, emptyList(), listOf(EventMark(2, Verdict.INFO), EventMark(1, Verdict.INFO)))
        }
    }

    // Towers

    @Test
    fun towerDetailCountsFailedChecks() {
        val detail = TowerDetail(
            tower = testTower(placeName = null, state = TowerState.UNTRUSTED),
            checks = listOf(
                TrustCheck(TrustCheckKind.SEEN_BEFORE, CheckResult.FAIL),
                TrustCheck(TrustCheckKind.DISTANCE, CheckResult.FAIL),
                TrustCheck(TrustCheckKind.BAND, CheckResult.PASS),
                TrustCheck(TrustCheckKind.NEIGHBOURS, CheckResult.FAIL),
                TrustCheck(TrustCheckKind.ENCRYPTION, CheckResult.FAIL),
            ),
            linkedIncidents = listOf(IncidentId(1)),
            uses = listOf(TowerUse(SIM0, TimeSpan(ATTACK_MS - 420_000, ATTACK_MS + 180_000), NetType.NET_TYPE_GSM)),
            measuredDistanceM = 2_000,
            claimedDistanceM = 300,
        )
        assertThat(detail.failedChecks).isEqualTo(4)
    }

    @Test
    fun towerDetailRejectsDuplicatesAndBadValues() {
        val tower = testTower()
        assertFailsWith<IllegalArgumentException> {
            TowerDetail(
                tower,
                checks = listOf(
                    TrustCheck(TrustCheckKind.BAND, CheckResult.PASS),
                    TrustCheck(TrustCheckKind.BAND, CheckResult.FAIL),
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            TowerDetail(tower, checks = emptyList(), linkedIncidents = listOf(IncidentId(1), IncidentId(1)))
        }
        assertFailsWith<IllegalArgumentException> {
            TowerDetail(tower, checks = emptyList(), uses = listOf(
                TowerUse(SIM0, TimeSpan(10, 20), NetType.NET_TYPE_LTE),
                TowerUse(SIM0, TimeSpan(0, 5), NetType.NET_TYPE_LTE),
            ))
        }
        assertFailsWith<IllegalArgumentException> { TowerDetail(tower, checks = emptyList(), measuredDistanceM = -1) }
        assertFailsWith<IllegalArgumentException> { TowerUse(SimSlot.DEVICE, TimeSpan(0, 1), NetType.NET_TYPE_LTE) }
    }

    @Test
    fun mapTowerNeedsAFullValidPosition() {
        assertThat(MapTower(testTower()).lat).isNull()
        assertThat(MapTower(testTower(), lat = 0.0, lon = 0.0).lon).isEqualTo(0.0)
        assertFailsWith<IllegalArgumentException> { MapTower(testTower(), lat = 1.0) }
        assertFailsWith<IllegalArgumentException> { MapTower(testTower(), lat = 91.0, lon = 0.0) }
        assertFailsWith<IllegalArgumentException> { MapTower(testTower(), lat = 0.0, lon = 181.0) }
        assertFailsWith<IllegalArgumentException> { MapTower(testTower(), lat = Double.NaN, lon = 0.0) }
        assertFailsWith<IllegalArgumentException> { MapTower(testTower(), rangeM = -1) }
    }

    // Radio

    @Test
    fun radioLiveSumsTheCarrierBandwidth() {
        val live = RadioLive(
            sim = SIM0,
            carriers = listOf(
                ComponentCarrier(NetType.NET_TYPE_NR_NSA, band = "n78", bandwidthKhz = 100_000),
                ComponentCarrier(NetType.NET_TYPE_LTE, band = "B3", bandwidthKhz = 20_000, primary = true),
                ComponentCarrier(NetType.NET_TYPE_LTE, band = "B40"),
            ),
            neighbours = listOf(NeighbourCell(NetType.NET_TYPE_NR_NSA, band = "n78", rsrp = -98.0)),
            updatedMs = ATTACK_MS,
        )
        assertThat(live.totalBandwidthKhz).isEqualTo(120_000)
        assertThat(live.serving).isNull()
    }

    @Test
    fun radioLiveRejectsBadValues() {
        assertFailsWith<IllegalArgumentException> { RadioLive(sim = SimSlot.DEVICE, updatedMs = 0) }
        assertFailsWith<IllegalArgumentException> { RadioLive(sim = SIM0, updatedMs = -1) }
        assertFailsWith<IllegalArgumentException> {
            RadioLive(
                sim = SIM0,
                carriers = listOf(
                    ComponentCarrier(NetType.NET_TYPE_LTE, primary = true),
                    ComponentCarrier(NetType.NET_TYPE_LTE, primary = true),
                ),
                updatedMs = 0,
            )
        }
        val otherSimSample = CellSample(
            tsMs = 0, sim = SIM1, netType = NetType.NET_TYPE_LTE, screenOn = true,
        )
        assertFailsWith<IllegalArgumentException> { RadioLive(sim = SIM0, serving = otherSimSample, updatedMs = 0) }
        assertFailsWith<IllegalArgumentException> { ComponentCarrier(NetType.NET_TYPE_LTE, bandwidthKhz = 0) }
        assertFailsWith<IllegalArgumentException> { ComponentCarrier(NetType.NET_TYPE_LTE, arfcn = -1) }
        assertFailsWith<IllegalArgumentException> { NeighbourCell(NetType.NET_TYPE_LTE, rsrp = Double.NaN) }
    }

    // Health

    @Test
    fun coverageGivesTheSeenShare() {
        val week = Coverage(
            from = weekStart,
            to = weekStart.plusDays(6),
            seenMs = 9_999,
            blindSpans = listOf(TimeSpan(ATTACK_MS, ATTACK_MS + 1)),
            measuredFromMs = ATTACK_MS - 5_000,
            measuredToMs = ATTACK_MS + 5_000,
        )
        assertThat(week.blindMs).isEqualTo(1)
        assertThat(week.seenFraction).isWithin(1e-9).of(0.9999)
        val future = Coverage(weekStart, weekStart, seenMs = 0, blindSpans = emptyList(), measuredFromMs = 0, measuredToMs = 0)
        assertThat(future.seenFraction).isNull()
    }

    @Test
    fun coverageRejectsBadValues() {
        assertFailsWith<IllegalArgumentException> { Coverage(weekStart, weekStart.minusDays(1), 0, emptyList(), 0, 0) }
        assertFailsWith<IllegalArgumentException> { Coverage(weekStart, weekStart, -1, emptyList(), 0, 0) }
        assertFailsWith<IllegalArgumentException> {
            Coverage(weekStart, weekStart, 0, listOf(TimeSpan(0, 10), TimeSpan(5, 20)), 0, 20)
        }
        assertFailsWith<IllegalArgumentException> { Coverage(weekStart, weekStart, 0, emptyList(), 10, 5) }
        assertFailsWith<IllegalArgumentException> { Coverage(weekStart, weekStart, 0, emptyList(), -1, 5) }
        // A blind span outside the measured window is refused.
        assertFailsWith<IllegalArgumentException> {
            Coverage(weekStart, weekStart, 0, listOf(TimeSpan(0, 10)), 5, 20)
        }
    }

    @Test
    fun healthStatusRejectsDuplicatesAndBadValues() {
        val ok = HealthStatus(
            monitoring = MonitoringState.LIVE,
            bridge = SourceState.LIVE,
            modemData = SourceState.LIVE,
            sources = listOf(SourceHealth("modem", SourceState.LIVE, lastDataMs = ATTACK_MS)),
            restarts = listOf(ModemRestart(ATTACK_MS, 60_000, placeName = "Office")),
            batteryPercentPerDay = 1.2,
            simServices = listOf(SimServices(SIM0, callForwarding = false), SimServices(SIM1)),
            updatedMs = ATTACK_MS,
        )
        assertThat(ok.simServices[1].callForwarding).isNull()
        assertFailsWith<IllegalArgumentException> {
            ok.copy(sources = listOf(SourceHealth("modem", SourceState.LIVE), SourceHealth("modem", SourceState.OFF)))
        }
        assertFailsWith<IllegalArgumentException> { ok.copy(batteryPercentPerDay = -0.1) }
        assertFailsWith<IllegalArgumentException> { ok.copy(batteryPercentPerDay = Double.NaN) }
        assertFailsWith<IllegalArgumentException> {
            ok.copy(simServices = listOf(SimServices(SIM0), SimServices(SIM0)))
        }
        assertFailsWith<IllegalArgumentException> {
            ok.copy(restarts = listOf(ModemRestart(2, 1), ModemRestart(1, 1)))
        }
        assertFailsWith<IllegalArgumentException> { ok.copy(updatedMs = -1) }
        assertFailsWith<IllegalArgumentException> { SourceHealth(" ", SourceState.LIVE) }
        assertFailsWith<IllegalArgumentException> { ModemRestart(0, -1) }
        assertFailsWith<IllegalArgumentException> { SimServices(SimSlot.DEVICE) }
    }

    // Protection

    private fun policy(sim: SimSlot, level: Level, lockdown: Boolean = false): PolicyState = PolicyState(
        sim = sim,
        level = level,
        lockdown = if (lockdown) ActiveLockdown(LockdownEnd.UNTIL_STOPPED, startedMs = ATTACK_MS) else null,
        updatedMs = ATTACK_MS,
    )

    private fun protection(
        vararg policies: PolicyState,
    ): ProtectionState = ProtectionState(
        policies = policies.toList(),
        shields = emptyList(),
        updatedMs = 0,
    )

    @Test
    fun aDeviceLockdownWinsOverEverySimPolicy() {
        val state = protection(policy(SimSlot.DEVICE, Level.WATCH, lockdown = true), policy(SIM0, Level.GUARD))
        assertThat(state.effectiveLevel(SIM0)).isEqualTo(Level.LOCKDOWN)
        assertThat(state.effectiveLevel(SIM1)).isEqualTo(Level.LOCKDOWN)
    }

    @Test
    fun aSimPolicyWinsOverTheDevicePolicyWithNoLockdown() {
        val state = protection(policy(SimSlot.DEVICE, Level.WATCH), policy(SIM0, Level.GUARD))
        assertThat(state.effectiveLevel(SIM0)).isEqualTo(Level.GUARD)
        assertThat(state.effectiveLevel(SIM1)).isEqualTo(Level.WATCH)
        assertThat(state.effectiveLevel(SimSlot.DEVICE)).isEqualTo(Level.WATCH)
    }

    @Test
    fun aSimLockdownAppliesOnlyToThatSim() {
        val state = protection(policy(SimSlot.DEVICE, Level.WATCH), policy(SIM0, Level.GUARD, lockdown = true))
        assertThat(state.effectiveLevel(SIM0)).isEqualTo(Level.LOCKDOWN)
        assertThat(state.effectiveLevel(SIM1)).isEqualTo(Level.WATCH)
    }

    @Test
    fun noStoredPolicyGivesNoLevel() {
        assertThat(protection().effectiveLevel(SIM0)).isNull()
        assertThat(protection(policy(SIM1, Level.GUARD)).effectiveLevel(SIM0)).isNull()
    }

    @Test
    fun protectionStateRejectsDuplicatesAndBadValues() {
        assertFailsWith<IllegalArgumentException> { protection(policy(SIM0, Level.GUARD), policy(SIM0, Level.WATCH)) }
        val shield = ShieldState("block_2g", sim = SIM0, enabled = true, available = true)
        assertFailsWith<IllegalArgumentException> {
            ProtectionState(emptyList(), listOf(shield, shield), updatedMs = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            ProtectionState(
                emptyList(), emptyList(),
                blockedPerDay = listOf(DayCount(day, 1), DayCount(day, 2)), updatedMs = 0,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            ShieldState("block_2g", sim = SimSlot.DEVICE, enabled = true, available = true)
        }
        assertFailsWith<IllegalArgumentException> { ShieldState(" ", enabled = true, available = true) }
        assertFailsWith<IllegalArgumentException> { DayCount(day, -1) }
    }

    @Test
    fun aShieldIsActiveOnlyWhenOnAndAvailable() {
        val lostRoot = ShieldState("block_2g", enabled = true, available = false, blockedThisWeek = 1)
        val off = ShieldState("hide_sim_id", enabled = false, available = true)
        val on = ShieldState("require_encryption", enabled = true, available = true)
        val state = ProtectionState(
            emptyList(), listOf(lostRoot, off, on),
            blockedPerDay = listOf(DayCount(day.minusDays(1), 0), DayCount(day, 1)),
            updatedMs = 0,
        )
        assertThat(lostRoot.active).isFalse()
        assertThat(state.activeShields).isEqualTo(1)
        assertThat(state.blockedThisWeek).isEqualTo(1)
    }

    // Towers, continued

    @Test
    fun aTowerDetailCannotHoldANonCanonicalKey() {
        // A detail needs a tower reference with a canonical key, so a reader cannot emit a detail
        // for a non-canonical key. It emits null.
        listOf("NET_TYPE_LTE:001-01:1:256", "lte:001-01:01:256", "", "lte:001-1:1:256").forEach { key ->
            assertFailsWith<IllegalArgumentException> { testTower(cellKey = key) }
        }
    }

    // Downloads

    @Test
    fun downloadTotalsCountBlockedRequestsInsideAllRequests() {
        assertThat(DownloadTotals.EMPTY.requests).isEqualTo(0)
        assertThat(DownloadTotals(requests = 3, blocked = 3, bytesIn = 0, bytesOut = 0).blocked).isEqualTo(3)
        assertFailsWith<IllegalArgumentException> { DownloadTotals(1, 2, 0, 0) }
        assertFailsWith<IllegalArgumentException> { DownloadTotals(-1, 0, 0, 0) }
        assertFailsWith<IllegalArgumentException> { DownloadTotals(0, 0, -1, 0) }
    }
}
