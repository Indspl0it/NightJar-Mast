package dev.nightjar.mast.baseline.stats

import kotlin.math.max

/** The state of a baseline answer. */
enum class BaselineStatus {
    /** The key has finished learning and the bin has enough data. The value is usable. */
    READY,

    /**
     * The key is still learning, but the bin has data. The value is given, and the correlator
     * must cap any finding that uses it.
     */
    LEARNING,

    /** There is no usable value. Unknown never means "normal". */
    UNKNOWN,
}

/** Why a baseline answer is [BaselineStatus.UNKNOWN]. */
enum class UnknownReason {
    /** The bin has no weekly slot with enough data. */
    NO_DATA,

    /** The clock time is not plausible, so no bin can be chosen. */
    CLOCK_UNKNOWN,

    /** The query value is not valid (negative, not finite, or successes above trials). */
    INVALID_INPUT,

    /** The query does not apply to this kind of metric (for example a binomial test on a rate). */
    WRONG_KIND,

    /** The drift average has no value yet. */
    NO_DRIFT_HISTORY,

    /** The numeric calculation did not give a finite value. */
    NUMERIC_FAILURE,
}

/**
 * One answer of the baseline engine.
 *
 * @property status The state of the answer.
 * @property value The answer value. It is not null exactly when [status] is not
 *   [BaselineStatus.UNKNOWN], and then it is finite.
 * @property learning True while the key is learning. It is true for [BaselineStatus.LEARNING] and
 *   can be true for [BaselineStatus.UNKNOWN].
 * @property daysOfData The distinct days with data that the key holds, 0 to 28.
 * @property unknownReason Why the answer is unknown. It is not null exactly when [status] is
 *   [BaselineStatus.UNKNOWN].
 */
data class BaselineResult(
    val status: BaselineStatus,
    val value: Double?,
    val learning: Boolean,
    val daysOfData: Int,
    val unknownReason: UnknownReason?,
) {
    init {
        require((status == BaselineStatus.UNKNOWN) == (value == null)) { "Only an unknown answer has no value." }
        require(value == null || value.isFinite()) { "A baseline value must be finite: $value" }
        require((status == BaselineStatus.UNKNOWN) == (unknownReason != null)) {
            "Only an unknown answer has a reason."
        }
        require(status != BaselineStatus.LEARNING || learning) { "A learning answer must be marked as learning." }
        require(status != BaselineStatus.READY || !learning) { "A ready answer cannot be learning." }
        require(daysOfData >= 0) { "Days of data cannot be negative: $daysOfData" }
    }

    /** The value only when [status] is [BaselineStatus.READY], else null. */
    val readyValue: Double? get() = if (status == BaselineStatus.READY) value else null

    companion object {
        internal fun unknown(reason: UnknownReason, learning: Boolean, daysOfData: Int): BaselineResult =
            BaselineResult(BaselineStatus.UNKNOWN, null, learning, daysOfData, reason)
    }
}

/**
 * The learned statistics of one bin.
 *
 * @property median The median of the weekly slot values.
 * @property mad The median absolute deviation of the weekly slot values.
 * @property scale The robust standard deviation: 1.4826 x MAD, raised to the configured floors.
 * @property lower The lower edge of the robust band, never below 0.
 * @property upper The upper edge of the robust band.
 * @property ewma The slow drift average of past bin medians, or null when there is none yet.
 * @property slotsUsed The weekly slots that gave a value, 1 to 4.
 */
data class BinSummary(
    val median: Double,
    val mad: Double,
    val scale: Double,
    val lower: Double,
    val upper: Double,
    val ewma: Double?,
    val slotsUsed: Int,
)

/**
 * The baseline of one key at one bin, read at one time. It is an immutable copy: later samples
 * do not change it.
 *
 * @property key The key.
 * @property bin The bin that the answers use.
 * @property learning True while the key is learning.
 * @property daysOfData The distinct days with data that the key holds.
 * @property summary The bin statistics, or null when the bin has no usable data.
 * @property baseReason Why there is no summary, or null when there is one.
 */
