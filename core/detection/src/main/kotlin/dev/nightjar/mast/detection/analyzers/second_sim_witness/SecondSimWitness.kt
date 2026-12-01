package dev.nightjar.mast.detection.analyzers.second_sim_witness

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import kotlin.math.abs

/** The witness result. */
enum class WitnessOutcome(val key: String) {
    /** The other SIM showed the same behaviour. */
    SAME("same"),

    /** The other SIM, an independent witness, did not show it. */
    DIFFERENT("different"),

    /** The witness cannot decide. Unknown never lowers. */
    UNKNOWN("unknown"),
}

/**
 * What the caller knows about one SIM at the time of the query.
 *
 * @property sim the SIM slot.
 * @property homePlmn the home network of the SIM, or null when it is not known.
 * @property registered true when the SIM is registered, false when it is not, null when it is not
 *   known.
 */
data class SimView(val sim: SimSlot, val homePlmn: Plmn?, val registered: Boolean?)

/**
 * The answer of the witness query.
 *
 * @property outcome same, different or unknown.
 * @property ruleId the rule that covers the signal, or null when no rule lists it.
 * @property lowers true when the verdict engine may lower the incident by one step: the outcome is
 *   same and the rule lowers.
 * @property settled false while the window after the signal is still open: the outcome can still
 *   change from different to same. Query again after the window.
 * @property gateResult the gate result for the finding. It fires only when [lowers] is true. Its
 *   evidence records the outcome in every case.
 */
data class WitnessResult(
    val outcome: WitnessOutcome,
    val ruleId: String?,
    val lowers: Boolean,
    val settled: Boolean,
    val gateResult: GateResult,
)

/**
 * The second-SIM witness query. For a signal on one SIM it checks whether the other SIM, on a
 * different home network, showed the same behaviour at the same time, by the rules of the witness
 * config.
 *
 * The caller feeds the events of every SIM to [observe] and the findings of every SIM to
 * [observeFinding], then asks [query] for a finding. The log keeps at most [maxObservations]
 * observations, each for at most [maxAgeNs]. It is safe to call from several threads.
 *
 * The result is unknown, and never lowers, when:
 * - the rules did not load ([rules] is null);
 * - there is no other SIM, or no match was found and the other SIM is not registered now or its
 *   state is not known (a SIM without service cannot show that it was not affected);
 * - a home network is not known, or both SIMs use the same home network (not independent);
 * - the query names the same SIM twice, or a device-wide finding;
 * - no rule lists the signal key (record only).
 *
 * @param rules the witness rules, or null when the config did not load.
 */
