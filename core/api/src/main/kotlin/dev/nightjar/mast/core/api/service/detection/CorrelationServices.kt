package dev.nightjar.mast.core.api.service.detection

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import nightjar.contract.v1.CellKey

/**
 * The entry point of the correlator. Analyzers hand their findings here.
 *
 * It serves the rule that analyzers never raise alerts themselves: the correlator groups findings
 * into incidents, applies the gates and decides the one verdict the user sees.
 *
 * @since apiLevel 1
 */
public interface FindingSink {
    /**
     * Hands [findings] to the correlator. An empty list does nothing. The call suspends while the
     * correlator queue is full, so a burst of findings slows the producer instead of being lost.
     * When the call returns, the findings are queued; it does not wait for the incident update.
     */
    public suspend fun submit(findings: List<Finding>)
}

/**
 * The incidents that the correlator keeps.
 *
 * It serves the status screen (one verdict that agrees with the evidence) and the alert path.
 *
 * @since apiLevel 1
 */
public interface IncidentFeed {
    /**
     * False until the feed has loaded the stored incidents after start. While it is false, an
     * empty [open] list and a null [worstOpen24h] mean "not known yet", not "all clear".
     */
    public val ready: StateFlow<Boolean>

    /** The open incidents, newest first. */
    public val open: StateFlow<List<Incident>>

    /**
     * The strongest verdict of the incidents open in the last 24 hours, or null when there is
     * none (or the feed is not [ready]).
     */
    public val worstOpen24h: StateFlow<Verdict?>

    /**
     * Every change to an incident (opened, updated, closed) from the time of collection. A slow
     * collector misses no change of the incident state: the latest state of each incident is
     * delivered, intermediate updates of the same incident can be merged.
     */
    public fun changes(): Flow<IncidentUpdate>
}

/**
 * A group of findings that the correlator may turn into an incident.
 *
 * @property type The incident type that the findings point to.
 * @property sims The SIM slots involved. A device-wide finding uses the device slot alone.
 * @property clusterKey The cluster key shared by the findings, or [Finding.NO_CLUSTER].
 * @property cells The cells involved, in first-seen order.
 * @property firstNs The monotonic time of the first finding, in nanoseconds since boot.
 * @property lastNs The monotonic time of the last finding. Not before [firstNs].
 * @since apiLevel 1
 */
public data class IncidentCandidate(
    public val type: IncidentType,
    public val sims: Set<SimSlot>,
    public val clusterKey: String,
    public val cells: List<CellKey>,
    public val firstNs: Long,
    public val lastNs: Long,
) {
    init {
        require(sims.isNotEmpty()) { "An incident candidate needs at least one slot." }
        require(sims.none { it.isDevice } || sims.size == 1) {
            "A candidate is about the device alone or about real SIM slots only: $sims"
        }
        require(clusterKey.isNotEmpty()) { "A candidate needs a cluster key." }
        require(lastNs >= firstNs) { "A candidate cannot end ($lastNs) before it starts ($firstNs)." }
    }
}

/**
 * One correlation rule: it decides the verdict for a candidate from its evidence.
 *
 * Rules come from code and from signed data files. The correlator asks each rule and keeps the
 * strongest verdict. A rule never sees subscriber identifiers.
 *
 * @since apiLevel 1
 */
public interface CorrelationRule {
    /** The rule ID, lower snake_case, unique among the loaded rules. */
    public val id: String

    /**
     * The verdict that this rule gives [candidate] with [evidence], or null when the rule does not
     * apply. It never throws: a rule that cannot decide returns null. It must be a pure function
     * of its arguments, so a replay gives the same result.
     */
    public fun match(candidate: IncidentCandidate, evidence: List<Finding>): Verdict?
}
