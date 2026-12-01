package dev.nightjar.mast.baseline.stats

/**
 * How the samples of a metric are counted and tested.
 */
enum class MetricKind {
    /**
     * Events counted per unit of observed time. The bin value is a rate. Significance uses the
     * Poisson upper tail.
     */
    COUNT,

    /**
     * Successes out of trials, for example identity exposures per connection. The bin value is a
     * proportion from 0 to 1. Significance uses the binomial upper tail.
     */
    RATIO,

    /**
     * An amount (for example bytes) per unit of observed time. The bin value is a rate. Significance
     * uses the normal upper tail of a robust z score (median and MAD).
     */
    AMOUNT,
}

/**
 * The time bins of a metric.
 */
enum class MetricBinning(
    /** The number of bins. */
    val binCount: Int,
    /** The length of one bin period in milliseconds (the nominal length, without DST changes). */
    val periodMs: Long,
) {
    /** One bin for each weekday and hour: 7 x 24 = 168 bins of one hour. */
    WEEKDAY_HOUR(BinCalendar.WEEKDAY_HOUR_BINS, BinCalendar.HOUR_MS),

    /** One bin that covers the full week. Used for rare events such as crashes. */
    WEEK(1, BinCalendar.WEEK_MS),
}

/**
 * A metric that the baseline engine learns.
 *
 * The [id] is the lower snake case name that analyzer descriptors use in `baseline(metric)`.
 *
 * @property id The metric name in lower snake case.
 * @property kind How the samples are counted and tested.
 * @property binning The time bins.
 * @property unitMs The time unit of a rate in milliseconds. A rate is "per [unitMs] of exposure".
 *   It is 0 for [MetricKind.RATIO], which has no time unit.
 * @property qualifier What the qualifier of a [MetricId] holds, or null when the metric has none.
 */
enum class BaselineMetric(
    val id: String,
    val kind: MetricKind,
    val binning: MetricBinning,
    val unitMs: Long,
    val qualifier: QualifierKind?,
) {
    /** Identity exposures (identity requests that expose a permanent identity) per connection. */
    IDENTITY_EXPOSURE_PER_CONNECTION(
        "identity_exposure_per_connection",
        MetricKind.RATIO,
        MetricBinning.WEEKDAY_HOUR,
        0L,
        null,
    ),

    /** Network rejects per hour of observed time, one metric for each cause class. */
    REJECTS_PER_HOUR(
        "rejects_per_hour",
        MetricKind.COUNT,
        MetricBinning.WEEKDAY_HOUR,
        BinCalendar.HOUR_MS,
        QualifierKind.CAUSE_CLASS,
    ),

    /** Modem log packets per idle minute, one metric for each log code. */
    LOG_PACKETS_PER_IDLE_MINUTE(
        "log_packets_per_idle_minute",
        MetricKind.COUNT,
        MetricBinning.WEEKDAY_HOUR,
        BinCalendar.MINUTE_MS,
        QualifierKind.LOG_CODE,
    ),

    /** Modem log bytes per idle minute, one metric for each log code. */
    LOG_BYTES_PER_IDLE_MINUTE(
        "log_bytes_per_idle_minute",
        MetricKind.AMOUNT,
        MetricBinning.WEEKDAY_HOUR,
        BinCalendar.MINUTE_MS,
        QualifierKind.LOG_CODE,
    ),

    /** System information re-reads per hour of observed time. */
    SI_REREADS_PER_HOUR("si_rereads_per_hour", MetricKind.COUNT, MetricBinning.WEEKDAY_HOUR, BinCalendar.HOUR_MS, null),

    /** Modem crashes per week of observed time. */
    CRASHES_PER_WEEK("crashes_per_week", MetricKind.COUNT, MetricBinning.WEEK, BinCalendar.WEEK_MS, null),

    /** Radio link failures per hour of observed time. */
    RLF_PER_HOUR("rlf_per_hour", MetricKind.COUNT, MetricBinning.WEEKDAY_HOUR, BinCalendar.HOUR_MS, null),
    ;

    /** What a metric qualifier holds. */
    enum class QualifierKind {
        /** The reject cause class, in lower snake case (for example `identity`, `congestion`). */
        CAUSE_CLASS,

        /** The modem log code as lower case hex digits without a prefix (for example `b0c0`). */
        LOG_CODE,
    }

    companion object {
        /** Returns the metric with the name [id], or null when no metric has that name. */
        fun fromId(id: String): BaselineMetric? = entries.firstOrNull { it.id == id }
    }
}

/**
 * One metric with its qualifier, for example the rejects per hour of one cause class.
 *
 * @property metric The metric.
 * @property qualifier The qualifier. It is required when [BaselineMetric.qualifier] is not null and
 *   must be null otherwise.
 */
data class MetricId(val metric: BaselineMetric, val qualifier: String? = null) {
    init {
        val kind = metric.qualifier
        if (kind == null) {
            require(qualifier == null) { "The metric ${metric.id} takes no qualifier: $qualifier" }
        } else {
            requireNotNull(qualifier) { "The metric ${metric.id} needs a qualifier." }
            require(qualifier.length in 1..MAX_QUALIFIER_LENGTH) {
                "A qualifier has 1 to $MAX_QUALIFIER_LENGTH characters: ${qualifier.length}"
            }
            val valid = when (kind) {
                BaselineMetric.QualifierKind.CAUSE_CLASS -> CAUSE_CLASS_PATTERN.matches(qualifier)
                BaselineMetric.QualifierKind.LOG_CODE -> LOG_CODE_PATTERN.matches(qualifier)
            }
            require(valid) { "The qualifier \"$qualifier\" is not a valid ${kind.name.lowercase()}." }
        }
    }

    /** The text key: the metric name, then `:` and the qualifier when there is one. */
    val key: String get() = if (qualifier == null) metric.id else "${metric.id}:$qualifier"

    override fun toString(): String = key

    companion object {
        /** The longest qualifier. */
        const val MAX_QUALIFIER_LENGTH: Int = 32

        private val CAUSE_CLASS_PATTERN = Regex("[a-z][a-z0-9_]*")
        private val LOG_CODE_PATTERN = Regex("[0-9a-f]{1,4}")

        /**
         * Parses a text key that [key] gave. Returns null when the text names no metric or the
         * qualifier is not valid. It never throws.
         */
        fun parse(text: String): MetricId? {
            val name = text.substringBefore(':')
            val metric = BaselineMetric.fromId(name) ?: return null
            val qualifier = if (text.contains(':')) text.substringAfter(':') else null
            return try {
                MetricId(metric, qualifier)
            } catch (e: IllegalArgumentException) {
                null
            }
        }
    }
}
