package dev.nightjar.mast.app.wiring.readmodels

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.readers.TestTableChanges
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.model.entity.RawEventRef
import dev.nightjar.mast.core.api.read.SignalMetric
import dev.nightjar.mast.core.api.store.EventQuery
import dev.nightjar.mast.core.api.store.EventStore
import dev.nightjar.mast.core.api.store.SampleRollup
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset

/** The identity request rate and the usual signal of a cell. */
@OptIn(ExperimentalCoroutinesApi::class)
class StoreBaselineReaderTest {
    private val sim0 = SimSlot(0)
    private val utc: ZoneId = ZoneOffset.UTC
    private val hour = IdentityRateMath.HOUR_MS
    private val day = 24 * hour

    /** Noon on the 10th day after the epoch plus 30 min: well inside a whole-hour grid. */
    private val now = 10 * day + 12 * hour + 30 * 60_000L

    private fun watched(fromHour: Long, hours: Int): List<Long> = (0 until hours).map { fromHour + it * hour }

    private fun build(
        times: List<Long> = emptyList(),
        watchedHours: List<Long>,
        coverage: Long? = 0L,
        learningDays: Int = 7,
    ) = IdentityRateMath.build(
        sim = sim0,
        requestTimesMs = times,
        watchedHourStarts = watchedHours,
        coverageStartMs = coverage,
        nowMs = now,
        zone = utc,
        learningDaysNeeded = learningDays,
    )

    @Test
    fun noWatchedHourIsLearningWithNoUsualBand() {
        val baseline = build(watchedHours = emptyList())

        assertThat(baseline.learning).isTrue()
        assertThat(baseline.learningDays).isEqualTo(0)
        assertThat(baseline.normal).isEmpty()
        assertThat(baseline.observed).isEmpty()
    }

    @Test
    fun anHourThatWasNotWatchedIsNoZero() {
        val firstWatched = 10 * day + 10 * hour
        val baseline = build(watchedHours = watched(firstWatched, 3), times = listOf(firstWatched + 5 * 60_000L))

        assertThat(baseline.observed.map { it.startMs }).containsExactly(firstWatched, firstWatched + hour, firstWatched + 2 * hour).inOrder()
        assertThat(baseline.observed.map { it.count }).containsExactly(1, 0, 0).inOrder()
    }

    @Test
    fun anHourWithARequestIsListedEvenWhenNoSampleWasStored() {
        val at = 9 * day + 3 * hour
        val baseline = build(times = listOf(at + 60_000L, at + 120_000L), watchedHours = emptyList())

        assertThat(baseline.observed.single().startMs).isEqualTo(at)
        assertThat(baseline.observed.single().count).isEqualTo(2)
    }

    @Test
    fun theBaselineLearnsAfterTheNeededDaysAndThenHasABandPerHourOfDay() {
        // Eight days of watched hours: the last 168 hours hold 7 whole days and part of the 8th.
        val first = 3 * day
        val all = watched(first, 7 * 24 + 13)
        // Every day has 1 request at 09:xx, and one day has 6.
        val requests = (3..9).map { it * day + 9 * hour + 60_000L } + (1..5).map { 6 * day + 9 * hour + it * 60_000L + 1_000L }

        val baseline = build(times = requests, watchedHours = all)

        assertThat(baseline.learning).isFalse()
        assertThat(baseline.learningDays).isAtLeast(7)
        val nine = baseline.normal.first { it.hour == 9 }
        assertThat(nine.band.low).isEqualTo(1.0)
        assertThat(nine.band.high).isEqualTo(1.0)
        val three = baseline.normal.first { it.hour == 3 }
        assertThat(three.band.low).isEqualTo(0.0)
        assertThat(baseline.normal.map { it.hour }).isInOrder()
    }

    @Test
    fun aBaselineBelowTheLearningDaysStaysLearning() {
        val baseline = build(watchedHours = watched(8 * day, 24 * 3), learningDays = 7)

        assertThat(baseline.learning).isTrue()
        assertThat(baseline.learningDays).isEqualTo(3)
        assertThat(baseline.normal).isEmpty()
    }

    @Test
    fun hoursBeforeTheOldestStoredEventAreNotWatched() {
        val coverage = 9 * day
        val baseline = build(watchedHours = watched(8 * day, 24 * 2), coverage = coverage)

        assertThat(baseline.observed.minOf { it.startMs }).isEqualTo(coverage)
    }

