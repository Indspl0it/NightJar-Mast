package dev.nightjar.mast.recorder.rollup

import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.recorder.rollup.MinuteRollups.MINUTE_MS
import dev.nightjar.mast.recorder.rollup.MinuteRollups.minuteOf
import dev.nightjar.mast.recorder.rollup.MinuteRollups.saturatingAdd
import javax.inject.Inject

/**
 * Rolls up the minutes that ended more than [SETTLE_MS] ago and that no run rolled up yet.
 *
 * The run starts at the store cursor (the end of the last finished window) and works in windows
 * of [WINDOW_MS]. After each window it moves the cursor, so a failed run keeps the windows it
 * finished and the next run continues from there. The first run starts [FIRST_RUN_BACK_MS] back,
 * less than the shortest raw retention, so every minute it reads still has its raw rows.
 *
 * Writes are upserts of values computed only from the raw rows, so rolling up a window again
 * changes nothing. A sample holds until the next one, so a quiet minute still gets a rollup row
 * from the sample that holds. A window whose raw rows the retention run deleted has no sample to
 * hold and never overwrites its rollups.
 *
 * Clock changes: a cursor more than [MAX_CLOCK_SKEW_MS] in the future comes from a wrong clock, so
 * the run starts again [FIRST_RUN_BACK_MS] back. A cursor further back than [MAX_CATCH_UP_MS]
 * (the longest raw retention) moves forward to that limit, as no raw rows are older.
 */
class RollupRunner @Inject constructor(
    private val store: RollupStore,
    private val clock: Clock,
) {
    /**
     * Rolls up every due window. Throws what the store throws; the windows done before the error
     * stay done.
     */
    suspend fun runOnce(): RollupResult {
        val end = minuteOf(saturatingAdd(clock.wallMs(), -SETTLE_MS))
        val firstRunStart = saturatingAdd(end, -FIRST_RUN_BACK_MS)
        val cursor = store.cursor()
        val start = when {
            cursor == null -> firstRunStart
            cursor > saturatingAdd(end, MAX_CLOCK_SKEW_MS) -> firstRunStart
            else -> maxOf(minuteOf(cursor), saturatingAdd(end, -MAX_CATCH_UP_MS))
        }
        if (start >= end) return RollupResult.NOTHING_DUE
        var cellRows = 0
        var rateRows = 0
        var from = start
        while (from < end) {
            val to = minOf(saturatingAdd(from, WINDOW_MS), end)
            val done = rollUp(from, to)
            cellRows += done.cellRows
            rateRows += done.rateRows
            store.saveCursor(to)
            from = to
        }
        return RollupResult(start, end, cellRows, rateRows)
    }

    /**
     * Rolls up the minutes of `[fromMs, toMs)` and upserts the rows. Running it again with the same
     * raw rows writes the same rows. It does not move the cursor.
     *
     * @throws IllegalArgumentException when the window does not start and end at a minute, or is empty.
     */
    suspend fun rollUp(fromMs: Long, toMs: Long): RollupResult {
        require(fromMs < toMs && fromMs % MINUTE_MS == 0L && toMs % MINUTE_MS == 0L) {
            "A rollup window starts and ends at a minute"
        }
        val samples = store.samples(fromMs, toMs)
        val cells = MinuteRollups.cellRollups(samples, fromMs, toMs)
        if (cells.isNotEmpty()) store.upsertCellRollups(cells)
        val rates = MinuteRollups.rateRollups(store.rates(fromMs, toMs), fromMs, toMs)
        if (rates.isNotEmpty()) store.upsertRateRollups(rates)
        return RollupResult(fromMs, toMs, cells.size, rates.size)
    }

    companion object {
        /** A minute is rolled up when it ended at least this long ago, so its rows are written. */
        const val SETTLE_MS: Long = 15L * MINUTE_MS

        /** The length of one window. */
        const val WINDOW_MS: Long = 60L * MINUTE_MS

        /** How far back the first run starts: 2 days, less than the shortest raw retention (3 days). */
        const val FIRST_RUN_BACK_MS: Long = 2L * 24 * 60 * MINUTE_MS

        /** The longest raw retention (30 days). No raw row is older. */
        const val MAX_CATCH_UP_MS: Long = 30L * 24 * 60 * MINUTE_MS

        /** A cursor further than this in the future comes from a wrong clock. */
        const val MAX_CLOCK_SKEW_MS: Long = 24L * 60 * MINUTE_MS
    }
}
