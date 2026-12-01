package dev.nightjar.mast.baseline.stats

import dev.nightjar.mast.dal.api.model.Plmn
import java.time.ZoneId
import java.time.ZoneOffset

/** A clock that tests move by hand. */
internal class TestClock(var nowMs: Long) {
    fun advance(ms: Long) {
        nowMs += ms
    }
}

internal object TestTimes {
    /** Monday 2026-11-23 00:00 UTC, the start of epoch week 2969. */
    const val T0: Long = 1_795_392_000_000L
    const val T0_WEEK: Long = 2969L
    const val HOUR: Long = BinCalendar.HOUR_MS
    const val MINUTE: Long = BinCalendar.MINUTE_MS
    const val DAY: Long = BinCalendar.DAY_MS
    const val WEEK: Long = BinCalendar.WEEK_MS

    /** Monday 00:00 UTC of [week]. */
    fun weekStart(week: Long): Long = T0 + (week - T0_WEEK) * WEEK
}

internal object TestKeys {
    /** A synthetic ICCID hash (hex, as the store hasher gives). */
    const val SIM_A: String = "0123456789abcdef0123456789abcdef"
    const val SIM_B: String = "fedcba9876543210fedcba9876543210"
    val TEST_PLMN: Plmn = Plmn("001", "01")

    fun key(metric: BaselineMetric, qualifier: String? = null, sim: String = SIM_A, cluster: String? = null): BaselineKey =
        BaselineKey(sim, TEST_PLMN, MetricId(metric, qualifier), cluster)

    val rereads: BaselineKey = key(BaselineMetric.SI_REREADS_PER_HOUR)
    val crashes: BaselineKey = key(BaselineMetric.CRASHES_PER_WEEK)
    val exposure: BaselineKey = key(BaselineMetric.IDENTITY_EXPOSURE_PER_CONNECTION)
    val logBytes: BaselineKey = key(BaselineMetric.LOG_BYTES_PER_IDLE_MINUTE, "b0c0")
}

internal fun newStats(
    clock: TestClock,
    config: BaselineConfig = BaselineConfig(),
    zone: ZoneId = ZoneOffset.UTC,
): BaselineStats = BaselineStats(config, nowMs = { clock.nowMs }, zone = { zone })

/** Decodes every saved bin of [key] into (stored bin, record). */
internal fun BaselineStats.records(key: BaselineKey): Map<Int, BinRecord> =
    savedBins(key).associate { saved -> saved.bin to checkNotNull(BinCodec.decode(saved.data)) }
