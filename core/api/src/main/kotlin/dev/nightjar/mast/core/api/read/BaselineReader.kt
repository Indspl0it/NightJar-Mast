package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow

/**
 * Reads what is normal on this phone, so that a screen can show a value next to its usual range:
 * identity requests per hour and signal strength in one cell.
 *
 * This interface only reads. Each function emits the current value first, then a new value each
 * time the baseline changes.
 *
 * @since apiLevel 1
 */
public interface BaselineReader {

    /**
     * Emits the identity-request baseline of one SIM: the usual count in each hour of the day and the
     * counts of the last 7 days.
     *
     * @throws IllegalArgumentException when [sim] is [SimSlot.DEVICE].
     * @since apiLevel 1
     */
    public fun identityRequests(sim: SimSlot): Flow<IdentityRateBaseline>

    /**
     * Emits the usual signal range in one cell, or null when the app has no baseline for the cell.
     *
     * @throws IllegalArgumentException when [sim] is [SimSlot.DEVICE] or [cellKey] is not a canonical
     *   cell key.
     * @since apiLevel 1
     */
    public fun signal(cellKey: String, sim: SimSlot): Flow<SignalBaseline?>
}

/**
 * A usual range of a value.
 *
 * @property low The low end. It is a finite number.
 * @property high The high end. It is a finite number that is not below [low].
 * @since apiLevel 1
 */
public data class NormalBand(
    public val low: Double,
    public val high: Double,
) {
    init {
        require(low.isFinite() && high.isFinite()) { "A band needs finite ends." }
        require(high >= low) { "A band cannot end ($high) below its start ($low)." }
    }

    /**
     * True when [value] is inside the band, ends included.
     *
     * @since apiLevel 1
     */
    public operator fun contains(value: Double): Boolean = value in low..high
}

/**
 * The usual identity-request count in one hour of the day.
 *
 * @property hour The hour of the day in the device time zone, from 0 to 23.
 * @property band The usual count in that hour.
 * @since apiLevel 1
 */
public data class HourBand(
    public val hour: Int,
    public val band: NormalBand,
) {
    init {
        require(hour in 0..LAST_HOUR) { "An hour is from 0 to $LAST_HOUR: $hour" }
        require(band.low >= 0.0) { "A count cannot be negative." }
    }

    private companion object {
        const val LAST_HOUR: Int = 23
    }
}

/**
 * The identity requests that the app saw in one hour.
 *
 * @property startMs The start of the hour, in UTC epoch milliseconds.
 * @property count The number of requests.
 * @since apiLevel 1
 */
public data class HourCount(
    public val startMs: Long,
    public val count: Int,
) {
    init {
        require(startMs >= 0) { "A time cannot be negative: $startMs" }
        require(count >= 0) { "A count cannot be negative: $count" }
    }
}

/**
 * The identity-request baseline of one SIM.
 *
 * @property sim The SIM.
 * @property normal The usual count for each hour of the day, each hour at most once. Empty while the
 *   app still learns.
 * @property observed The counts of the last 7 days, one for each hour, in time order, at most 168.
 * @property learningDays How many days the baseline has learned.
 * @property learning True while the baseline is not ready. The screen then shows "Learning".
 * @since apiLevel 1
 */
public data class IdentityRateBaseline(
    public val sim: SimSlot,
    public val normal: List<HourBand>,
    public val observed: List<HourCount>,
    public val learningDays: Int,
    public val learning: Boolean,
) {
    init {
        require(!sim.isDevice) { "A baseline belongs to one SIM." }
        require(normal.map { it.hour }.toSet().size == normal.size) { "Each hour appears once." }
        require(observed.size <= MAX_OBSERVED) { "At most $MAX_OBSERVED hourly counts: ${observed.size}" }
        observed.zipWithNext().forEach { (a, b) ->
            require(b.startMs > a.startMs) { "Hourly counts must be in time order, each hour once." }
        }
        require(learningDays >= 0) { "Learning days cannot be negative: $learningDays" }
    }

    private companion object {
        const val MAX_OBSERVED: Int = 168
    }
}

/**
 * The signal measures that have a usual range.
 *
 * @since apiLevel 1
 */
public enum class SignalMetric {
    /** Reference signal received power, in dBm. */
    RSRP,

    /** Reference signal received quality, in dB. */
    RSRQ,

    /** Signal to interference plus noise ratio, in dB. */
    SINR,
}

/**
 * The usual signal in one cell, for one SIM.
 *
 * @property cellKey The canonical cell key.
 * @property sim The SIM.
 * @property bands The usual range of each measure, each measure at most once.
 * @property sampleCount The number of samples behind the bands.
 * @since apiLevel 1
 */
public data class SignalBaseline(
    public val cellKey: String,
    public val sim: SimSlot,
    public val bands: Map<SignalMetric, NormalBand>,
    public val sampleCount: Int,
) {
    init {
        require(CellKeys.isValid(cellKey)) { "A baseline needs a canonical cell key: $cellKey" }
        require(!sim.isDevice) { "A baseline belongs to one SIM." }
        require(sampleCount >= 0) { "A count cannot be negative: $sampleCount" }
    }
}
