package dev.nightjar.mast.baseline.stats

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.stats.TestTimes.DAY
import dev.nightjar.mast.baseline.stats.TestTimes.HOUR
import dev.nightjar.mast.baseline.stats.TestTimes.MINUTE
import dev.nightjar.mast.baseline.stats.TestTimes.T0
import dev.nightjar.mast.baseline.stats.TestTimes.T0_WEEK
import dev.nightjar.mast.baseline.stats.TestTimes.WEEK
import dev.nightjar.mast.baseline.stats.TestTimes.weekStart
import org.junit.Test
import java.time.DateTimeException
import java.time.ZoneId
import kotlin.concurrent.thread

class BaselineStatsTest {

    // Monday 10:30 UTC of week 2969. Kept weeks: 2966 to 2969.
    private val clock = TestClock(T0 + 10 * HOUR + 30 * MINUTE)
    // The drift fixtures below are hand-computed with a day weight of 0.02, so this set pins it.
    private val stats = newStats(clock, BaselineConfig(ewmaAlphaPerDay = 0.02))
    private val rereads = TestKeys.rereads

    /** Full exposure for the three past weeks (21 days), then the pages of Monday 10:00. */
    private fun seedRereads(pages: List<Long> = listOf(2, 4, 6)) {
        assertThat(stats.addExposure(rereads, weekStart(T0_WEEK - 3), T0)).isEqualTo(AddResult.ACCEPTED)
        pages.forEachIndexed { i, n ->
            val at = weekStart(T0_WEEK - 3 + i) + 10 * HOUR + MINUTE
            assertThat(stats.addCount(rereads, at, n)).isEqualTo(AddResult.ACCEPTED)
        }
    }

    private fun assertClose(actual: Double?, expected: Double, relative: Double = 1e-9) {
        checkNotNull(actual)
        assertThat(actual).isWithin(expected * relative).of(expected)
    }

    // Statistics against hand-computed fixtures.

    @Test
    fun `bin median, mad and band match hand computed values`() {
        seedRereads()
        val view = stats.baseline(rereads)
        assertThat(view.bin).isEqualTo(10)
        assertThat(view.learning).isFalse()
        assertThat(view.daysOfData).isEqualTo(21)
        val s = checkNotNull(view.summary)
        // Rates 2, 4, 6 per hour: median 4, MAD 2, scale 1.4826 x 2.
        assertThat(s.median).isEqualTo(4.0)
        assertThat(s.mad).isEqualTo(2.0)
        assertClose(s.scale, 2.965204437011204)
        assertThat(s.lower).isEqualTo(0.0)
        assertClose(s.upper, 12.895613311033612)
        assertThat(s.slotsUsed).isEqualTo(3)
    }

    @Test
    fun `count tail is the poisson upper tail at the bin median`() {
        seedRereads()
        val result = stats.baseline(rereads).tail(10.0)
        assertThat(result.status).isEqualTo(BaselineStatus.READY)
        assertThat(result.learning).isFalse()
        // P(X >= 10 | lambda = 4)
        assertClose(result.value, 0.00813224279693387)
        // A fraction rounds up to the next whole count: P(X >= 10 | 4) again.
        assertClose(stats.baseline(rereads).tail(9.2).value, 0.00813224279693387)
    }

    @Test
    fun `ratio is x over the median, so 20 pages is 5 times the baseline`() {
        seedRereads()
        val result = stats.baseline(rereads).ratio(20.0)
        assertThat(result.status).isEqualTo(BaselineStatus.READY)
        assertThat(result.value).isEqualTo(5.0)
        assertThat(result.readyValue).isEqualTo(5.0)
    }

    @Test
    fun `a quiet bin uses the minimum expected rate, not zero`() {
        seedRereads()
        // Monday 09:00 has full exposure and no pages: median 0, raised to 0.5.
        val view = stats.baseline(rereads, T0 + 9 * HOUR)
        assertThat(checkNotNull(view.summary).median).isEqualTo(0.0)
        assertThat(view.ratio(3.0).value).isEqualTo(6.0)
        // P(X >= 1 | 0.5) = 1 - e^-0.5
        assertClose(view.tail(1.0).value, 0.3934693402873666)
    }

