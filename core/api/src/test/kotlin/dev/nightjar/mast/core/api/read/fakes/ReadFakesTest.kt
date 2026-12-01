package dev.nightjar.mast.core.api.read.fakes

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.entity.DownloadLogEntry
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.DownloadTotals
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.SimTrack
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.TowerFilter
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import java.time.LocalDate
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType
import org.junit.Test

/** Behaviour and edge cases of the read fakes, beyond the seed data. */
class ReadFakesTest {
    private val today = DesignSeed.TODAY

    // Verdict feed.

    @Test
    fun verdictFeedEmitsCurrentValueFirstAndSkipsEqualValues() = runTest {
        val feed = FakeVerdictFeed.seeded()
        feed.status().test {
            assertThat(awaitItem()).isEqualTo(DesignSeed.statusAttack())
            feed.setStatus(DesignSeed.statusAttack())
            feed.setStatus(DesignSeed.statusAllClear())
            assertThat(awaitItem()).isEqualTo(DesignSeed.statusAllClear())
            expectNoEvents()
        }
    }

    // Incident reader.

    @Test
    fun incidentReaderRejectsABadLimitAtTheCall() {
        val reader = FakeIncidentReader.seeded()
        assertFailsWith<IllegalArgumentException> { reader.recent(0) }
        assertFailsWith<IllegalArgumentException> { reader.recent(-1) }
    }

    @Test
    fun incidentReaderCapsListsAndOrdersTiesById() = runTest {
        val base = DesignSeed.attackIncident()
        val many = (1L..(ReadLimits.MAX_ITEMS + 1).toLong()).map { id ->
            base.copy(id = IncidentId(id), startEpochMs = DesignSeed.ATTACK_MS)
        }
        val reader = FakeIncidentReader(many)
        val recent = reader.recent(Int.MAX_VALUE).first()
        assertThat(recent).hasSize(ReadLimits.MAX_ITEMS)
        assertThat(recent.first().id.value).isEqualTo(ReadLimits.MAX_ITEMS + 1L)
        val span = TimeSpan(DesignSeed.ATTACK_MS, DesignSeed.ATTACK_MS + 1)
        assertThat(reader.incidents(span).first()).hasSize(ReadLimits.MAX_ITEMS)
        assertThat(reader.recent(1).first().single().id.value).isEqualTo(ReadLimits.MAX_ITEMS + 1L)
    }

    @Test
    fun incidentReaderSpanExcludesItsEndAndUnknownIdIsNull() = runTest {
        val reader = FakeIncidentReader.seeded()
        val endsAtAttack = TimeSpan(DesignSeed.at(today, 0, 0), DesignSeed.ATTACK_MS)
        assertThat(reader.incidents(endsAtAttack).first().map { it.id }).containsExactly(DesignSeed.PAGING_INCIDENT)
        assertThat(reader.incidents(TimeSpan(0, 0)).first()).isEmpty()
        assertThat(reader.incident(IncidentId(999)).first()).isNull()
    }

    @Test
    fun incidentReaderEmitsChangesAndNullAfterRemove() = runTest {
        val reader = FakeIncidentReader.seeded()
        reader.incident(DesignSeed.ATTACK_INCIDENT).test {
            assertThat(awaitItem()?.reviewed).isFalse()
            reader.upsert(DesignSeed.attackIncident().copy(reviewed = true))
            assertThat(awaitItem()?.reviewed).isTrue()
            reader.upsert(DesignSeed.pagingIncident().copy(reviewed = true))
            expectNoEvents()
            reader.remove(DesignSeed.ATTACK_INCIDENT)
            assertThat(awaitItem()).isNull()
            reader.remove(DesignSeed.ATTACK_INCIDENT)
            expectNoEvents()
        }
    }

    @Test
    fun incidentReaderRejectsDuplicateIds() {
        val incident = DesignSeed.attackIncident()
        assertFailsWith<IllegalArgumentException> { FakeIncidentReader(listOf(incident, incident)) }
        val reader = FakeIncidentReader()
        assertFailsWith<IllegalArgumentException> { reader.setIncidents(listOf(incident, incident)) }
        assertThat(reader.all).isEmpty()
    }

    // Incident stream.

