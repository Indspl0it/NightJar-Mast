package dev.nightjar.mast.core.api.read.fakes

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineEventKind
import dev.nightjar.mast.core.api.read.TowerFilter
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType
import org.junit.Test

/** The seeded fakes show the numbers of the design reference screens. */
class DesignSeedTest {
    private val today = DesignSeed.TODAY
    private val todaySpan = TimeSpan(DesignSeed.at(today, 0, 0), DesignSeed.NOW_MS + 1)

    @Test
    fun attackIsAt1402OnSaturdayAndPagingSpikeIs142MinutesEarlier() {
        assertThat(DesignSeed.ATTACK_MS).isEqualTo(DesignSeed.at(today, 14, 2))
        assertThat(DesignSeed.dayOf(DesignSeed.ATTACK_MS)).isEqualTo(LocalDate.of(2026, 11, 21))
        assertThat(today.dayOfWeek).isEqualTo(DayOfWeek.SATURDAY)
        assertThat(DesignSeed.PAGING_SPIKE_MS).isEqualTo(DesignSeed.at(today, 11, 40))
        assertThat(DesignSeed.ATTACK_MS - DesignSeed.PAGING_SPIKE_MS).isEqualTo(142 * DesignSeed.MINUTE_MS)
    }

    @Test
    fun statusFeedShowsTheAttackDayWithOneRowForEachCheckAndSim() = runTest {
        FakeVerdictFeed.seeded().status().test {
            val status = awaitItem()
            assertThat(status.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
            assertThat(status.leadIncident).isEqualTo(DesignSeed.ATTACK_INCIDENT)
            assertThat(status.protectedByAction).isTrue()
            assertThat(status.monitoring).isEqualTo(MonitoringState.LIVE)
            assertThat(status.checks).hasSize(CheckKind.entries.size * 2)
            val states = status.checks.associate { (it.kind to it.sim) to it.state }
            assertThat(states[CheckKind.ENCRYPTION to DesignSeed.SIM_1]).isEqualTo(CheckState.FLAGGED)
            assertThat(states[CheckKind.ENCRYPTION to DesignSeed.SIM_2]).isEqualTo(CheckState.CLEAR)
            assertThat(states[CheckKind.NETWORK_TYPE to DesignSeed.SIM_1]).isEqualTo(CheckState.FLAGGED)
            assertThat(states[CheckKind.IDENTITY_REQUESTS to DesignSeed.SIM_1]).isEqualTo(CheckState.CLEAR)
            assertThat(states[CheckKind.IDENTITY_REQUESTS to DesignSeed.SIM_2]).isEqualTo(CheckState.CLEAR)

            val encryption = status.checks.single { it.kind == CheckKind.ENCRYPTION && it.sim == DesignSeed.SIM_1 }
            assertThat(encryption.durationMs).isEqualTo(3 * DesignSeed.MINUTE_MS)
            val drop = status.checks.single { it.kind == CheckKind.NETWORK_TYPE && it.sim == DesignSeed.SIM_1 }
            assertThat(drop.atMs).isEqualTo(DesignSeed.ATTACK_MS)
            assertThat(drop.fromNetType).isEqualTo(NetType.NET_TYPE_NR_NSA)
            assertThat(drop.toNetType).isEqualTo(NetType.NET_TYPE_GSM)
            assertThat(status.sims.map { it.carrierName }).containsExactly(DesignSeed.CARRIER_1, DesignSeed.CARRIER_2)
            assertThat(status.sims.all { it.encrypted == true && it.netType == NetType.NET_TYPE_NR_NSA }).isTrue()
        }
    }

    @Test
    fun otherStatusSeedsCoverAllClearPartlyBlindAndStarting() {
        val clear = DesignSeed.statusAllClear()
        assertThat(clear.verdict).isNull()
        assertThat(clear.checks.all { it.state == CheckState.CLEAR }).isTrue()

        val partlyBlind = DesignSeed.statusPartlyBlind()
        assertThat(partlyBlind.verdict).isNull()
        assertThat(partlyBlind.monitoring).isEqualTo(MonitoringState.DEGRADED)
        val notSeen = partlyBlind.checks.filter { it.state == CheckState.NOT_SEEN }
        assertThat(notSeen.map { it.kind }.toSet()).containsExactly(CheckKind.ENCRYPTION)
        assertThat(notSeen.map { it.sim }).containsExactly(DesignSeed.SIM_1, DesignSeed.SIM_2)

        val starting = DesignSeed.statusStarting()
        assertThat(starting.monitoring).isEqualTo(MonitoringState.STARTING)
        assertThat(starting.checks.all { it.state == CheckState.NOT_SEEN }).isTrue()
        assertThat(FakeVerdictFeed().current).isEqualTo(starting)
    }

    @Test
    fun incidentReaderHoldsTheAttackWithItsFindingsAndTheBlock() = runTest {
        val reader = FakeIncidentReader.seeded()
        val attack = reader.incident(DesignSeed.ATTACK_INCIDENT).first()
        assertThat(attack).isNotNull()
        checkNotNull(attack)
        assertThat(attack.type).isEqualTo(IncidentType.FORCED_2G)
        assertThat(attack.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(attack.startEpochMs).isEqualTo(DesignSeed.ATTACK_MS)
        assertThat(attack.endEpochMs).isLessThan(DesignSeed.at(today, 14, 5))
        assertThat(attack.sims).containsExactly(DesignSeed.SIM_1)
        assertThat(attack.signals.map { it.signalClass }).containsExactly(
            SignalClass.STRONG,
            SignalClass.WEAK,
            SignalClass.MEDIUM,
            SignalClass.STRONG,
        )
        assertThat(attack.foldCount).isEqualTo(4)
        assertThat(attack.actionsTaken).containsExactly(DesignSeed.BLOCK_2G_TXN)
        assertThat(attack.cells.map { CellKeys.fromProto(it) }).containsExactly(DesignSeed.ATTACK_CELL)

        val recent = reader.recent(10).first()
        assertThat(recent.map { it.id }).containsExactly(
            DesignSeed.ATTACK_INCIDENT,
            DesignSeed.PAGING_INCIDENT,
            DesignSeed.TUESDAY_INCIDENT,
            DesignSeed.EARLIER_INCIDENT,
        ).inOrder()
    }

    @Test
    fun timelineShowsTodayAndTheFourteenDayStrip() = runTest {
        val reader = FakeTimelineReader.seeded()
        val day = reader.day(today).first()
        assertThat(day.incidentCount(Verdict.LIKELY_ATTACK)).isEqualTo(1)
        assertThat(day.incidentCount(Verdict.WORTH_A_LOOK)).isEqualTo(1)
        val towersUsed = day.tracks.flatMap { track -> track.towers.map { it.tower.cellKey } }.toSet()
        assertThat(towersUsed).hasSize(6)
        val attackEvent = day.events.single {
            it.kind == TimelineEventKind.INCIDENT && it.incidentId == DesignSeed.ATTACK_INCIDENT
        }
        assertThat(attackEvent.atMs).isEqualTo(DesignSeed.ATTACK_MS)
        assertThat(attackEvent.protectedByAction).isTrue()
        val tracks = day.tracks.associateBy { it.sim }
        val twoG = tracks.getValue(DesignSeed.SIM_1).segments.single { it.netType == NetType.NET_TYPE_GSM }
        assertThat(twoG.span).isEqualTo(DesignSeed.span(today, 14, 2, 14, 5))

        val marks = reader.marks(DesignSeed.STRIP_START, today).first()
        assertThat(marks).hasSize(14)
        assertThat(marks.all { it.monitored }).isTrue()
        val flagged = marks.filter { it.verdict != null }.associate { it.day.dayOfMonth to it.verdict }
        assertThat(flagged).containsExactly(
            8,
            Verdict.WORTH_A_LOOK,
            17,
            Verdict.WORTH_A_LOOK,
            21,
            Verdict.LIKELY_ATTACK,
        )
        assertThat(marks.count { it.verdict == null }).isEqualTo(11)

        val friday = reader.day(DesignSeed.RESTART_DAY).first()
        assertThat(friday.blindSpans).containsExactly(DesignSeed.span(DesignSeed.RESTART_DAY, 22, 15, 22, 16))
    }

    @Test
    fun weekSummaryMatchesTheWeekScreen() = runTest {
        val week = FakeWeekSummaryReader.seeded().week(DesignSeed.WEEK_START).first()
        assertThat(week.counts.attacksBlocked).isEqualTo(1)
        assertThat(week.counts.worthALook).isEqualTo(2)
        assertThat(week.counts.newTowers).isEqualTo(2)
        assertThat(week.previousCounts?.attacksBlocked).isEqualTo(0)
        assertThat(week.previousCounts?.worthALook).isEqualTo(1)
        assertThat(week.previousCounts?.newTowers).isEqualTo(4)
        assertThat(percent(week.shareOf(NetType.NET_TYPE_NR_NSA))).isEqualTo(81)
        assertThat(percent(week.shareOf(NetType.NET_TYPE_LTE))).isEqualTo(17)
        assertThat(percent(week.shareOf(NetType.NET_TYPE_UMTS))).isEqualTo(1)
        val twoG = week.timeOnNetwork.single { it.netType == NetType.NET_TYPE_GSM }
        assertThat(twoG.durationMs).isEqualTo(3 * DesignSeed.MINUTE_MS)
        assertThat(week.blindMs).isEqualTo(DesignSeed.MINUTE_MS)
        assertThat(week.events.map { it.incidentId }).containsExactly(
            DesignSeed.TUESDAY_INCIDENT,
            DesignSeed.PAGING_INCIDENT,
            DesignSeed.ATTACK_INCIDENT,
        ).inOrder()
        assertThat(week.events.last().protectedByAction).isTrue()
        assertThat(week.days.last().marks.map { it.atMs })
            .containsExactly(DesignSeed.PAGING_SPIKE_MS, DesignSeed.ATTACK_MS)
            .inOrder()
    }

    @Test
    fun towerReaderHoldsTheUntrustedTowerOfTheAttack() = runTest {
        val reader = FakeTowerReader.seeded()
        val tower = reader.tower(DesignSeed.ATTACK_CELL).first()
        checkNotNull(tower)
        assertThat(tower.tower.cellKey).isEqualTo(DesignSeed.ATTACK_CELL)
        assertThat(tower.checks).hasSize(5)
        assertThat(tower.failedChecks).isEqualTo(4)
        assertThat(tower.measuredDistanceM).isEqualTo(2_000)
        assertThat(tower.claimedDistanceM).isEqualTo(300)
        assertThat(tower.linkedIncidents).containsExactly(DesignSeed.ATTACK_INCIDENT)
        assertThat(tower.uses.sumOf { it.span.durationMs }).isEqualTo(4 * DesignSeed.MINUTE_MS)

        val all = reader.towers(TowerFilter.ALL, todaySpan).first()
        assertThat(all).hasSize(6)
        assertThat(all.first().tower.cellKey).isIn(listOf(DesignSeed.HOME_CELL, DesignSeed.OFFICE_CELL_2))
        assertThat(reader.towers(TowerFilter.NEW, todaySpan).first().map { it.tower.cellKey })
            .containsExactly(DesignSeed.ATTACK_CELL)
        assertThat(reader.towers(TowerFilter.ALERTS, todaySpan).first().map { it.tower.cellKey })
            .containsExactly(DesignSeed.ATTACK_CELL)
    }

    @Test
    fun radioFeedShowsSim1OnTheHomeTower() = runTest {
        val feed = FakeRadioLiveFeed.seeded()
        val live = feed.live(DesignSeed.SIM_1).first()
        assertThat(live.serving?.rsrp).isEqualTo(-92.0)
        assertThat(live.serving?.rsrq).isEqualTo(-11.0)
        assertThat(live.serving?.sinr).isEqualTo(13.0)
        assertThat(live.tower?.cellKey).isEqualTo(DesignSeed.HOME_CELL)
        assertThat(live.totalBandwidthKhz).isEqualTo(120_000L)
        assertThat(live.neighbours).hasSize(4)
        assertThat(live.stale).isFalse()

        val hour = TimeSpan(DesignSeed.NOW_MS - 60 * DesignSeed.MINUTE_MS, DesignSeed.NOW_MS + 1)
        val history = feed.signalHistory(DesignSeed.SIM_1, hour).first()
        assertThat(history).hasSize(61)
        assertThat(history.count { it.netType == NetType.NET_TYPE_GSM }).isEqualTo(3)
    }

    @Test
    fun healthFeedShowsTheRestartAndTheBlindMinute() = runTest {
        val feed = FakeHealthFeed.seeded()
        val health = feed.health().first()
        assertThat(health.monitoring).isEqualTo(MonitoringState.LIVE)
        assertThat(health.restarts.single().atMs).isEqualTo(DesignSeed.at(DesignSeed.RESTART_DAY, 22, 15))
        assertThat(health.restarts.single().placeName).isEqualTo("Office")
        assertThat(health.batteryPercentPerDay).isEqualTo(1.2)
        assertThat(health.simServices.all { it.callForwarding == false }).isTrue()

        val coverage = feed.coverage(DesignSeed.WEEK_START, today).first()
        assertThat(coverage.blindMs).isEqualTo(DesignSeed.MINUTE_MS)
        // The screen rounds this to 99.99%.
        assertThat((checkNotNull(coverage.seenFraction) * 10_000).roundToInt()).isEqualTo(9_999)
    }

    @Test
    fun protectionShowsGuardAndDeviceLockdownWins() = runTest {
        val state = FakeProtectionStateReader.seeded().state().first()
        assertThat(state.shields).hasSize(6)
        assertThat(state.activeShields).isEqualTo(5)
        assertThat(state.blockedThisWeek).isEqualTo(1L)
        assertThat(state.placesCount).isEqualTo(2)
        assertThat(state.modemSettingsLocked).isEqualTo(3)
        assertThat(state.effectiveLevel(DesignSeed.SIM_1)).isEqualTo(Level.GUARD)

        val lockdown = DesignSeed.protectionDeviceLockdown()
        assertThat(lockdown.policies.single { it.sim == DesignSeed.SIM_2 }.level).isEqualTo(Level.WATCH)
        assertThat(lockdown.effectiveLevel(DesignSeed.SIM_1)).isEqualTo(Level.LOCKDOWN)
        assertThat(lockdown.effectiveLevel(DesignSeed.SIM_2)).isEqualTo(Level.LOCKDOWN)
    }

    @Test
    fun journalAndDownloadLogMatchTheSeed() = runTest {
        val journal = FakeJournalReader.seeded()
        assertThat(journal.forIncident(DesignSeed.ATTACK_INCIDENT).first().map { it.txnId })
            .containsExactly(DesignSeed.BLOCK_2G_TXN)
        assertThat(journal.revertible().first().map { it.txnId.value }).containsExactly(1L, 2L).inOrder()
        assertThat(journal.recent(10).first().map { it.txnId.value }).containsExactly(1L, 3L, 2L).inOrder()

        val downloads = FakeDownloadLogReader.seeded()
        val totals = downloads.totals(TimeSpan(DesignSeed.at(DesignSeed.RESTART_DAY, 0, 0), DesignSeed.NOW_MS)).first()
        assertThat(totals.requests).isEqualTo(4)
        assertThat(totals.blocked).isEqualTo(1)
        assertThat(totals.bytesOut).isEqualTo(0L)
        assertThat(totals.bytesIn).isEqualTo(182_400L + 48_210L + 51_870L)
    }

    @Test
    fun seedUsesTheTestNetworkOnly() {
        val keys = DesignSeed.towers().map { it.second.tower.cellKey }
        assertThat(keys).hasSize(8)
        keys.forEach { key ->
            val proto = DesignSeed.cell(key)
            assertThat(proto.mcc).isEqualTo(DesignSeed.TEST_MCC)
            assertThat(proto.mnc).isEqualTo(DesignSeed.TEST_MNC)
        }
        val incidentCells = DesignSeed.incidents().flatMap { it.cells }
        assertThat(incidentCells.all { it.mcc == DesignSeed.TEST_MCC && it.mnc == DesignSeed.TEST_MNC }).isTrue()
    }

    @Test
    fun eachCreateReturnsIndependentFakes() = runTest {
        val first = DesignReadFakes.create()
        val second = DesignReadFakes.create()
        first.verdictFeed.setStatus(DesignSeed.statusAllClear())
        assertThat(first.verdictFeed.status().first().verdict).isNull()
        assertThat(second.verdictFeed.status().first().verdict).isEqualTo(Verdict.LIKELY_ATTACK)
    }

    private fun percent(share: Double?): Int = (checkNotNull(share) * 100).roundToInt()
}