    @Test
    fun `ratio metric uses the binomial tail`() {
        val key = TestKeys.exposure
        val learned = newStats(clock, BaselineConfig(learningDays = 3))
        listOf(1L, 2L, 3L).forEachIndexed { i, s ->
            val at = weekStart(T0_WEEK - 3 + i) + 10 * HOUR + 5 * MINUTE
            assertThat(learned.addTrials(key, at, s, 10)).isEqualTo(AddResult.ACCEPTED)
        }
        val view = learned.baseline(key)
        assertThat(checkNotNull(view.summary).median).isWithin(1e-12).of(0.2)
        val tail = view.binomialTail(8, 10)
        assertThat(tail.status).isEqualTo(BaselineStatus.READY)
        // P(X >= 8 | n = 10, p = 0.2)
        assertClose(tail.value, 7.792640000000005e-05, 1e-8)
        assertThat(view.ratio(0.6).value).isWithin(1e-12).of(3.0)
        assertThat(view.tail(0.5).unknownReason).isEqualTo(UnknownReason.WRONG_KIND)
        assertThat(view.binomialTail(11, 10).unknownReason).isEqualTo(UnknownReason.INVALID_INPUT)
        assertThat(view.binomialTail(1, 0).unknownReason).isEqualTo(UnknownReason.INVALID_INPUT)
        assertThat(view.ratio(1.5).unknownReason).isEqualTo(UnknownReason.INVALID_INPUT)
    }

    @Test
    fun `amount metric uses the normal tail of the robust z score`() {
        val key = TestKeys.logBytes
        stats.addExposure(key, weekStart(T0_WEEK - 3), T0)
        listOf(600L, 1200L, 1800L).forEachIndexed { i, bytes ->
            stats.addCount(key, weekStart(T0_WEEK - 3 + i) + 10 * HOUR + 2 * MINUTE, bytes)
        }
        val view = stats.baseline(key)
        val s = checkNotNull(view.summary)
        // 10, 20 and 30 bytes per idle minute.
        assertThat(s.median).isEqualTo(20.0)
        assertClose(s.scale, 14.82602218505602)
        assertClose(view.tail(50.0).value, 0.02151239536919479, 1e-6)
        assertThat(view.binomialTail(1, 2).unknownReason).isEqualTo(UnknownReason.WRONG_KIND)
    }

    @Test
    fun `drift is the bin median against the slow average of past medians`() {
        val key = TestKeys.crashes
        listOf(2L, 4L, 10L).forEachIndexed { i, crashes ->
            val start = weekStart(T0_WEEK - 3 + i)
            stats.addExposure(key, start, start + WEEK)
            stats.addCount(key, start + DAY, crashes)
        }
        val view = stats.baseline(key)
        val s = checkNotNull(view.summary)
        assertThat(s.median).isEqualTo(4.0)
        // Fold at week 2967: median {2} = 2. Fold at week 2968: median {2, 4} = 3 with weight
        // 1 - 0.98^7, so 2 + 0.131874... = 2.131874...
        assertClose(s.ewma, 2.1318744667532803)
        assertClose(view.drift().value, 0.8762830843843096)
        // P(X >= 9 | 4) for a weekly count.
        assertClose(view.tail(9.0).value, 0.021363434487984195)
    }

    @Test
    fun `a gap of two weeks weighs fourteen days in the drift average`() {
        val key = TestKeys.crashes
        listOf(T0_WEEK - 3 to 2L, T0_WEEK - 2 to 4L).forEach { (week, crashes) ->
            val start = weekStart(week)
            stats.addExposure(key, start, start + WEEK)
            stats.addCount(key, start + DAY, crashes)
        }
        // Nothing in week 2968. The first sample of week 2969 folds median {2, 4} = 3.
        stats.addCount(key, T0 + HOUR, 1)
        val view = stats.baseline(key)
        assertClose(checkNotNull(view.summary).ewma, 2.2463580585250984)
        assertClose(view.drift().value, 0.3354950198677248)
    }