    @Test
    fun incidentStreamDoesNotReplayAndKeepsOrder() = runTest {
        val stream = FakeIncidentStream()
        val updates = DesignSeed.attackUpdates()
        // Nobody collects yet: the update is lost.
        assertThat(stream.tryEmit(updates.first())).isTrue()
        stream.updates().test {
            stream.subscriberCount.first { it > 0 }
            stream.emitSeedAttack()
            val received = listOf(awaitItem(), awaitItem(), awaitItem())
            assertThat(received).isEqualTo(updates)
            assertThat(received.map { it.change }).containsExactly(
                IncidentChange.OPENED,
                IncidentChange.UPDATED,
                IncidentChange.CLOSED,
            ).inOrder()
            assertThat(received.map { it.raisedVerdict }).containsExactly(true, true, false).inOrder()
            expectNoEvents()
        }
    }

    // Timeline reader.

    @Test
    fun timelineReaderRejectsBadRangesAtTheCall() {
        val reader = FakeTimelineReader.seeded()
        assertFailsWith<IllegalArgumentException> { reader.marks(today, today.minusDays(1)) }
        assertFailsWith<IllegalArgumentException> { reader.marks(today, today.plusDays(ReadLimits.MAX_DAYS)) }
    }

    @Test
    fun timelineReaderMarksDaysWithNoDataAsNotMonitored() = runTest {
        val reader = FakeTimelineReader.seeded()
        val unknown = LocalDate.of(2026, 1, 1)
        val day = reader.day(unknown).first()
        assertThat(day.tracks).isEmpty()
        assertThat(day.events).isEmpty()
        assertThat(day.blindSpans).containsExactly(TimeSpan(DesignSeed.at(unknown, 0, 0), DesignSeed.at(unknown, 24, 0)))
        val tomorrow = reader.day(today.plusDays(1)).first()
        assertThat(tomorrow.blindSpans).isEmpty()
        assertThat(reader.marks(unknown, unknown).first().single().monitored).isFalse()

        // A track with no segment and no event is not monitoring either.
        val emptyTrack = SimTrack(DesignSeed.SIM_1, segments = emptyList(), towers = emptyList())
        reader.setDay(TimelineDay(unknown, listOf(emptyTrack), emptyList()))
        val mark = reader.marks(unknown, unknown).first().single()
        assertThat(mark.monitored).isFalse()
        assertThat(mark.verdict).isNull()

        reader.removeDay(today)
        assertThat(reader.marks(today, today).first().single().monitored).isFalse()
        val longest = reader.marks(today, today.plusDays(ReadLimits.MAX_DAYS - 1)).first()
        assertThat(longest).hasSize(ReadLimits.MAX_DAYS.toInt())
    }

    // Week summary reader.

    @Test
    fun weekReaderGivesAnEmptyWeekWhenItHasNoData() = runTest {
        val start = LocalDate.of(2026, 12, 2)
        val week = FakeWeekSummaryReader.seeded().week(start).first()
        assertThat(week.days.map { it.day }).isEqualTo((0L until 7L).map { start.plusDays(it) })
        assertThat(week.days.all { it.segments.isEmpty() && it.marks.isEmpty() }).isTrue()
        assertThat(week.counts.attacksBlocked + week.counts.worthALook + week.counts.newTowers).isEqualTo(0)
        assertThat(week.previousCounts).isNull()
        assertThat(week.timeOnNetwork).isEmpty()
        assertThat(week.shareOf(NetType.NET_TYPE_LTE)).isNull()
        assertThat(week.events).isEmpty()
        // A week still to come has no blind time.
        assertThat(week.blindMs).isEqualTo(0L)
        assertThat(DesignSeed.week(DesignSeed.PREVIOUS_WEEK_START).previousCounts).isNull()

        // A past week with no data is blind for all of its time, never quiet.
        val reader = FakeWeekSummaryReader.seeded()
        val past = LocalDate.of(2026, 10, 1)
        assertThat(reader.week(past).first().blindMs).isEqualTo(7 * 24 * 60 * DesignSeed.MINUTE_MS)
        // A week with no data that holds now is blind up to now only.
        val current = LocalDate.of(2026, 11, 19)
        assertThat(reader.week(current).first().blindMs).isEqualTo(DesignSeed.NOW_MS - DesignSeed.at(current, 0, 0))
    }

    // Tower reader.

