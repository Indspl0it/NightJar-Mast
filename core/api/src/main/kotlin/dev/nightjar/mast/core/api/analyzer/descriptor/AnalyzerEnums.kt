package dev.nightjar.mast.core.api.analyzer.descriptor

import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import nightjar.contract.v1.Confidence

/**
 * How an analyzer finds its signal. The YAML value is the lower-case name.
 *
 * @since apiLevel 1
 */
@Serializable
public enum class AnalyzerKind {
    /**
     * A state machine over events. The descriptor gives `states` and `transitions`.
     *
     * @since apiLevel 1
     */
    @SerialName("sequence")
    SEQUENCE,

    /**
     * A rate test against a learned baseline. The descriptor gives `metric`, `baseline`, `test`
     * and `threshold`.
     *
     * @since apiLevel 1
     */
    @SerialName("rate")
    RATE,

    /**
     * A predicate over one event. A pure guard-expression predicate uses this kind.
     *
     * @since apiLevel 1
     */
    @SerialName("signature")
    SIGNATURE,

    /**
     * A check that two or more sources agree.
     *
     * @since apiLevel 1
     */
    @SerialName("consistency")
    CONSISTENCY,

    /**
     * A check of the health of the modem or of the event pipeline.
     *
     * @since apiLevel 1
     */
    @SerialName("health")
    HEALTH,
}

/**
 * The statistical test of a rate analyzer.
 *
 * @since apiLevel 1
 */
@Serializable
public enum class RateTest {
    /**
     * Poisson tail test. The threshold is a tail probability, more than 0 and less than 1.
     *
     * @since apiLevel 1
     */
    @SerialName("poisson")
    POISSON,

    /**
     * Binomial tail test. The threshold is a tail probability, more than 0 and less than 1.
     *
     * @since apiLevel 1
     */
    @SerialName("binomial")
    BINOMIAL,

    /**
     * Exponentially weighted moving average. The threshold is a number of standard deviations,
     * more than 0.
     *
     * @since apiLevel 1
     */
    @SerialName("ewma")
    EWMA,
}

/**
 * The lowest event confidence that an analyzer accepts. The YAML value is the upper-case name.
 *
 * @since apiLevel 1
 */
@Serializable
public enum class MinConfidence(private val rank: Int) {
    /** Only high-confidence events. @since apiLevel 1 */
    HIGH(3),

    /** Medium-confidence and high-confidence events. @since apiLevel 1 */
    MEDIUM(2),

    /** All events with a known confidence. @since apiLevel 1 */
    LOW(1),
    ;

    /**
     * Returns true when an event with [confidence] is good enough for the analyzer.
     * An event with an unknown confidence is never good enough.
     *
     * @since apiLevel 1
     */
    public fun accepts(confidence: Confidence): Boolean {
        val eventRank = when (confidence) {
            Confidence.CONFIDENCE_HIGH -> HIGH.rank
            Confidence.CONFIDENCE_MEDIUM -> MEDIUM.rank
            Confidence.CONFIDENCE_LOW -> LOW.rank
            else -> return false
        }
        return eventRank >= rank
    }
}

/**
 * A state in which an analyzer cannot run, as the capability registry reports it.
 * Each entry in the descriptor `unavailable` list gives the reason text for one state.
 *
 * @property status The registry status that this state stands for.
 * @since apiLevel 1
 */
@Serializable
public enum class UnavailableState(public val status: AvailabilityStatus) {
    /** No data source on this phone gives the needed data. @since apiLevel 1 */
    @SerialName("unavailable")
    UNAVAILABLE(AvailabilityStatus.UNAVAILABLE),

    /** A higher install level gives the needed data. @since apiLevel 1 */
    @SerialName("needs_install")
    NEEDS_INSTALL(AvailabilityStatus.NEEDS_INSTALL),

    /** The user must give a permission first. @since apiLevel 1 */
    @SerialName("needs_permission")
    NEEDS_PERMISSION(AvailabilityStatus.NEEDS_PERMISSION),

    /** The data source exists but the app did not verify it on this phone. @since apiLevel 1 */
    @SerialName("unverified")
    UNVERIFIED(AvailabilityStatus.UNVERIFIED),

    /** The data source works with less detail than usual. @since apiLevel 1 */
    @SerialName("degraded")
    DEGRADED(AvailabilityStatus.DEGRADED),
}