    @Test
    fun `drift without history is unknown`() {
        // One week of data: no earlier week was ever folded into the average.
        val other = newStats(clock, BaselineConfig(learningDays = 1))
        other.addExposure(rereads, weekStart(T0_WEEK - 1), weekStart(T0_WEEK - 1) + DAY)
        val result = other.baseline(rereads, T0 + 10 * HOUR).drift()
        assertThat(result.status).isEqualTo(BaselineStatus.UNKNOWN)
        assertThat(result.unknownReason).isEqualTo(UnknownReason.NO_DRIFT_HISTORY)
    }

    // Learning and unknown states.

    @Test
    fun `a key without data is unknown and learning, never normal`() {
        val view = stats.baseline(rereads)
        val result = view.tail(3.0)
        assertThat(result.status).isEqualTo(BaselineStatus.UNKNOWN)
        assertThat(result.value).isNull()
        assertThat(result.learning).isTrue()
        assertThat(result.unknownReason).isEqualTo(UnknownReason.NO_DATA)
        assertThat(view.ratio(3.0).status).isEqualTo(BaselineStatus.UNKNOWN)
        assertThat(view.drift().status).isEqualTo(BaselineStatus.UNKNOWN)
    }

    @Test
    fun `a key with fewer than three days is learning and marked so`() {
        assertThat(BaselineConfig().learningDays).isEqualTo(3)
        // Two days of exposure in week 2968, pages on Monday 10:00.
        val start = weekStart(T0_WEEK - 1)
        stats.addExposure(rereads, start, start + 2 * DAY)
        stats.addCount(rereads, start + 10 * HOUR + MINUTE, 4)
        val result = stats.baseline(rereads).ratio(8.0)
        assertThat(result.status).isEqualTo(BaselineStatus.LEARNING)
        assertThat(result.learning).isTrue()
        assertThat(result.daysOfData).isEqualTo(2)
        assertThat(result.value).isEqualTo(2.0)
        assertThat(result.readyValue).isNull()
    }

    @Test
    fun `a key with three days is ready with the default learning days`() {
        val start = weekStart(T0_WEEK - 1)
        stats.addExposure(rereads, start, start + 3 * DAY)
        stats.addCount(rereads, start + 10 * HOUR + MINUTE, 4)
        val result = stats.baseline(rereads).ratio(8.0)
        assertThat(result.status).isEqualTo(BaselineStatus.READY)
        assertThat(result.daysOfData).isEqualTo(3)
    }

    @Test
    fun `learning days are configurable`() {
        val short = newStats(clock, BaselineConfig(learningDays = 2))
        val start = weekStart(T0_WEEK - 1)
        short.addExposure(rereads, start, start + 2 * DAY)
        short.addCount(rereads, start + 10 * HOUR + MINUTE, 4)
        assertThat(short.baseline(rereads).ratio(8.0).status).isEqualTo(BaselineStatus.READY)
        val long = newStats(clock, BaselineConfig(learningDays = 5))
        long.addExposure(rereads, start, start + 3 * DAY)
        long.addCount(rereads, start + 10 * HOUR + MINUTE, 4)
        assertThat(long.baseline(rereads).ratio(8.0).status).isEqualTo(BaselineStatus.LEARNING)
    }

    @Test
    fun `a slot with too little observed time is not used`() {
        val fresh = newStats(clock)
        val start = weekStart(T0_WEEK - 1) + 10 * HOUR
        // 10 minutes is below a quarter of the hour.
        fresh.addExposure(rereads, start, start + 10 * MINUTE)
        fresh.addCount(rereads, start + MINUTE, 3)
        val result = fresh.baseline(rereads).tail(3.0)
        assertThat(result.status).isEqualTo(BaselineStatus.UNKNOWN)
        assertThat(result.unknownReason).isEqualTo(UnknownReason.NO_DATA)
    }