    @Test
    fun towerReaderGivesNullForBadOrUnknownKeysWithoutThrowing() = runTest {
        val reader = FakeTowerReader.seeded()
        assertThat(reader.tower("").first()).isNull()
        assertThat(reader.tower("lte:001-01:01:5").first()).isNull()
        assertThat(reader.tower("LTE:001-01:1:5").first()).isNull()
        assertThat(reader.tower("lte:001-01:1:5").first()).isNull()
        reader.removeTower(DesignSeed.ATTACK_CELL)
        assertThat(reader.tower(DesignSeed.ATTACK_CELL).first()).isNull()
    }

    @Test
    fun towerReaderRejectsMismatchedPairsAndDuplicates() {
        val (homeMap, homeDetail) = DesignSeed.towers().first()
        val (_, officeDetail) = DesignSeed.towers()[1]
        val reader = FakeTowerReader()
        assertFailsWith<IllegalArgumentException> { reader.setTower(homeMap, officeDetail) }
        val duplicate = listOf(homeMap to homeDetail, homeMap to homeDetail)
        assertFailsWith<IllegalArgumentException> { FakeTowerReader(duplicate) }
    }

    @Test
    fun towerReaderListsOnlyTowersUsedInTheSpan() = runTest {
        val reader = FakeTowerReader.seeded()
        val night = TimeSpan(DesignSeed.at(today, 1, 0), DesignSeed.at(today, 2, 0))
        assertThat(reader.towers(TowerFilter.ALL, night).first().map { it.tower.cellKey })
            .containsExactly(DesignSeed.HOME_CELL, DesignSeed.HOME_CELL_2)
        assertThat(reader.towers(TowerFilter.ALERTS, night).first()).isEmpty()
        val future = TimeSpan(DesignSeed.NOW_MS + 1, DesignSeed.NOW_MS + 2)
        assertThat(reader.towers(TowerFilter.ALL, future).first()).isEmpty()
        val tuesday = TimeSpan(DesignSeed.at(DesignSeed.TUESDAY, 0, 0), DesignSeed.at(DesignSeed.TUESDAY, 24, 0))
        assertThat(reader.towers(TowerFilter.NEW, tuesday).first().map { it.tower.cellKey })
            .containsExactly(DesignSeed.TUESDAY_CELL)
    }

    // Radio live feed.

    @Test
    fun radioFeedRejectsTheDeviceSlotAtTheCall() {
        val feed = FakeRadioLiveFeed.seeded()
        val span = TimeSpan(0, 1)
        assertFailsWith<IllegalArgumentException> { feed.live(SimSlot.DEVICE) }
        assertFailsWith<IllegalArgumentException> { feed.signalHistory(SimSlot.DEVICE, span) }
        assertFailsWith<IllegalArgumentException> { feed.markStale(SimSlot.DEVICE) }
    }

    @Test
    fun radioFeedGivesAStaleEmptyStateForAnUnknownSimAndKeepsTheLastStateWhenStale() = runTest {
        val feed = FakeRadioLiveFeed.seeded()
        val unknown = feed.live(SimSlot(3)).first()
        assertThat(unknown.stale).isTrue()
        assertThat(unknown.serving).isNull()
        assertThat(unknown.updatedMs).isEqualTo(0L)

        feed.live(DesignSeed.SIM_1).test {
            val before = awaitItem()
            feed.markStale(DesignSeed.SIM_1)
            val after = awaitItem()
            assertThat(after.stale).isTrue()
            assertThat(after.copy(stale = false)).isEqualTo(before)
            feed.markStale(DesignSeed.SIM_1)
            expectNoEvents()
        }
        feed.markStale(SimSlot(3))
        assertThat(feed.live(SimSlot(3)).first().updatedMs).isEqualTo(0L)
    }

    @Test
    fun radioHistoryKeepsTheNewestSamplesInTimeOrder() = runTest {
        val feed = FakeRadioLiveFeed()
        val template = DesignSeed.signalSamples(DesignSeed.SIM_1).first()
        val count = ReadLimits.MAX_ITEMS + 10
        // Added newest first, to check the sort.
        feed.addSamples((count - 1 downTo 0).map { template.copy(tsMs = it.toLong()) })
        val history = feed.signalHistory(DesignSeed.SIM_1, TimeSpan(0, Long.MAX_VALUE)).first()
        assertThat(history).hasSize(ReadLimits.MAX_ITEMS)
        assertThat(history.first().tsMs).isEqualTo(10L)
        assertThat(history.map { it.tsMs }).isInOrder()
        assertThat(feed.signalHistory(DesignSeed.SIM_2, TimeSpan(0, Long.MAX_VALUE)).first()).isEmpty()
        feed.clearSamples()
        assertThat(feed.signalHistory(DesignSeed.SIM_1, TimeSpan(0, Long.MAX_VALUE)).first()).isEmpty()
    }

