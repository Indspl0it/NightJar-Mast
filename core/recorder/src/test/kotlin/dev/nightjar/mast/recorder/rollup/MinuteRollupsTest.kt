package dev.nightjar.mast.recorder.rollup

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.recorder.health.ModemRate
import dev.nightjar.mast.recorder.rollup.MinuteRollups.MINUTE_MS
import org.junit.Test
import kotlin.test.assertFailsWith

/** Synthetic cells of the test network 001-01 only. */
class MinuteRollupsTest {
    private val m0 = 1_700_000_040_000L - 1_700_000_040_000L % MINUTE_MS
    private val lte = "lte:001-01:1:256"
    private val nr = "nr:001-01:1:9"

    private fun sample(
        ts: Long,
        net: String = "lte",
        cell: String? = lte,
        rsrp: Double? = -100.0,
        sim: Int = 0,
        ta: Int? = null,
    ) = RollupSample(tsMs = ts, sim = sim, netType = net, cellKey = cell, rsrp = rsrp, ta = ta)

    @Test
    fun aMinuteOfOneHertzSamplesGivesMinMeanMaxAndSixtySeconds() {
        val samples = (0 until 60).map { sample(m0 + it * 1_000L, rsrp = -110.0 + it % 3, ta = it % 4) }

        val rows = MinuteRollups.cellRollups(samples, m0, m0 + MINUTE_MS)

        val row = rows.single()
        assertThat(row.minuteMs).isEqualTo(m0)
        assertThat(row.sampleCount).isEqualTo(60)
        assertThat(row.rsrp).isEqualTo(MinuteStats(-110.0, -109.0, -108.0))
        assertThat(row.taMin).isEqualTo(0)
        assertThat(row.taMax).isEqualTo(3)
        assertThat(row.netTypeSeconds).containsExactly("lte", 60)
        assertThat(row.netType).isEqualTo("lte")
        assertThat(row.cellKey).isEqualTo(lte)
        assertThat(row.rsrq).isNull()
        assertThat(row.netTypeSecondsJson).isEqualTo("{\"lte\":60}")
    }

    @Test
    fun networkTypeSecondsFollowTheSamplesAndTheLongestTypeWins() {
        // 20 s of LTE, then 40 s of NR at 1 Hz.
        val samples = (0 until 20).map { sample(m0 + it * 1_000L) } +
            (20 until 60).map { sample(m0 + it * 1_000L, net = "nr", cell = nr) }

        val row = MinuteRollups.cellRollups(samples, m0, m0 + MINUTE_MS).single()

        assertThat(row.netTypeSeconds).containsExactly("lte", 20, "nr", 40)
        assertThat(row.netType).isEqualTo("nr")
        assertThat(row.cellKey).isEqualTo(nr)
        assertThat(row.netTypeSecondsJson).isEqualTo("{\"lte\":20,\"nr\":40}")
    }

    @Test
    fun theLastSampleHoldsUntilTheEndOfTheWindow() {
        // One sample every 5 s for 20 s, then nothing: the last sample is still the state.
        val samples = (0 until 4).map { sample(m0 + it * 5_000L) }

        val row = MinuteRollups.cellRollups(samples, m0, m0 + MINUTE_MS).single()

        assertThat(row.netTypeSeconds).containsExactly("lte", 60)
        assertThat(row.sampleCount).isEqualTo(4)
    }

    @Test
    fun aSampleHoldsIntoTheFollowingMinutesAndTheirRowsHaveNoSampleOfTheirOwn() {
        val samples = listOf(sample(m0 + 55_000L))

        val rows = MinuteRollups.cellRollups(samples, m0, m0 + 3 * MINUTE_MS)

        assertThat(rows.map { it.minuteMs }).containsExactly(m0, m0 + MINUTE_MS, m0 + 2 * MINUTE_MS).inOrder()
        assertThat(rows[0].netTypeSeconds).containsExactly("lte", 5)
        assertThat(rows[1].netTypeSeconds).containsExactly("lte", 60)
        assertThat(rows[1].sampleCount).isEqualTo(0)
        assertThat(rows[1].rsrp).isEqualTo(MinuteStats(-100.0, -100.0, -100.0))
        assertThat(rows[1].cellKey).isEqualTo(lte)
    }

    @Test
    fun theLastSampleBeforeTheWindowHoldsIntoTheWindow() {
        val samples = listOf(
            sample(m0 - 7_200_000L, net = "gsm", cell = null),
            sample(m0 - 3_600_000L, net = "nr", cell = nr, rsrp = -90.0),
            sample(m0 + 30_000L, net = "lte", rsrp = -110.0),
        )

        val row = MinuteRollups.cellRollups(samples, m0, m0 + MINUTE_MS).single()

        assertThat(row.netTypeSeconds).containsExactly("nr", 30, "lte", 30)
        assertThat(row.sampleCount).isEqualTo(1)
        assertThat(row.rsrp).isEqualTo(MinuteStats(-110.0, -100.0, -90.0))
        assertThat(row.cellKey).isEqualTo(lte)
    }

