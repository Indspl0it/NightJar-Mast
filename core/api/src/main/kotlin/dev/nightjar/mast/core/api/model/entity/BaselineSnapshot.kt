package dev.nightjar.mast.core.api.model.entity

import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * The learned baseline of one metric, for one SIM, network and area, at one point in time.
 *
 * @property sim The SIM slot. [SimSlot.DEVICE] means the baseline covers all SIMs.
 * @property plmn The network, as MCC-MNC text (for example "001-01"). To parse it, use the
 *   detection model's `Plmn` type.
 * @property metric The ID of the metric.
 * @property areaKey The area that the baseline covers. Empty means all areas.
 * @property bin The time bin, or [GLOBAL_BIN] for a baseline that covers all times.
 * @property stats The learned statistics by name, for example "median", "mad" (median absolute
 *   deviation), "ewma" (exponentially weighted moving average) or "n" (sample count).
 * @property learningState The learning state, as the baseline engine names it.
 * @property learningDays The number of days of data that the baseline holds.
 * @property updatedMs When the baseline last changed, in UTC epoch milliseconds.
 * @since apiLevel 1
 */
public data class BaselineSnapshot(
    public val sim: SimSlot,
    public val plmn: String,
    public val metric: String,
    public val areaKey: String = "",
    public val bin: Int = GLOBAL_BIN,
    public val stats: Map<String, Double>,
    public val learningState: String,
    public val learningDays: Int,
    public val updatedMs: Long,
) {
    init {
        require(metric.isNotEmpty()) { "A baseline needs a metric ID." }
        require(bin >= GLOBAL_BIN) { "A time bin must be $GLOBAL_BIN or more: $bin" }
        require(learningDays >= 0) { "Learning days cannot be negative: $learningDays" }
    }

    /** @since apiLevel 1 */
    public companion object {
        /**
         * The bin value of a baseline that covers all times.
         *
         * @since apiLevel 1
         */
        public const val GLOBAL_BIN: Int = -1
    }
}