    @Test
    fun `counts without observed time give no value`() {
        stats.addCount(rereads, weekStart(T0_WEEK - 1) + 10 * HOUR, 7)
        assertThat(stats.baseline(rereads).tail(3.0).unknownReason).isEqualTo(UnknownReason.NO_DATA)
    }

    @Test
    fun `min slots makes a bin wait for more weeks`() {
        val strict = newStats(clock, BaselineConfig(minSlots = 2, learningDays = 1))
        val start = weekStart(T0_WEEK - 1)
        strict.addExposure(rereads, start, start + DAY)
        strict.addCount(rereads, start + 10 * HOUR, 4)
        assertThat(strict.baseline(rereads).tail(4.0).unknownReason).isEqualTo(UnknownReason.NO_DATA)
        val prior = weekStart(T0_WEEK - 2)
        strict.addExposure(rereads, prior, prior + DAY)
        strict.addCount(rereads, prior + 10 * HOUR, 6)
        assertThat(checkNotNull(strict.baseline(rereads).summary).median).isEqualTo(5.0)
    }

    @Test
    fun `the slot of the hour under test is left out`() {
        seedRereads()
        // 100 pages in the current hour must not raise the baseline it is tested against.
        stats.addExposure(rereads, T0 + 10 * HOUR, clock.nowMs)
        stats.addCount(rereads, T0 + 10 * HOUR + 5 * MINUTE, 100)
        assertThat(checkNotNull(stats.baseline(rereads).summary).median).isEqualTo(4.0)
    }

    @Test
    fun `bad query values are unknown, not normal`() {
        seedRereads()
        val view = stats.baseline(rereads)
        listOf(-1.0, Double.NaN, Double.POSITIVE_INFINITY).forEach {
            assertThat(view.tail(it).unknownReason).isEqualTo(UnknownReason.INVALID_INPUT)
            assertThat(view.ratio(it).unknownReason).isEqualTo(UnknownReason.INVALID_INPUT)
        }
        assertThat(stats.baseline(rereads, clock.nowMs + HOUR).summary).isNull()
        assertThat(stats.baseline(rereads, clock.nowMs + HOUR).tail(1.0).unknownReason).isEqualTo(UnknownReason.INVALID_INPUT)
        assertThat(stats.baseline(rereads, Long.MIN_VALUE).tail(1.0).unknownReason).isEqualTo(UnknownReason.INVALID_INPUT)
    }

    // Time handling.

    @Test
    fun `samples after the clock time are dropped and counted`() {
        assertThat(stats.addCount(rereads, clock.nowMs + 10 * MINUTE)).isEqualTo(AddResult.DROPPED_FUTURE)
        assertThat(stats.addCount(rereads, Long.MAX_VALUE)).isEqualTo(AddResult.DROPPED_FUTURE)
        assertThat(stats.addExposure(rereads, clock.nowMs + HOUR, clock.nowMs + 2 * HOUR)).isEqualTo(AddResult.DROPPED_FUTURE)
        // Within the tolerance a sample is accepted.
        assertThat(stats.addCount(rereads, clock.nowMs + MINUTE)).isEqualTo(AddResult.ACCEPTED)
        assertThat(stats.counters().droppedFuture).isEqualTo(3L)
    }

    @Test
    fun `samples before the kept weeks are dropped and counted`() {
        assertThat(stats.addCount(rereads, weekStart(T0_WEEK - 4) + HOUR)).isEqualTo(AddResult.DROPPED_STALE)
        assertThat(stats.addCount(rereads, Long.MIN_VALUE)).isEqualTo(AddResult.DROPPED_STALE)
        assertThat(stats.addExposure(rereads, 0L, weekStart(T0_WEEK - 3))).isEqualTo(AddResult.DROPPED_STALE)
        assertThat(stats.counters().droppedStale).isEqualTo(3L)
        assertThat(stats.keys()).isEmpty()
    }

