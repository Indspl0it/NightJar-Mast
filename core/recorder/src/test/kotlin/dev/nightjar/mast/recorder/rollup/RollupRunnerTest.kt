package dev.nightjar.mast.recorder.rollup

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.recorder.health.ModemRate
import dev.nightjar.mast.recorder.rollup.MinuteRollups.MINUTE_MS
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import kotlin.test.assertFailsWith

class RollupRunnerTest {
    private val base = 1_700_000_040_000L - 1_700_000_040_000L % MINUTE_MS

    private class TestClock(var nowMs: Long) : Clock {
        override fun elapsedNs(): Long = 0L
        override fun wallMs(): Long = nowMs
    }

    /** An in-memory store with the upsert keys of the real tables. */
    private class FakeStore : RollupStore {
        val samples = mutableListOf<RollupSample>()
        val rates = mutableListOf<ModemRate>()
        val cellRollups = sortedMapOf<Pair<Int, Long>, CellMinuteRollup>(
            compareBy<Pair<Int, Long>>({ it.first }, { it.second }),
        )
        val rateRollups = mutableMapOf<Triple<Long, String, Int>, RateMinuteRollup>()
        var savedCursor: Long? = null
        val windows = mutableListOf<Pair<Long, Long>>()
        var failAfterWindows = Int.MAX_VALUE

        override suspend fun samples(fromMs: Long, toMs: Long): List<RollupSample> {
            if (windows.size >= failAfterWindows) throw IOException("store closed")
            windows += fromMs to toMs
            val inWindow = samples.filter { it.tsMs in fromMs until toMs }
            val carriedIn = samples.filter { it.tsMs < fromMs }.groupBy { it.sim }.values
                .mapNotNull { rows -> rows.maxByOrNull { it.tsMs } }
            return carriedIn + inWindow
        }

        override suspend fun rates(fromMs: Long, toMs: Long): List<ModemRate> =
            rates.filter { it.tsMs in fromMs until toMs }

        override suspend fun upsertCellRollups(rows: List<CellMinuteRollup>) {
            for (row in rows) cellRollups[row.sim to row.minuteMs] = row
        }

        override suspend fun upsertRateRollups(rows: List<RateMinuteRollup>) {
            for (row in rows) rateRollups[Triple(row.minuteMs, row.msgClass, row.sim)] = row
        }

        override suspend fun cursor(): Long? = savedCursor

        override suspend fun saveCursor(endMs: Long) {
            savedCursor = endMs
        }
    }

    private fun oneHertz(fromMs: Long, seconds: Int, net: String = "lte") =
        (0 until seconds).map {
            RollupSample(tsMs = fromMs + it * 1_000L, sim = 0, netType = net, rsrp = -100.0 - it % 5)
        }

    @Test
    fun aMinuteIsRolledUpOnlyAfterItEndedFifteenMinutesAgo() = runTest {
        val store = FakeStore()
        store.savedCursor = base
        store.samples += oneHertz(base, 120)
        store.rates += ModemRate(base, -1, "f3_total", 3, 30)
        // The second minute ends at base + 2 min; now is 15 min after the first minute's end only.
        val clock = TestClock(base + MINUTE_MS + RollupRunner.SETTLE_MS + 30_000L)

        val result = RollupRunner(store, clock).runOnce()

        assertThat(store.cellRollups.keys).containsExactly(0 to base)
        assertThat(store.rateRollups.values).containsExactly(RateMinuteRollup(base, -1, "f3_total", 3, 30))
        assertThat(store.savedCursor).isEqualTo(base + MINUTE_MS)
        assertThat(result).isEqualTo(RollupResult(base, base + MINUTE_MS, 1, 1))

        clock.nowMs += MINUTE_MS
        RollupRunner(store, clock).runOnce()

        assertThat(store.cellRollups.keys).containsExactly(0 to base, 0 to base + MINUTE_MS).inOrder()
        assertThat(store.savedCursor).isEqualTo(base + 2 * MINUTE_MS)
    }

    @Test
    fun rollingUpAWindowAgainChangesNothing() = runTest {
        val store = FakeStore()
        store.samples += oneHertz(base, 90) + oneHertz(base + 90_000L, 90, net = "nr")
        store.rates += (0 until 18).map { ModemRate(base + it * 10_000L, -1, "f3_total", it, it * 10L) }
        val runner = RollupRunner(store, TestClock(base + 4 * MINUTE_MS + RollupRunner.SETTLE_MS))

        runner.rollUp(base, base + 3 * MINUTE_MS)
        val cellsFirst = store.cellRollups.toMap()
        val ratesFirst = store.rateRollups.toMap()
        runner.rollUp(base, base + 3 * MINUTE_MS)
        runner.rollUp(base + MINUTE_MS, base + 2 * MINUTE_MS)

        assertThat(store.cellRollups.toMap()).isEqualTo(cellsFirst)
        assertThat(store.rateRollups.toMap()).isEqualTo(ratesFirst)
        assertThat(cellsFirst).hasSize(3)
        assertThat(ratesFirst).hasSize(3)
    }

