package dev.nightjar.mast.context.gates

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlin.math.abs

/**
 * One behaviour that a SIM showed: a behaviour tag of a finding, on a tower cluster.
 *
 * @property plmn the network that the SIM used at that time, or null when it is not known.
 */
data class BehaviourObservation(
    val sim: SimSlot,
    val plmn: Plmn?,
    val tag: String,
    val clusterKey: String,
    val atNs: Long,
)

/**
 * The answer of the second SIM witness check.
 *
 * @property witness the observation of the other SIM that matches, or null when there is none.
 * @property known false when the check could not decide: the network of this SIM is not known.
 */
data class WitnessAnswer(val witness: BehaviourObservation?, val known: Boolean)

/**
 * The recent behaviour observations of all SIMs, for the second SIM witness gate. The app adds the
 * findings of each SIM with [recordFinding]. It keeps at most [maxSize] observations, each for at
 * most [maxAgeNs]. It is safe to call from several threads.
 */
class WitnessLog(
    private val maxSize: Int = GateTiming.MAX_WITNESS_OBSERVATIONS,
    private val maxAgeNs: Long = GateTiming.WITNESS_MAX_AGE_NS,
) {
    init {
        require(maxSize > 0) { "The log keeps at least one observation: $maxSize" }
        require(maxAgeNs > 0) { "The log keeps observations for some time: $maxAgeNs" }
    }

    private val lock = Any()
    private val observations = ArrayDeque<BehaviourObservation>()

    /**
     * Adds the behaviour tags of [finding], seen while its SIM used [plmn]. A device-wide finding,
     * or a finding without a tower cluster, adds nothing: it never witnesses another finding.
     */
    fun recordFinding(finding: Finding, plmn: Plmn?) {
        if (finding.sim.isDevice || finding.clusterKey == Finding.NO_CLUSTER) return
        finding.tags.asSequence()
            .filter { it.isNotBlank() }
            .distinct()
            .take(GateTiming.MAX_TAGS_PER_FINDING)
            .forEach { record(BehaviourObservation(finding.sim, plmn, it, finding.clusterKey, finding.tsElapsedNs)) }
    }

    /** Adds one observation. A device-wide one or one without a tower cluster adds nothing. */
    fun record(observation: BehaviourObservation) {
        if (observation.sim.isDevice || observation.tag.isBlank()) return
        if (observation.clusterKey.isBlank() || observation.clusterKey == Finding.NO_CLUSTER) return
        synchronized(lock) {
            observations.addLast(observation)
            val newest = observations.maxOf { it.atNs }
            if (newest >= Long.MIN_VALUE + maxAgeNs) {
                val cutoff = newest - maxAgeNs
                observations.removeAll { it.atNs < cutoff }
            }
            while (observations.size > maxSize) observations.removeFirst()
        }
    }

    /**
     * Looks for another SIM that showed one of [tags] on [clusterKey] within
     * [GateTiming.WITNESS_WINDOW_NS] before or after [atNs], while it used a network other than
     * [ownPlmn]. An observation without a known network never witnesses: it may be the same
     * operator. The answer is not known when [ownPlmn] is null.
     */
    fun witness(sim: SimSlot, ownPlmn: Plmn?, tags: Collection<String>, clusterKey: String, atNs: Long): WitnessAnswer {
        if (ownPlmn == null) return WitnessAnswer(null, known = false)
        if (clusterKey.isBlank() || clusterKey == Finding.NO_CLUSTER || tags.isEmpty()) {
            return WitnessAnswer(null, known = true)
        }
        synchronized(lock) {
            val match = observations
                .filter { it.sim != sim && it.clusterKey == clusterKey && it.tag in tags }
                .filter { it.plmn != null && it.plmn != ownPlmn }
                .filter { distance(it.atNs, atNs) <= GateTiming.WITNESS_WINDOW_NS }
                .minByOrNull { distance(it.atNs, atNs) }
            return WitnessAnswer(match, known = true)
        }
    }

    private fun distance(a: Long, b: Long): Long {
        val diff = a - b
        // Overflow of the difference: the two times are far apart.
        if ((a xor b) < 0 && (a xor diff) < 0) return Long.MAX_VALUE
        return if (diff == Long.MIN_VALUE) Long.MAX_VALUE else abs(diff)
    }
}