    @Test
    fun theSignalMeanWeighsEachValueByTheTimeItHeld() {
        // -80 dBm for 15 s, then -120 dBm for 45 s.
        val samples = listOf(sample(m0, rsrp = -80.0), sample(m0 + 15_000L, rsrp = -120.0))

        val row = MinuteRollups.cellRollups(samples, m0, m0 + MINUTE_MS).single()

        assertThat(row.rsrp).isEqualTo(MinuteStats(-120.0, -110.0, -80.0))
    }

    @Test
    fun splittingTheWindowGivesTheSameRows() {
        val samples = (0 until 180).map { sample(m0 + it * 1_000L + 500L, net = if (it % 50 < 25) "lte" else "nr") }

        val whole = MinuteRollups.cellRollups(samples, m0, m0 + 3 * MINUTE_MS)
        val parts = (0 until 3).flatMap { i ->
            val from = m0 + i * MINUTE_MS
            val read = samples.filter { it.tsMs < from + MINUTE_MS }
            MinuteRollups.cellRollups(read, from, from + MINUTE_MS)
        }

        assertThat(parts).isEqualTo(whole)
    }

    @Test
    fun eachSimGetsItsOwnRowsAndSamplesOutsideTheWindowAreIgnored() {
        val samples = listOf(
            sample(m0 + 1_000L, sim = 1),
            sample(m0 + 2_000L, sim = 0),
            sample(m0 + MINUTE_MS + 1_000L, sim = 0),
            sample(m0 - 30_000L, sim = 0),
        )

        val rows = MinuteRollups.cellRollups(samples, m0, m0 + MINUTE_MS)

        assertThat(rows.map { it.sim to it.minuteMs }).containsExactly(0 to m0, 1 to m0).inOrder()
        assertThat(rows.all { it.sampleCount == 1 }).isTrue()
    }

    @Test
    fun brokenValuesAndOddNetworkTypesNeverReadAsMeasurements() {
        val samples = listOf(
            sample(m0, net = "LTE Advanced", rsrp = Double.NaN),
            sample(m0 + 1_000L, rsrp = Double.POSITIVE_INFINITY),
            sample(m0 + 2_000L, rsrp = null, cell = null),
        )

        val row = MinuteRollups.cellRollups(samples, m0, m0 + MINUTE_MS).single()

        assertThat(row.rsrp).isNull()
        assertThat(row.netTypeSeconds.keys).containsExactly(MinuteRollups.OTHER_NET_TYPE, "lte")
        assertThat(row.sampleCount).isEqualTo(3)
    }

    @Test
    fun theSecondsOfAMinuteNeverAddUpToMoreThanSixty() {
        // Half-second steps make three types that each round up.
        val samples = listOf(
            sample(m0, net = "gsm"),
            sample(m0 + 9_500L, net = "lte"),
            sample(m0 + 19_000L, net = "nr"),
            sample(m0 + 28_500L, net = "umts"),
            sample(m0 + 38_000L, net = "gsm"),
            sample(m0 + 47_500L, net = "lte"),
            sample(m0 + 57_000L, net = "nr"),
        )

        val row = MinuteRollups.cellRollups(samples, m0, m0 + MINUTE_MS).single()

        assertThat(row.netTypeSeconds.values.sum()).isAtMost(60)
        assertThat(row.netTypeSeconds.values.all { it in 1..60 }).isTrue()
    }

    @Test
    fun ratesAreSummedPerMinuteSimAndClass() {
        val rates = listOf(
            ModemRate(m0, -1, "f3_total", 10, 100),
            ModemRate(m0 + 10_000L, -1, "f3_total", 5, 50),
            ModemRate(m0 + 10_000L, 0, "meta_0xb0c0", 2, 20),
            ModemRate(m0 + MINUTE_MS, -1, "f3_total", 1, 10),
            ModemRate(m0 + 20_000L, -1, "f3_total", -4, -8),
            ModemRate(m0 + 2 * MINUTE_MS, -1, "f3_total", 99, 990),
        )

        val rows = MinuteRollups.rateRollups(rates, m0, m0 + 2 * MINUTE_MS)

        assertThat(rows).containsExactly(
            RateMinuteRollup(m0, -1, "f3_total", 15, 150),
            RateMinuteRollup(m0, 0, "meta_0xb0c0", 2, 20),
            RateMinuteRollup(m0 + MINUTE_MS, -1, "f3_total", 1, 10),
        ).inOrder()
    }

    @Test
    fun aRateCountAboveTheIntRangeIsCapped() {
        val rates = listOf(
            ModemRate(m0, -1, "f3_total", Int.MAX_VALUE, Long.MAX_VALUE),
            ModemRate(m0 + 10_000L, -1, "f3_total", Int.MAX_VALUE, Long.MAX_VALUE),
        )

        val row = MinuteRollups.rateRollups(rates, m0, m0 + MINUTE_MS).single()

        assertThat(row.count).isEqualTo(Int.MAX_VALUE)
        assertThat(row.bytes).isEqualTo(Long.MAX_VALUE)
    }

    @Test
    fun aWindowMustStartAndEndAtAMinute() {
        assertFailsWith<IllegalArgumentException> { MinuteRollups.cellRollups(emptyList(), m0 + 1, m0 + MINUTE_MS) }
        assertFailsWith<IllegalArgumentException> { MinuteRollups.rateRollups(emptyList(), m0, m0) }
        assertThat(MinuteRollups.minuteOf(-1L)).isEqualTo(-MINUTE_MS)
    }
}