    @Test
    fun `exposure is cut to the kept weeks and the clock time`() {
        assertThat(stats.addExposure(rereads, Long.MIN_VALUE, Long.MAX_VALUE)).isEqualTo(AddResult.ACCEPTED)
        val records = stats.records(rereads)
        // Every bin of weeks 2966 to 2968 plus Monday 00:00 to 10:30 of week 2969.
        assertThat(records.keys).hasSize(168)
        val bin10 = checkNotNull(records[10])
        val currentSlot = Math.floorMod(T0_WEEK, 4L).toInt()
        assertThat(bin10.weeks[currentSlot]).isEqualTo(T0_WEEK)
        assertThat(bin10.exposures[currentSlot]).isEqualTo(30 * MINUTE)
        assertThat(stats.counters().droppedSplitBudget).isEqualTo(0L)
    }

    @Test
    fun `exposure splits at local hour boundaries`() {
        val start = weekStart(T0_WEEK - 1) + 9 * HOUR + 30 * MINUTE
        stats.addExposure(rereads, start, start + 3 * HOUR)
        val records = stats.records(rereads)
        val slot = Math.floorMod(T0_WEEK - 1, 4L).toInt()
        assertThat(records.getValue(9).exposures[slot]).isEqualTo(30 * MINUTE)
        assertThat(records.getValue(10).exposures[slot]).isEqualTo(HOUR)
        assertThat(records.getValue(11).exposures[slot]).isEqualTo(HOUR)
        assertThat(records.getValue(12).exposures[slot]).isEqualTo(30 * MINUTE)
        assertThat(records).hasSize(4)
    }

    @Test
    fun `repeated DST hour counts two real hours, not double the rate`() {
        val berlin = ZoneId.of("Europe/Berlin")
        // Clock on Tuesday 2026-10-27, after the change on Sunday 2026-10-25.
        val dstClock = TestClock(1_792_886_400_000L + 2 * DAY)
        val dst = newStats(dstClock, BaselineConfig(learningDays = 1), berlin)
        // 00:00 to 02:00 UTC holds 02:00 to 03:00 local twice.
        dst.addExposure(rereads, 1_792_886_400_000L, 1_792_886_400_000L + 2 * HOUR)
        dst.addCount(rereads, 1_792_888_200_000L, 3)
        dst.addCount(rereads, 1_792_891_800_000L, 3)
        // Query the same bin one week earlier (Sunday 2026-10-18 02:30), so the slot of
        // 2026-10-25 is not the left-out slot.
        val view = dst.baseline(rereads, 1_792_888_200_000L - WEEK)
        // Six pages in two real hours is three per hour.
        assertThat(checkNotNull(view.summary).median).isEqualTo(3.0)
    }

    @Test
    fun `clock that jumped forward and back leaves no future data in use`() {
        seedRereads()
        // The clock jumps 3 weeks ahead: week 2972 shares a slot with week 2968.
        clock.advance(3 * WEEK)
        stats.addExposure(rereads, clock.nowMs - 20 * MINUTE, clock.nowMs)
        stats.addCount(rereads, clock.nowMs - 10 * MINUTE, 100)
        // The clock goes back to the true time.
        clock.advance(-3 * WEEK)
        val view = stats.baseline(rereads)
        val s = checkNotNull(view.summary)
        // Week 2968 was replaced by the future week, which is not used. Weeks 2966 and 2967 remain.
        assertThat(s.slotsUsed).isEqualTo(2)
        assertThat(s.median).isEqualTo(3.0)
        // A new sample for week 2968 replaces the future slot.
        val at = weekStart(T0_WEEK - 1) + 10 * HOUR
        assertThat(stats.addExposure(rereads, at, at + HOUR)).isEqualTo(AddResult.ACCEPTED)
        assertThat(stats.addCount(rereads, at + MINUTE, 6)).isEqualTo(AddResult.ACCEPTED)
        assertThat(checkNotNull(stats.baseline(rereads).summary).median).isEqualTo(4.0)
    }

