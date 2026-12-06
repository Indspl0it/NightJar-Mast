package dev.nightjar.mast.correlation.incident

import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.correlation.types.IncidentTypeCard
import dev.nightjar.mast.correlation.types.TypedVerdict
import dev.nightjar.mast.correlation.verdict.VerdictResult
import dev.nightjar.mast.correlation.verdict.VerdictSignal

/** Gives the current wall-clock time in milliseconds since the Unix epoch. */
public fun interface WallClock {
    public fun nowMs(): Long
}

/**
 * Windows and limits of [IncidentManager].
 *
 * @property foldWindowMs a new group folds into an incident on the same SIM and cluster whose last
 *   activity is at most this long before the first finding of the group. The edge is inclusive. An
 *   Info incident without a cluster (a SIM-level or device-level finding) folds on the same SIM,
 *   incident type and local day inside the same window.
 * @property statusLookbackLimit the most stored incidents that one status computation reads.
 * @property maxTracked the most incidents kept in memory. Open incidents are never dropped; the
 *   closed incident with the oldest activity goes first.
 * @property maxFindingsPerIncident the most findings that one incident keeps. Later findings
 *   still count for the verdict and the times.
 * @property maxHistory the most verdict changes kept for one incident. The first change (the
 *   opening) is always kept.
 */
public data class IncidentConfig(
    public val foldWindowMs: Long = DEFAULT_FOLD_WINDOW_MS,
    public val statusLookbackLimit: Int = DEFAULT_STATUS_LOOKBACK_LIMIT,
    public val maxTracked: Int = DEFAULT_MAX_TRACKED,
    public val maxFindingsPerIncident: Int = DEFAULT_MAX_FINDINGS,
    public val maxHistory: Int = DEFAULT_MAX_HISTORY,
) {
    init {
        require(foldWindowMs > 0) { "The fold window must be positive: $foldWindowMs" }
        require(statusLookbackLimit >= 1) { "The status must read at least one incident: $statusLookbackLimit" }
        require(maxTracked >= 1) { "At least one incident must fit: $maxTracked" }
        require(maxFindingsPerIncident >= 1) { "At least one finding must fit: $maxFindingsPerIncident" }
        require(maxHistory >= 2) { "At least two verdict changes must fit: $maxHistory" }
    }

    public companion object {
        public const val DEFAULT_FOLD_WINDOW_MS: Long = 30L * 60L * 1000L
        public const val DEFAULT_STATUS_LOOKBACK_LIMIT: Int = 500
        public const val DEFAULT_MAX_TRACKED: Int = 256
        public const val DEFAULT_MAX_FINDINGS: Int = 1024
        public const val DEFAULT_MAX_HISTORY: Int = 64
    }
}

/** Why the verdict of an incident was evaluated. */
public enum class VerdictCause(public val key: String) {
    /** The incident opened. */
    OPENED("opened"),

    /** A new finding came into a group of the incident. */
    SIGNAL("signal"),

    /** A new group folded into the incident. */
    FOLD("fold"),

    /** A gate started or stopped firing. */
    GATE_CHANGE("gate_change"),
}

/**
 * One entry of the verdict history of an incident.
 *
 * @property atMs the wall-clock time of the change, in milliseconds: the latest finding time, or
 *   the clock time for a gate change.
 * @property verdict the verdict after the change.
 * @property verdictBeforeGates the verdict before gates after the change.
 * @property cause why the verdict was evaluated.
 */
public data class VerdictChange(
    public val atMs: Long,
    public val verdict: Verdict,
    public val verdictBeforeGates: Verdict,
    public val cause: VerdictCause,
)

/**
 * One incident change with the correlation detail behind it.
 *
 * The notification policy reads this. [update] is what [IncidentManager]
 * publishes as its [dev.nightjar.mast.core.api.read.IncidentStream].
 *
 * @property update the change.
 * @property clusterKey the tower cluster of the incident, or null when it is not known.
 * @property card the incident-type card, or null when the type is Info.
 * @property result the live verdict result of the latest evaluation, before the rising rule.
 * @property typed the verdict after the card and its special condition, before the rising rule.
 * @property signals every signal of the incident, also the excluded ones, after the modem
 *   restart reclassification.
 * @property gateStates the gate states of the evaluation.
 * @property folded true when the change folded a repeat into the incident without a higher
 *   verdict. Such a change never creates a notification.
 * @property cause why the incident was evaluated.
 * @property history the verdict history of the incident, oldest first.
 */
public data class IncidentEvent(
    public val update: IncidentUpdate,
    public val clusterKey: String?,
    public val card: IncidentTypeCard?,
    public val result: VerdictResult,
    public val typed: TypedVerdict,
    public val signals: List<VerdictSignal>,
    public val gateStates: Map<GateId, Boolean>,
    public val folded: Boolean,
    public val cause: VerdictCause,
    public val history: List<VerdictChange>,
)
