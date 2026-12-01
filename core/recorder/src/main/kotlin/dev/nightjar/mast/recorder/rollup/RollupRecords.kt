package dev.nightjar.mast.recorder.rollup

import dev.nightjar.mast.recorder.health.ModemRate

/**
 * One serving-cell sample as the rollup reads it (a `cell_samples` row).
 *
 * @property tsMs the wall-clock time of the sample.
 * @property sim the SIM slot index.
 * @property netType the network type key, for example `lte` or `nr`.
 * @property cellKey the serving cell key, or null when not known.
 * @property rsrp the RSRP in dBm, or null when absent.
 * @property rsrq the RSRQ in dB, or null when absent.
 * @property sinr the SINR in dB, or null when absent.
 * @property ta the timing advance, or null when absent.
 */
data class RollupSample(
    val tsMs: Long,
    val sim: Int,
    val netType: String,
    val cellKey: String? = null,
    val rsrp: Double? = null,
    val rsrq: Double? = null,
    val sinr: Double? = null,
    val ta: Int? = null,
)

/** The smallest, mean and largest value of one measure in one minute. */
data class MinuteStats(val min: Double, val mean: Double, val max: Double)

/**
 * One `cell_sample_rollups` row: one SIM, one finished minute.
 *
 * @property sim the SIM slot index.
 * @property minuteMs the wall-clock start of the minute.
 * @property cellKey the cell that served longest in the minute, or null when no sample had one.
 * @property netType the network type used longest in the minute, or null when not known.
 * @property netTypeSeconds whole seconds per network type key. The sum is at most 60.
 * @property rsrp the RSRP statistics, or null when no sample of the minute had a valid RSRP.
 * @property rsrq the RSRQ statistics, or null.
 * @property sinr the SINR statistics, or null.
 * @property taMin the smallest timing advance, or null.
 * @property taMax the largest timing advance, or null.
 * @property sampleCount the number of samples taken in the minute. It is 0 for a minute that only
 *   the last sample of the minute before reaches.
 */
data class CellMinuteRollup(
    val sim: Int,
    val minuteMs: Long,
    val cellKey: String?,
    val netType: String?,
    val netTypeSeconds: Map<String, Int>,
    val rsrp: MinuteStats?,
    val rsrq: MinuteStats?,
    val sinr: MinuteStats?,
    val taMin: Int?,
    val taMax: Int?,
    val sampleCount: Int,
) {
    /**
     * [netTypeSeconds] as the flat JSON object of the `net_type_seconds` column, keys in order,
     * for example `{"lte":42,"nr":18}`. The keys are short lower-case words, so they need no
     * escaping.
     */
    val netTypeSecondsJson: String
        get() = netTypeSeconds.entries.sortedBy { it.key }
            .joinToString(separator = ",", prefix = "{", postfix = "}") { "\"${it.key}\":${it.value}" }
}

/**
 * One `modem_rate_rollups` row: the messages of one class in one finished minute.
 *
 * @property minuteMs the wall-clock start of the minute.
 * @property sim the SIM slot index, or -1 for modem-wide counts.
 * @property msgClass the message class.
 * @property count the number of messages, at most [Int.MAX_VALUE].
 * @property bytes their total size.
 */
data class RateMinuteRollup(val minuteMs: Long, val sim: Int, val msgClass: String, val count: Int, val bytes: Long)

/**
 * Where the rollup reads raw rows and writes minute rollups. The app binds it to the store, so
 * the recorder does not depend on the store module.
 */
interface RollupStore {
    /**
     * The `cell_samples` rows of every SIM with a time in `[fromMs, toMs)`, in any order, and the
     * newest row of each SIM before [fromMs]: that row still holds when the window starts.
     */
    suspend fun samples(fromMs: Long, toMs: Long): List<RollupSample>

    /** The `modem_rates` rows with a time in `[fromMs, toMs)`, in any order. */
    suspend fun rates(fromMs: Long, toMs: Long): List<ModemRate>

    /** Inserts the rows, or replaces the rows with the same SIM and minute. */
    suspend fun upsertCellRollups(rows: List<CellMinuteRollup>)

    /** Inserts the rows, or replaces the rows with the same minute, message class and SIM. */
    suspend fun upsertRateRollups(rows: List<RateMinuteRollup>)

    /** The end of the last window that the rollup finished (a minute start), or null before the first run. */
    suspend fun cursor(): Long?

    /** Keeps [endMs] as the end of the last finished window. */
    suspend fun saveCursor(endMs: Long)
}

/**
 * What one rollup run did.
 *
 * @property fromMs the start of the rolled-up time, or null when no minute was due.
 * @property toMs the end of the rolled-up time, or null when no minute was due.
 * @property cellRows the number of cell rollup rows written.
 * @property rateRows the number of rate rollup rows written.
 */
data class RollupResult(val fromMs: Long?, val toMs: Long?, val cellRows: Int, val rateRows: Int) {
    companion object {
        /** Nothing was due. */
        val NOTHING_DUE: RollupResult = RollupResult(null, null, 0, 0)
    }
}