    @Test
    fun `old weeks roll out as the clock moves on`() {
        seedRereads()
        // Two weeks later, weeks 2966 and 2967 are out. Only week 2968 (6 pages) is left.
        clock.advance(2 * WEEK)
        val s = checkNotNull(stats.baseline(rereads).summary)
        assertThat(s.slotsUsed).isEqualTo(1)
        assertThat(s.median).isEqualTo(6.0)
        clock.advance(2 * WEEK)
        assertThat(stats.baseline(rereads).tail(1.0).unknownReason).isEqualTo(UnknownReason.NO_DATA)
    }

    @Test
    fun `an implausible clock drops samples and gives unknown answers`() {
        seedRereads()
        clock.nowMs = 0L
        assertThat(stats.addCount(rereads, 0L)).isEqualTo(AddResult.DROPPED_CLOCK_UNKNOWN)
        assertThat(stats.addExposure(rereads, 0L, 10L)).isEqualTo(AddResult.DROPPED_CLOCK_UNKNOWN)
        val result = stats.baseline(rereads).tail(1.0)
        assertThat(result.status).isEqualTo(BaselineStatus.UNKNOWN)
        assertThat(result.unknownReason).isEqualTo(UnknownReason.CLOCK_UNKNOWN)
        assertThat(stats.counters().droppedClockUnknown).isEqualTo(2L)
    }

    @Test
    fun `a failing time zone gives unknown, not a crash`() {
        val broken = BaselineStats(BaselineConfig(), nowMs = { clock.nowMs }, zone = { throw DateTimeException("no zone") })
        assertThat(broken.addCount(rereads, clock.nowMs)).isEqualTo(AddResult.DROPPED_CLOCK_UNKNOWN)
        assertThat(broken.baseline(rereads).tail(1.0).unknownReason).isEqualTo(UnknownReason.CLOCK_UNKNOWN)
    }

    // Validation, bounds and overflow.

    @Test
    fun `calls that do not fit the metric kind are dropped as invalid`() {
        assertThat(stats.addTrials(rereads, clock.nowMs, 1, 2)).isEqualTo(AddResult.DROPPED_INVALID)
        assertThat(stats.addCount(TestKeys.exposure, clock.nowMs)).isEqualTo(AddResult.DROPPED_INVALID)
        assertThat(stats.addExposure(TestKeys.exposure, clock.nowMs - HOUR, clock.nowMs)).isEqualTo(AddResult.DROPPED_INVALID)
        assertThat(stats.addCount(rereads, clock.nowMs, -1)).isEqualTo(AddResult.DROPPED_INVALID)
        assertThat(stats.addExposure(rereads, clock.nowMs, clock.nowMs)).isEqualTo(AddResult.DROPPED_INVALID)
        assertThat(stats.addTrials(TestKeys.exposure, clock.nowMs, 3, 2)).isEqualTo(AddResult.DROPPED_INVALID)
        assertThat(stats.addTrials(TestKeys.exposure, clock.nowMs, -1, 2)).isEqualTo(AddResult.DROPPED_INVALID)
        assertThat(stats.addTrials(TestKeys.exposure, clock.nowMs, 0, 0)).isEqualTo(AddResult.DROPPED_INVALID)
        assertThat(stats.counters().droppedInvalid).isEqualTo(8L)
        assertThat(stats.keys()).isEmpty()
    }

    @Test
    fun `zero count is accepted and stores nothing`() {
        assertThat(stats.addCount(rereads, clock.nowMs, 0)).isEqualTo(AddResult.ACCEPTED)
        assertThat(stats.keys()).isEmpty()
    }