    @Test
    fun theFirstRunStartsTwoDaysBackAndWorksInHourWindows() = runTest {
        val store = FakeStore()
        val now = base + RollupRunner.SETTLE_MS
        store.samples += oneHertz(base - 3 * 60 * MINUTE_MS, 60)

        val result = RollupRunner(store, TestClock(now)).runOnce()

        assertThat(result.fromMs).isEqualTo(base - RollupRunner.FIRST_RUN_BACK_MS)
        assertThat(result.toMs).isEqualTo(base)
        assertThat(store.windows).hasSize(48)
        assertThat(store.windows.all { (from, to) -> to - from == RollupRunner.WINDOW_MS }).isTrue()
        // The last sample holds until the end of the rolled-up time, so every minute after it gets a row.
        val firstMinute = base - 3 * 60 * MINUTE_MS
        assertThat(store.cellRollups.keys).containsExactlyElementsIn(
            (0 until 180).map { 0 to firstMinute + it * MINUTE_MS },
        )
        assertThat(store.savedCursor).isEqualTo(base)
    }

    @Test
    fun aFailedWindowKeepsTheWindowsBeforeIt() = runTest {
        val store = FakeStore()
        store.savedCursor = base
        store.failAfterWindows = 2
        val clock = TestClock(base + 3 * RollupRunner.WINDOW_MS + RollupRunner.SETTLE_MS)

        assertFailsWith<IOException> { RollupRunner(store, clock).runOnce() }
        assertThat(store.savedCursor).isEqualTo(base + 2 * RollupRunner.WINDOW_MS)

        store.failAfterWindows = Int.MAX_VALUE
        RollupRunner(store, clock).runOnce()
        assertThat(store.savedCursor).isEqualTo(base + 3 * RollupRunner.WINDOW_MS)
        // The third window ran once after the failure, not again from the start.
        assertThat(store.windows.map { it.second }).containsNoDuplicates()
    }

    @Test
    fun nothingIsDueWhenTheClockIsBehindTheCursor() = runTest {
        val store = FakeStore()
        store.savedCursor = base + 10 * MINUTE_MS

        val result = RollupRunner(store, TestClock(base + RollupRunner.SETTLE_MS)).runOnce()

        assertThat(result).isEqualTo(RollupResult.NOTHING_DUE)
        assertThat(store.windows).isEmpty()
        assertThat(store.savedCursor).isEqualTo(base + 10 * MINUTE_MS)
    }

    @Test
    fun aCursorFromAWrongFutureClockStartsAgainTwoDaysBack() = runTest {
        val store = FakeStore()
        store.savedCursor = base + 400L * 24 * 60 * MINUTE_MS

        val result = RollupRunner(store, TestClock(base + RollupRunner.SETTLE_MS)).runOnce()

        assertThat(result.fromMs).isEqualTo(base - RollupRunner.FIRST_RUN_BACK_MS)
        assertThat(store.savedCursor).isEqualTo(base)
    }

    @Test
    fun aVeryOldCursorMovesForwardToTheLongestRetention() = runTest {
        val store = FakeStore()
        store.savedCursor = base - 365L * 24 * 60 * MINUTE_MS

        val result = RollupRunner(store, TestClock(base + RollupRunner.SETTLE_MS)).runOnce()

        assertThat(result.fromMs).isEqualTo(base - RollupRunner.MAX_CATCH_UP_MS)
        assertThat(store.windows).hasSize(30 * 24)
    }

    @Test
    fun aMinuteWithoutRawRowsNeverOverwritesItsRollup() = runTest {
        val store = FakeStore()
        val kept = CellMinuteRollup(0, base, null, "lte", mapOf("lte" to 60), null, null, null, null, null, 60)
        store.cellRollups[0 to base] = kept

        RollupRunner(store, TestClock(base + 2 * MINUTE_MS + RollupRunner.SETTLE_MS)).rollUp(base, base + MINUTE_MS)

        assertThat(store.cellRollups[0 to base]).isEqualTo(kept)
    }

    @Test
    fun aWindowThatIsNotWholeMinutesIsRefused() = runTest {
        val runner = RollupRunner(FakeStore(), TestClock(base))

        assertFailsWith<IllegalArgumentException> { runner.rollUp(base + 1, base + MINUTE_MS) }
        assertFailsWith<IllegalArgumentException> { runner.rollUp(base, base) }
    }
}