    @Test
    fun withNoStoredEventNothingIsWatched() {
        val baseline = build(watchedHours = watched(8 * day, 48), coverage = null)

        assertThat(baseline.observed).isEmpty()
        assertThat(baseline.learning).isTrue()
    }

    @Test
    fun theWindowHoldsAtMost168HoursAndIgnoresOlderRequests() {
        val baseline = build(
            watchedHours = watched(0L, 10 * 24 + 12),
            times = listOf(1_000L, now - 1_000L),
        )

        assertThat(baseline.observed.size).isAtMost(168)
        assertThat(baseline.observed.sumOf { it.count }).isEqualTo(1)
        assertThat(baseline.observed.last().startMs).isEqualTo(10 * day + 12 * hour)
    }

    @Test
    fun aStoreThatKeepsFewerDaysThanTheLearningDaysStaysLearning() {
        val all = watched(3 * day, 7 * 24 + 13)

        val baseline = IdentityRateMath.build(
            sim = sim0,
            requestTimesMs = emptyList(),
            watchedHourStarts = all,
            coverageStartMs = 0L,
            nowMs = now,
            zone = utc,
            learningDaysNeeded = 7,
            historyDays = 3,
        )

        assertThat(baseline.learning).isTrue()
        assertThat(baseline.normal).isEmpty()
    }

    @Test
    fun aRequestBeforeTheCoverageStartIsNotCounted() {
        val coverage = 9 * day
        val baseline = build(times = listOf(8 * day + hour, coverage + hour), watchedHours = watched(coverage, 4), coverage = coverage)

        assertThat(baseline.observed.sumOf { it.count }).isEqualTo(1)
        assertThat(baseline.observed.minOf { it.startMs }).isEqualTo(coverage)
    }

    @Test
    fun theReaderCutsTheCoverageAtTheRetentionAndUsesTheConfiguredLearningDays() = runTest {
        // A pinned event 6 days old survives a 3-day retention; the hours around it are gone.
        val pinned = now - 6 * day
        val recent = now - 2 * day
        val reader = StoreBaselineReader(
            events = Events(listOf(event(1, pinned, identity = true), event(2, recent, identity = true))),
            samples = Samples(watched(now - 6 * day - hour, 6 * 24)),
            changes = TestTableChanges(),
            clock = { now },
            zone = { utc },
            learningDays = { 2 },
            retentionDays = { 3 },
        )

        val baseline = reader.identityRequests(sim0).first()

        assertThat(baseline.observed.minOf { it.startMs }).isAtLeast(now - 3 * day - hour)
        assertThat(baseline.observed.sumOf { it.count }).isEqualTo(1)
        // 3 days kept and 2 learning days needed: the baseline can learn.
        assertThat(baseline.learning).isFalse()
    }

    @Test
    fun aClockNearTheEpochNeverBuildsANegativeHour() {
        val baseline = IdentityRateMath.build(
            sim = sim0,
            requestTimesMs = listOf(60_000L),
            watchedHourStarts = listOf(0L),
            coverageStartMs = 0L,
            nowMs = 2 * hour,
            zone = utc,
            learningDaysNeeded = 7,
        )

        assertThat(baseline.observed.map { it.startMs }).containsExactly(0L)
        assertThat(baseline.observed.single().count).isEqualTo(1)
    }

    // The signal range.

    private fun row(index: Int, rsrp: Double? = -90.0 - index % 10, sinr: Double? = null) = CellSample(
        tsMs = index.toLong(),
        sim = sim0,
        netType = NetType.NET_TYPE_LTE,
        rsrp = rsrp,
        sinr = sinr,
        screenOn = true,
    )

    @Test
    fun aCellWithTooFewSamplesHasNoSignalBaseline() {
        assertThat(SignalMath.build("lte:001-01:7:100", sim0, (0 until 29).map { row(it) })).isNull()
    }

    @Test
    fun theUsualRangeIsTheTenthToTheNinetiethPercentile() {
        val rows = (0 until 100).map { row(it, rsrp = -140.0 + it) }

        val baseline = checkNotNull(SignalMath.build("lte:001-01:7:100", sim0, rows))

        val band = checkNotNull(baseline.bands[SignalMetric.RSRP])
        assertThat(band.low).isEqualTo(-131.0)
        assertThat(band.high).isEqualTo(-51.0)
        assertThat(baseline.sampleCount).isEqualTo(100)
        assertThat(baseline.bands.keys).containsExactly(SignalMetric.RSRP)
    }

