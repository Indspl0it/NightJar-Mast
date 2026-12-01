package dev.nightjar.mast.baseline.place

import dev.nightjar.mast.baseline.stats.BaselineKey
import dev.nightjar.mast.baseline.stats.BaselineMetric
import dev.nightjar.mast.baseline.stats.BaselineResult
import dev.nightjar.mast.baseline.stats.BaselineStats
import dev.nightjar.mast.baseline.stats.BaselineStatus
import dev.nightjar.mast.baseline.stats.BaselineView

/**
 * A baseline answer view with the history of its network applied.
 *
 * While the network of the key has less than [PlaceBaselines.MIN_NETWORK_DAYS] days of history,
 * re-read and identity baselines are learning: a ready answer comes back as learning with the same
 * value, so the correlator caps the signal at Info. Other answers are unchanged except that they
 * are marked as learning.
 *
 * @property view the answer view of the baseline engine.
 * @property networkDays the distinct local days on which the network served the SIM.
 * @property networkLearning true when the short network history makes this baseline learning.
 */
class PlaceBaselineView internal constructor(
    val view: BaselineView,
    val networkDays: Int,
    val networkLearning: Boolean,
) {
    /** True while the key or its network is learning. */
    val learning: Boolean
        get() = view.learning || networkLearning

    /** See [BaselineView.tail]. */
    fun tail(x: Double): BaselineResult = adjust(view.tail(x))

    /** See [BaselineView.ratio]. */
    fun ratio(x: Double): BaselineResult = adjust(view.ratio(x))

    /** See [BaselineView.binomialTail]. */
    fun binomialTail(successes: Long, trials: Long): BaselineResult = adjust(view.binomialTail(successes, trials))

    /** See [BaselineView.drift]. */
    fun drift(): BaselineResult = adjust(view.drift())

    private fun adjust(result: BaselineResult): BaselineResult {
        if (!networkLearning) return result
        return when (result.status) {
            BaselineStatus.READY -> result.copy(status = BaselineStatus.LEARNING, learning = true)
            BaselineStatus.LEARNING, BaselineStatus.UNKNOWN -> result.copy(learning = true)
        }
    }
}

/**
 * Baselines per network, in local time.
 *
 * The baseline keys already hold the network, so each network learns its own normal. This layer
 * adds the history rule for a new place: a network that served the SIM on fewer than
 * [MIN_NETWORK_DAYS] local days keeps the baselines of [networkHistoryMetrics] (by default the
 * identity baseline) learning, even when the key itself has enough data (for example after an import). Local time comes from [LocalZone],
 * which the baseline statistics also use, so after a time-zone change both the bins and the day
 * count follow the new local clock.
 *
 * Thread-safe when [stats] and [history] are.
 */
class PlaceBaselines(
    private val stats: BaselineStats,
    private val history: PlmnHistory,
    private val networkHistoryMetrics: Set<BaselineMetric> = NETWORK_HISTORY_METRICS,
) {
    /**
     * Records that the network of [key] served its SIM at [atMs]. Call it with every sample, so
     * the history counts the days the phone was on that network.
     */
    fun recordServed(key: BaselineKey, atMs: Long) {
        history.record(key.iccidHash, key.operatorPlmn, atMs)
    }

    /** The baseline of [key] for the bin of [atMs] (default: now), with the network history applied. */
    fun baseline(key: BaselineKey, atMs: Long? = null): PlaceBaselineView {
        val days = history.daysOn(key.iccidHash, key.operatorPlmn)
        val networkLearning = key.metric.metric in networkHistoryMetrics && days < MIN_NETWORK_DAYS
        return PlaceBaselineView(stats.baseline(key, atMs), days, networkLearning)
    }

    /** True while [key] or its network is learning. */
    fun isLearning(key: BaselineKey): Boolean = baseline(key).learning

    companion object {
        /** The fewest local days of history a network needs before its baselines may be ready. */
        const val MIN_NETWORK_DAYS: Int = 3

        /** The metrics that stay learning while their network has a short history. */
        val NETWORK_HISTORY_METRICS: Set<BaselineMetric> = setOf(
            BaselineMetric.IDENTITY_EXPOSURE_PER_CONNECTION,
        )
    }
}
