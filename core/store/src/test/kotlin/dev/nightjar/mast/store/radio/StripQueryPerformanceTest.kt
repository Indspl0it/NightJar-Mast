package dev.nightjar.mast.store.radio

import androidx.room.withTransaction
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.time.Duration.Companion.minutes

/**
 * The 24 h network-type strip reads in 50 ms or less on 7 days of 1 Hz data for two SIMs.
 *
 * The fixture has one serving-cell sample per second per SIM for 7 days (1,209,600 rows) and the
 * network-type spans those samples make. The network type changes every 5 minutes, which is far
 * more often than on a normal day.
 */
@RunWith(RobolectricTestRunner::class)
class StripQueryPerformanceTest {
    private lateinit var db: RadioTestDatabase

    @Before
    fun setUp() {
        db = RadioTestDatabase.create()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun stripOfTheLast24HoursReadsInAtMost50Ms() = runTest(timeout = 10.minutes) {
        db.insertSims(SIM_A, SIM_B)
        val sims = listOf(SIM_A, SIM_B)
        sims.forEach { sim -> fillSamples(sim) }
        sims.forEach { sim -> fillSpans(sim) }

        val toMs = WEEK_MS
        val fromMs = toMs - DAY_MS
        val samples = db.sampleDao()

        // Warm up the statement cache and the page cache, as on a phone that has the app open.
        repeat(WARM_UP_RUNS) { sims.forEach { samples.spans(it, fromMs, toMs) } }

        val timesMs = (1..MEASURED_RUNS).map {
            val sim = sims[it % sims.size]
            val start = System.nanoTime()
            val strip = samples.spans(sim, fromMs, toMs)
            val elapsedMs = (System.nanoTime() - start) / NANOS_PER_MS
            // The spans that start in the day, plus the span that ends exactly at the day start.
            assertThat(strip).hasSize(SPANS_PER_DAY + 1)
            elapsedMs
        }
        val median = timesMs.sorted()[timesMs.size / 2]
        assertThat(median).isAtMost(STRIP_BUDGET_MS)
    }

    private suspend fun fillSamples(sim: Long) {
        val dao = db.sampleDao()
        var ts = 0L
        while (ts < WEEK_MS) {
            val chunk = ArrayList<CellSampleRow>(CHUNK)
            repeat(CHUNK) {
                if (ts < WEEK_MS) {
                    chunk += CellSampleRow(
                        tsMs = ts,
                        simId = sim,
                        netType = netTypeAt(ts),
                        cellKey = "lte:001-01:100:${1 + (ts / SPAN_MS) % 4}",
                        rsrp = -95.0,
                        screenOn = true,
                    )
                    ts += SAMPLE_MS
                }
            }
            dao.insertSamples(chunk)
        }
    }

    private suspend fun fillSpans(sim: Long) {
        val dao = db.sampleDao()
        db.withTransaction {
            var start = 0L
            while (start < WEEK_MS) {
                val end = start + SPAN_MS
                dao.insertSpan(
                    NetTypeSpanRow(
                        simId = sim,
                        startMs = start,
                        endMs = if (end >= WEEK_MS) null else end,
                        netType = netTypeAt(start),
                        cipher = "on",
                    ),
                )
                start = end
            }
        }
    }

    private fun netTypeAt(ts: Long): String = if ((ts / SPAN_MS) % 2 == 0L) "lte" else "nr"

    private companion object {
        const val SAMPLE_MS = 1_000L
        const val SPAN_MS = 5 * 60 * 1_000L
        const val DAY_MS = 24 * 60 * 60 * 1_000L
        const val WEEK_MS = 7 * DAY_MS
        const val SPANS_PER_DAY = (DAY_MS / SPAN_MS).toInt()
        const val CHUNK = 10_000
        const val WARM_UP_RUNS = 3
        const val MEASURED_RUNS = 21
        const val NANOS_PER_MS = 1_000_000L
        const val STRIP_BUDGET_MS = 50L
    }
}