class BaselineView internal constructor(
    val key: BaselineKey,
    val bin: Int,
    val learning: Boolean,
    val daysOfData: Int,
    val summary: BinSummary?,
    private val baseReason: UnknownReason?,
    private val config: BaselineConfig,
) {
    private val kind: MetricKind get() = key.metric.metric.kind

    /** The expected value: the median raised to the configured floor for the metric kind. */
    private fun expected(median: Double): Double = when (kind) {
        MetricKind.RATIO -> median.coerceIn(config.minExpectedRatio, 1.0)
        MetricKind.COUNT, MetricKind.AMOUNT -> max(median, config.minExpectedRate)
    }

    /**
     * Returns the upper-tail probability of [x] under this baseline.
     *
     * - Count metric: [x] is the count in one metric unit (for example one hour). The answer is the
     *   Poisson probability P(X ≥ ⌈x⌉) with the expected rate as the mean.
     * - Amount metric: [x] is the amount in one metric unit. The answer is the normal upper tail of
     *   the robust z score (x − median) / scale.
     * - Ratio metric: unknown with [UnknownReason.WRONG_KIND]. Use [binomialTail].
     */
    fun tail(x: Double): BaselineResult {
        val s = summary ?: return unknown(baseReason ?: UnknownReason.NO_DATA)
        if (!x.isFinite() || x < 0.0) return unknown(UnknownReason.INVALID_INPUT)
        val p = when (kind) {
            MetricKind.COUNT -> {
                val k = Distributions.countAtLeast(x) ?: return unknown(UnknownReason.INVALID_INPUT)
                Distributions.poissonUpperTail(k, expected(s.median))
            }
            MetricKind.AMOUNT -> Distributions.normalUpperTail((x - s.median) / s.scale)
            MetricKind.RATIO -> return unknown(UnknownReason.WRONG_KIND)
        }
        return known(p)
    }

    /**
     * Returns [x] divided by the expected value (the median raised to its floor). For example 5.0
     * means five times the baseline. For a ratio metric, [x] is a proportion from 0 to 1.
     */
    fun ratio(x: Double): BaselineResult {
        val s = summary ?: return unknown(baseReason ?: UnknownReason.NO_DATA)
        if (!x.isFinite() || x < 0.0) return unknown(UnknownReason.INVALID_INPUT)
        if (kind == MetricKind.RATIO && x > 1.0) return unknown(UnknownReason.INVALID_INPUT)
        return known(x / expected(s.median))
    }

    /**
     * Ratio metric only: returns the binomial probability P(X ≥ [successes]) for [trials] trials,
     * with the expected proportion as the success probability.
     */
    fun binomialTail(successes: Long, trials: Long): BaselineResult {
        if (kind != MetricKind.RATIO) return unknown(UnknownReason.WRONG_KIND)
        val s = summary ?: return unknown(baseReason ?: UnknownReason.NO_DATA)
        if (trials < 1L || successes < 0L || successes > trials) return unknown(UnknownReason.INVALID_INPUT)
        return known(Distributions.binomialUpperTail(successes, trials, expected(s.median)))
    }

    /**
     * Returns the relative drift of the bin median against the slow drift average:
     * (median − ewma) / ewma, with the ewma raised to its floor. Positive means the bin rises.
     */
    fun drift(): BaselineResult {
        val s = summary ?: return unknown(baseReason ?: UnknownReason.NO_DATA)
        val ewma = s.ewma ?: return unknown(UnknownReason.NO_DRIFT_HISTORY)
        val base = expected(ewma)
        return known((s.median - ewma) / base)
    }

    private fun known(value: Double): BaselineResult {
        if (!value.isFinite()) return unknown(UnknownReason.NUMERIC_FAILURE)
        val status = if (learning) BaselineStatus.LEARNING else BaselineStatus.READY
        return BaselineResult(status, value, learning, daysOfData, null)
    }

    private fun unknown(reason: UnknownReason): BaselineResult = BaselineResult.unknown(reason, learning, daysOfData)

    override fun toString(): String =
        "BaselineView(key=$key, bin=$bin, learning=$learning, days=$daysOfData, summary=$summary, reason=$baseReason)"
}

/**
 * Counters of the baseline engine. Every dropped sample is counted under one reason.
 *
 * @property keys The keys held now.
 * @property evictedKeys Keys removed because [BaselineConfig.maxKeys] was reached.
 * @property droppedFuture Samples dropped because their time was after the clock time.
 * @property droppedStale Samples dropped because their time was before the kept weeks.
 * @property droppedInvalid Samples dropped because a value was not valid.
 * @property droppedClockUnknown Samples dropped because the clock time was not plausible.
 * @property droppedSplitBudget Exposure parts dropped because one interval crossed too many bins.
 * @property saturated Additions that reached the largest count and were held at it.
 * @property rejectedRestores Saved bins that failed validation on restore.
 * @property evictedUnsavedKeys Evicted keys that held changes not saved yet. Eviction takes a key
 *   with no unsaved change first, so this happens only when every held key has unsaved changes.
 * @property deferredRestores Saved bins not restored at a start or SIM change because memory was
 *   full of keys restored in the same pass. They stay saved, and merge when their key comes back.
 */
data class BaselineCounters(
    val keys: Int,
    val evictedKeys: Long,
    val droppedFuture: Long,
    val droppedStale: Long,
    val droppedInvalid: Long,
    val droppedClockUnknown: Long,
    val droppedSplitBudget: Long,
    val saturated: Long,
    val rejectedRestores: Long,
    val evictedUnsavedKeys: Long = 0L,
    val deferredRestores: Long = 0L,
)