    // Health feed.

    @Test
    fun healthFeedRejectsBadRangesAndCountsBlindAndFutureTime() = runTest {
        val feed = FakeHealthFeed.seeded()
        assertFailsWith<IllegalArgumentException> { feed.coverage(today, today.minusDays(1)) }
        assertFailsWith<IllegalArgumentException> { feed.coverage(today, today.plusDays(ReadLimits.MAX_DAYS)) }

        val future = feed.coverage(today.plusDays(1), today.plusDays(2)).first()
        assertThat(future.seenMs).isEqualTo(0L)
        assertThat(future.blindSpans).isEmpty()
        assertThat(future.seenFraction).isNull()

        // Time before monitoring started is blind.
        val october = feed.coverage(LocalDate.of(2026, 10, 31), LocalDate.of(2026, 10, 31)).first()
        assertThat(october.seenMs).isEqualTo(0L)
        assertThat(october.blindMs).isEqualTo(24 * 60 * DesignSeed.MINUTE_MS)

        val todayCoverage = feed.coverage(today, today).first()
        assertThat(todayCoverage.seenMs).isEqualTo(DesignSeed.NOW_MS - DesignSeed.at(today, 0, 0))
    }

    @Test
    fun coverageModelMergesTouchingSpansAndRejectsUnorderedSpans() {
        val day = LocalDate.of(2026, 11, 10)
        val model = FakeHealthFeed.CoverageModel(
            monitoredSinceMs = DesignSeed.at(day, 1, 0),
            nowMs = DesignSeed.at(day, 24, 0),
            blindSpans = listOf(DesignSeed.span(day, 1, 0, 2, 0)),
        )
        val coverage = model.coverage(day, day, DesignSeed.ZONE)
        // Midnight to 01:00 (before monitoring) and 01:00 to 02:00 merge into one span.
        assertThat(coverage.blindSpans).containsExactly(DesignSeed.span(day, 0, 0, 2, 0))
        assertThat(coverage.seenMs).isEqualTo(22 * 60 * DesignSeed.MINUTE_MS)
        assertFailsWith<IllegalArgumentException> {
            FakeHealthFeed.CoverageModel(0, 0, listOf(DesignSeed.span(day, 3, 0, 4, 0), DesignSeed.span(day, 1, 0, 2, 0)))
        }
        assertFailsWith<IllegalArgumentException> { FakeHealthFeed.CoverageModel(-1, 0, emptyList()) }
    }

    @Test
    fun healthFeedEmitsNewHealthAndStartsUnknown() = runTest {
        val feed = FakeHealthFeed()
        feed.health().test {
            assertThat(awaitItem()).isEqualTo(FakeHealthFeed.startingHealth())
            feed.setHealth(DesignSeed.health())
            assertThat(awaitItem()).isEqualTo(DesignSeed.health())
        }
        assertThat(feed.coverage(today, today).first().seenMs).isEqualTo(0L)
    }

    // Protection state reader.

    @Test
    fun protectionReaderStartsWithNoPolicy() = runTest {
        val reader = FakeProtectionStateReader()
        reader.state().test {
            val first = awaitItem()
            assertThat(first.effectiveLevel(DesignSeed.SIM_1)).isNull()
            reader.setState(DesignSeed.protectionDeviceLockdown())
            assertThat(awaitItem().effectiveLevel(DesignSeed.SIM_2)).isEqualTo(Level.LOCKDOWN)
        }
    }

    // Journal reader.

    @Test
    fun journalReaderRejectsABadLimitAndGivesNullForUnknownIds() = runTest {
        val reader = FakeJournalReader.seeded()
        assertFailsWith<IllegalArgumentException> { reader.recent(0) }
        assertThat(reader.transaction(TxnId(999)).first()).isNull()
        assertThat(reader.forIncident(IncidentId(999)).first()).isEmpty()
    }