    @Test
    fun aMeasureWithTooFewValuesHasNoBandAndASampleSetWithNoMeasureIsNull() {
        val mixed = (0 until 40).map { row(it, rsrp = -95.0, sinr = if (it < 5) 10.0 else null) }
        val none = (0 until 40).map { row(it, rsrp = null) }

        assertThat(checkNotNull(SignalMath.build("lte:001-01:7:100", sim0, mixed)).bands.keys).containsExactly(SignalMetric.RSRP)
        assertThat(SignalMath.build("lte:001-01:7:100", sim0, none)).isNull()
    }

    // The reader.

    private class Events(private val rows: List<NormalizedEvent>) : EventStore {
        val queries = mutableListOf<EventQuery>()
        override suspend fun appendBatch(events: List<NormalizedEvent>) = Unit
        override suspend fun bySeqRange(fromSeq: Long, toSeq: Long, limit: Int): List<NormalizedEvent> = emptyList()
        override suspend fun query(query: EventQuery): List<NormalizedEvent> {
            queries += query
            return rows.filter { event ->
                event.ts_wall_ms in query.fromWallMs..query.toWallMs &&
                    event.seq > query.afterSeq &&
                    (query.sims.isEmpty() || SimSlot(event.sim) in query.sims) &&
                    (query.types.isEmpty() || EventType.IDENTITY_REQUESTED in query.types && event.identity_requested != null)
            }.sortedBy { it.seq }.take(query.limit)
        }
        override suspend fun maxSeq(): Long? = rows.maxOfOrNull { it.seq }
        override suspend fun resolveRaw(ref: RawEventRef): ByteArray? = null
        override suspend fun purgeBefore(cutoffWallMs: Long): Int = 0
    }

    private class Samples(private val hours: List<Long>) : SampleStore {
        override suspend fun appendSamples(samples: List<CellSample>) = Unit
        override suspend fun samples(sim: SimSlot, fromMs: Long, toMs: Long): List<CellSample> = emptyList()
        override suspend fun rollups(sim: SimSlot, fromMs: Long, toMs: Long, bucketMs: Long): List<SampleRollup> = emptyList()
        override suspend fun activeBuckets(sim: SimSlot, fromMs: Long, toMs: Long, bucketMs: Long): List<Long> =
            hours.filter { it in fromMs until toMs }
        override suspend fun purgeBefore(cutoffMs: Long): Int = 0
    }

    private fun event(seq: Long, atMs: Long, identity: Boolean) = NormalizedEvent(
        seq = seq,
        sim = 0,
        ts_wall_ms = atMs,
        identity_requested = if (identity) IdentityRequested() else null,
    )

    @Test
    fun theReaderCountsOnlyIdentityRequestsOfTheSimInTheLastSevenDays() = runTest {
        val start = 10 * day + 10 * hour
        val reader = StoreBaselineReader(
            events = Events(
                listOf(
                    event(1, start + 60_000L, identity = false),
                    event(2, start + 120_000L, identity = true),
                    event(3, start + 130_000L, identity = true),
                ),
            ),
            samples = Samples(watched(start, 3)),
            changes = TestTableChanges(),
            clock = { now },
            zone = { utc },
        )

        val baseline = reader.identityRequests(sim0).first()

        assertThat(baseline.sim).isEqualTo(sim0)
        assertThat(baseline.observed.first().startMs).isEqualTo(start)
        assertThat(baseline.observed.first().count).isEqualTo(2)
        assertThat(baseline.learning).isTrue()
    }

    @Test
    fun theReaderRefusesTheDeviceSlotAndABadCellKey() {
        val reader = StoreBaselineReader(Events(emptyList()), Samples(emptyList()), TestTableChanges(), { now })

        assertThrows(IllegalArgumentException::class.java) { reader.identityRequests(SimSlot.DEVICE) }
        assertThrows(IllegalArgumentException::class.java) { reader.signal("not a key", sim0) }
        assertThrows(IllegalArgumentException::class.java) { reader.signal("lte:001-01:7:100", SimSlot.DEVICE) }
    }
}