    @Test
    fun `key count is bounded and the key updated longest ago goes first`() {
        val small = newStats(clock, BaselineConfig(maxKeys = 2))
        val a = TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR, sim = TestKeys.SIM_A)
        val b = TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR, sim = TestKeys.SIM_B)
        val c = TestKeys.key(BaselineMetric.RLF_PER_HOUR)
        small.addCount(a, clock.nowMs)
        small.addCount(b, clock.nowMs)
        // Updating a makes b the oldest.
        small.addCount(a, clock.nowMs)
        small.addCount(c, clock.nowMs)
        assertThat(small.keys()).containsExactly(a, c).inOrder()
        assertThat(small.counters().evictedKeys).isEqualTo(1L)
        assertThat(small.counters().keys).isEqualTo(2)
    }

    @Test
    fun `huge counts saturate and stay finite`() {
        val start = weekStart(T0_WEEK - 1) + 10 * HOUR
        stats.addExposure(rereads, start, start + HOUR)
        stats.addCount(rereads, start + MINUTE, Long.MAX_VALUE)
        stats.addCount(rereads, start + 2 * MINUTE, Long.MAX_VALUE)
        assertThat(stats.counters().saturated).isEqualTo(1L)
        val slot = Math.floorMod(T0_WEEK - 1, 4L).toInt()
        assertThat(stats.records(rereads).getValue(10).counts[slot]).isEqualTo(Long.MAX_VALUE)
        val learned = newStats(clock, BaselineConfig(learningDays = 1))
        learned.addExposure(rereads, start, start + HOUR)
        learned.addCount(rereads, start + MINUTE, Long.MAX_VALUE)
        val view = learned.baseline(rereads)
        assertThat(checkNotNull(view.summary).median.isFinite()).isTrue()
        assertThat(view.tail(1.0).status).isEqualTo(BaselineStatus.READY)
        assertThat(view.ratio(Double.MAX_VALUE).value?.isFinite()).isTrue()
    }

    @Test
    fun `removing keys of one sim keeps the others`() {
        val a = TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR, sim = TestKeys.SIM_A)
        val b = TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR, sim = TestKeys.SIM_B)
        stats.addCount(a, clock.nowMs)
        stats.addCount(b, clock.nowMs)
        assertThat(stats.removeKeys { it.isForSim(TestKeys.SIM_A) }).isEqualTo(1)
        assertThat(stats.keys()).containsExactly(b)
    }

    @Test
    fun `cluster keys learn apart from the operator wide key`() {
        val cluster = TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR, cluster = "lte:001-01:enb:1")
        seedRereads()
        assertThat(stats.baseline(cluster).tail(1.0).unknownReason).isEqualTo(UnknownReason.NO_DATA)
    }

    @Test
    fun `parallel callers lose no sample`() {
        val start = weekStart(T0_WEEK - 1) + 10 * HOUR
        val workers = (0 until 4).map {
            thread {
                repeat(1000) {
                    stats.addCount(rereads, start + MINUTE, 1)
                    stats.baseline(rereads)
                }
            }
        }
        workers.forEach { it.join() }
        val slot = Math.floorMod(T0_WEEK - 1, 4L).toInt()
        assertThat(stats.records(rereads).getValue(10).counts[slot]).isEqualTo(4000L)
    }

    @Test
    fun `results reject inconsistent states`() {
        val bad = runCatching { BaselineResult(BaselineStatus.READY, null, false, 7, null) }
        assertThat(bad.isFailure).isTrue()
        val nan = runCatching { BaselineResult(BaselineStatus.READY, Double.NaN, false, 7, null) }
        assertThat(nan.isFailure).isTrue()
        val learningReady = runCatching { BaselineResult(BaselineStatus.READY, 1.0, true, 3, null) }
        assertThat(learningReady.isFailure).isTrue()
    }

    @Test
    fun `the default drift day weight is 0_1`() {
        assertThat(BaselineConfig().ewmaAlphaPerDay).isEqualTo(0.1)
    }
}