    @Test
    fun journalRevertibleExcludesRevertedTransactions() = runTest {
        val reader = FakeJournalReader.seeded()
        val first = DesignSeed.journal().first()
        reader.revertible().test {
            assertThat(awaitItem().map { it.txnId.value }).containsExactly(1L, 2L).inOrder()
            // A later transaction reverts the block.
            reader.upsert(
                first.copy(
                    txnId = TxnId(10),
                    revertOf = first.txnId,
                    begunMs = first.begunMs + 60_000,
                    committedMs = first.begunMs + 60_100,
                ),
            )
            assertThat(awaitItem().map { it.txnId.value }).containsExactly(10L, 2L).inOrder()
            // A record marked reverted is not revertible either.
            reader.upsert(
                DesignSeed.journal()[1].copy(state = JournalState.REVERTED, revertedMs = first.begunMs),
            )
            assertThat(awaitItem().map { it.txnId.value }).containsExactly(10L)
        }
    }

    @Test
    fun journalLinksAreUniqueAndOrderedOldestFirst() = runTest {
        val reader = FakeJournalReader.seeded()
        reader.linkIncident(DesignSeed.ATTACK_INCIDENT, TxnId(2))
        reader.linkIncident(DesignSeed.ATTACK_INCIDENT, TxnId(2))
        reader.linkIncident(DesignSeed.ATTACK_INCIDENT, TxnId(77))
        assertThat(reader.forIncident(DesignSeed.ATTACK_INCIDENT).first().map { it.txnId.value })
            .containsExactly(2L, 1L).inOrder()
        val record = DesignSeed.journal().first()
        assertFailsWith<IllegalArgumentException> { FakeJournalReader(listOf(record, record)) }
    }

    @Test
    fun journalOrdersTransactionsThatStartTogetherById() = runTest {
        val record = DesignSeed.journal().first()
        val reader = FakeJournalReader(listOf(record.copy(txnId = TxnId(5)), record.copy(txnId = TxnId(4))))
        assertThat(reader.recent(2).first().map { it.txnId.value }).containsExactly(5L, 4L).inOrder()
    }

    // Download log reader.

    @Test
    fun downloadLogRejectsABadLimitAndGivesEmptyTotalsForAnEmptySpan() = runTest {
        val reader = FakeDownloadLogReader.seeded()
        assertFailsWith<IllegalArgumentException> { reader.recent(0) }
        assertThat(reader.totals(TimeSpan(0, 0)).first()).isEqualTo(DownloadTotals.EMPTY)
        assertThat(reader.job("unknown").first()).isEmpty()
    }

    @Test
    fun downloadLogOrdersByTimeThenIdAndKeepsTheNewestEntriesOfAJob() = runTest {
        val reader = FakeDownloadLogReader()
        val count = ReadLimits.MAX_ITEMS + 5
        (1..count).forEach { id ->
            reader.add(entry(id = id.toLong(), tsMs = 1_000L, jobId = "job"))
        }
        val job = reader.job("job").first()
        assertThat(job).hasSize(ReadLimits.MAX_ITEMS)
        assertThat(job.first().id).isEqualTo(6L)
        assertThat(job.last().id).isEqualTo(count.toLong())
        assertThat(reader.recent(1).first().single().id).isEqualTo(count.toLong())
        val totals = reader.totals(TimeSpan(0, 2_000)).first()
        assertThat(totals.requests).isEqualTo(count)
        reader.clear()
        assertThat(reader.recent(5).first()).isEmpty()
    }

    @Test
    fun downloadTotalsDoNotWrapOnHugeByteCounts() = runTest {
        val reader = FakeDownloadLogReader(
            listOf(
                entry(id = 1, tsMs = 10, jobId = "a", bytesIn = Long.MAX_VALUE),
                entry(id = 2, tsMs = 11, jobId = "a", bytesIn = Long.MAX_VALUE, blocked = true),
            ),
        )
        val totals = reader.totals(TimeSpan(0, 100)).first()
        assertThat(totals.bytesIn).isEqualTo(Long.MAX_VALUE)
        assertThat(totals.requests).isEqualTo(2)
        assertThat(totals.blocked).isEqualTo(1)
    }

    private fun entry(
        id: Long,
        tsMs: Long,
        jobId: String,
        bytesIn: Long = 1,
        blocked: Boolean = false,
    ): DownloadLogEntry = DownloadLogEntry(
        id = id,
        tsMs = tsMs,
        jobId = jobId,
        purpose = "test",
        host = "data.example.org",
        path = "/item",
        bytesIn = bytesIn,
        blockedReason = if (blocked) "host_not_allowed" else null,
    )
}