class SecondSimWitness(
    private val rules: WitnessRules?,
    private val maxObservations: Int = MAX_OBSERVATIONS,
    private val maxAgeNs: Long = MAX_AGE_NS,
) {
    init {
        require(maxObservations > 0) { "The log keeps at least one observation: $maxObservations" }
        require(maxAgeNs > 0) { "The log keeps observations for some time: $maxAgeNs" }
    }

    /** The kind of an observation. */
    enum class Kind {
        /** The SIM moved to an older network type. */
        NET_TYPE_DOWN,

        /** The SIM lost service. */
        SERVICE_LOSS,

        /** A system information change or a barred cell on the tower of the SIM. */
        CELL_CHANGE,

        /** A finding of the SIM, with its signal key. */
        SIGNAL,
    }

    /**
     * One behaviour of one SIM.
     *
     * @property signalKey the finding reason for [Kind.SIGNAL], else null.
     */
    data class Observation(val sim: SimSlot, val kind: Kind, val signalKey: String?, val atNs: Long)

    private val lock = Any()
    private val observations = ArrayDeque<Observation>()
    private val lastNetType = HashMap<Int, NetType>()
    private val lastValueTag = LinkedHashMap<String, Int>()

    /** The observations in the log, oldest first. */
    fun observations(): List<Observation> = synchronized(lock) { observations.toList() }

    /**
     * Adds the behaviour in [event]: a loss of service or a move to an older network type
     * (registration state), a new value tag or a barred cell (system information). Device-wide
     * events and other event types add nothing.
     */
    fun observe(event: NormalizedEvent) {
        if (event.sim < 0) return
        val sim = SimSlot(event.sim)
        val at = event.ts_elapsed_ns
        event.registration_state?.let { reg ->
            synchronized(lock) {
                if (reg.state in LOSS_STATES || reg.net_type == NetType.NET_TYPE_NONE) add(Observation(sim, Kind.SERVICE_LOSS, null, at))
                val rank = rankOf(reg.net_type)
                if (rank != null) {
                    val before = lastNetType[event.sim]?.let { rankOf(it) }
                    if (before != null && rank < before) add(Observation(sim, Kind.NET_TYPE_DOWN, null, at))
                    lastNetType[event.sim] = reg.net_type
                }
            }
        }
        event.system_info_observed?.let { sib ->
            val cell = sib.cell?.let { runCatching { CellKeys.fromProto(it) }.getOrNull() }
            synchronized(lock) {
                var changed = sib.barred || sib.frequency_barred
                if (cell != null && sib.sib.isNotBlank()) {
                    val key = "${event.sim}|$cell|${sib.sib.take(MAX_SIB_CHARS)}"
                    val old = lastValueTag.remove(key)
                    if (old != null && old != sib.value_tag) changed = true
                    lastValueTag[key] = sib.value_tag
                    while (lastValueTag.size > MAX_VALUE_TAGS) lastValueTag.remove(lastValueTag.keys.first())
                }
                if (changed) add(Observation(sim, Kind.CELL_CHANGE, null, at))
            }
        }
    }

    /** Adds [finding] as a signal of its SIM. A device-wide finding adds nothing. */
    fun observeFinding(finding: Finding) {
        if (finding.sim.isDevice) return
        val key = finding.reason.takeIf { it.isNotBlank() && it.length <= MAX_KEY_CHARS } ?: return
        synchronized(lock) { add(Observation(finding.sim, Kind.SIGNAL, key, finding.tsElapsedNs)) }
    }

    /**
     * The witness result for [signal], a finding of the SIM in [own]. [other] is the other SIM, or
     * null on a phone with one active SIM. [nowNs] is the current time, to tell whether the window
     * after the signal has passed.
     */
    fun query(signal: Finding, own: SimView, other: SimView?, nowNs: Long): WitnessResult =
        query(signal.sim, signal.reason, signal.tsElapsedNs, own, other, nowNs)

    /**
     * The witness result for a finding of [sim] with the reason [signalKey] at [at], when the
     * caller has no [Finding] object (the context gate). The other parameters are as in the
     * overload above.
     */
    fun query(sim: SimSlot, signalKey: String, at: Long, own: SimView, other: SimView?, nowNs: Long): WitnessResult {
        val strings = rules?.strings
        val rule = rules?.ruleFor(signalKey)
        fun unknown(reason: String, key: String?) = result(WitnessOutcome.UNKNOWN, rule, settled = true, key ?: FALLBACK_KEY, "reason" to reason)
        if (rules == null || strings == null) return unknown("no_rules", null)
        if (sim.isDevice || sim != own.sim) return unknown("bad_input", strings.notAvailable)
        if (other == null) return unknown("single_sim", strings.notAvailable)
        if (other.sim == own.sim || other.sim.isDevice) return unknown("bad_input", strings.notAvailable)
        val ownHome = own.homePlmn ?: return unknown("network_unknown", strings.notAvailable)
        val otherHome = other.homePlmn ?: return unknown("network_unknown", strings.notAvailable)
        if (ownHome == otherHome) return unknown("same_network", strings.unknownSameNetwork)
        if (rule == null) return unknown("unlisted_signal", strings.notAvailable)
        val match = synchronized(lock) {
            observations
                .filter { it.sim == other.sim && distance(it.atNs, at) <= rule.windowNs && matches(rule, signalKey, it) }
                .minByOrNull { distance(it.atNs, at) }
        }
        val settled = nowNs >= AnalyzerSupport.saturatingAdd(at, rule.windowNs)
        return if (match != null) {
            result(
                WitnessOutcome.SAME,
                rule,
                settled = true,
                strings.same,
                "witness_sim" to match.sim.index.toString(),
                "delta_s" to (distance(match.atNs, at) / SECOND_NS).toString(),
            )
        } else if (other.registered != true) {
            // A SIM without service now cannot show that it was not affected.
            unknown("other_not_registered", strings.notAvailable)
        } else {
            result(WitnessOutcome.DIFFERENT, rule, settled, strings.different)
        }
    }

    private fun matches(rule: WitnessRule, signalKey: String, observation: Observation): Boolean = when (rule.match) {
        WitnessMatch.NET_TYPE_CHANGE_OR_SERVICE_LOSS -> observation.kind == Kind.NET_TYPE_DOWN || observation.kind == Kind.SERVICE_LOSS
        WitnessMatch.SAME_CHANGE_OWN_CELL ->
            observation.kind == Kind.CELL_CHANGE || (observation.kind == Kind.SIGNAL && observation.signalKey in rule.signals)
        WitnessMatch.SAME_BEHAVIOUR -> observation.kind == Kind.SIGNAL && observation.signalKey == signalKey
    }

    private fun result(
        outcome: WitnessOutcome,
        rule: WitnessRule?,
        settled: Boolean,
        explanationKey: String,
        vararg evidence: Pair<String, String>,
    ): WitnessResult {
        val lowers = outcome == WitnessOutcome.SAME && rule?.lowers == true
        val gate = GateResult(
            id = GateId.SECOND_SIM_WITNESS,
            fired = lowers,
            explanationKey = explanationKey,
            evidence = mapOf("result" to outcome.key, "lowers" to lowers.toString()) +
                (rule?.let { mapOf("rule" to it.id) } ?: emptyMap()) + evidence,
        )
        return WitnessResult(outcome, rule?.id, lowers, settled, gate)
    }

    /** Adds [observation] and drops what is too old or over the size limit. Holds [lock]. */
    private fun add(observation: Observation) {
        observations.addLast(observation)
        val newest = observations.maxOf { it.atNs }
        val cutoff = AnalyzerSupport.saturatingSub(newest, maxAgeNs)
        observations.removeAll { it.atNs < cutoff }
        while (observations.size > maxObservations) observations.removeFirst()
    }

    companion object {
        /** The most observations in the log. */
        const val MAX_OBSERVATIONS: Int = 512

        /** Observations stay in the log for 30 minutes: longer than the longest rule window. */
        const val MAX_AGE_NS: Long = 30L * 60L * 1_000_000_000L

        /** The explanation key when the rules did not load. */
        const val FALLBACK_KEY: String = "second_sim_witness_na_single_sim"

        private const val SECOND_NS: Long = 1_000_000_000L
        private const val MAX_VALUE_TAGS = 128
        private const val MAX_SIB_CHARS = 16
        private const val MAX_KEY_CHARS = 128

        private val LOSS_STATES: Set<RegistrationState.State> = setOf(
            RegistrationState.State.STATE_SEARCHING,
            RegistrationState.State.STATE_DENIED,
            RegistrationState.State.STATE_LIMITED_SERVICE,
            RegistrationState.State.STATE_EMERGENCY_ONLY,
            RegistrationState.State.STATE_NO_SERVICE,
            RegistrationState.State.STATE_DEREGISTERED,
        )

        /** The age rank of a radio network type: higher is newer. Null when it has no rank. */
        internal fun rankOf(type: NetType): Int? = when (type) {
            NetType.NET_TYPE_GSM -> 1
            NetType.NET_TYPE_UMTS -> 2
            NetType.NET_TYPE_LTE -> 3
            NetType.NET_TYPE_NR_NSA -> 4
            NetType.NET_TYPE_NR_SA -> 5
            else -> null
        }

        private fun distance(a: Long, b: Long): Long {
            val d = AnalyzerSupport.saturatingSub(a, b)
            return if (d == Long.MIN_VALUE) Long.MAX_VALUE else abs(d)
        }
    }
}
