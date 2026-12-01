package dev.nightjar.mast.context.gates

import dev.nightjar.mast.context.state.ContextRecord
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.freshOrNull
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.core.api.service.detection.GateFunctions
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import nightjar.contract.v1.NetType
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * What a finding is about, for the gates that need more than the time: the behaviour tags and the
 * tower cluster. The second SIM witness gate reads it.
 *
 * @property reason the finding reason (its signal key), or null when the caller does not give it.
 *   The rule-based witness query ([WitnessQuery]) needs it.
 */
data class GateSubject(val tags: List<String>, val clusterKey: String, val reason: String? = null)

/**
 * A gate that another part of the app evaluates, for example a travel gate (`arrival`,
 * `inflight_maritime`). Contribute it with a Hilt set binding. The context uses it only for a gate
 * that it does not evaluate itself (see [GateKeys.CONTEXT_GATES]).
 */
interface ExtraGate {
    val id: GateId

    /** Checks the gate for [sim] at [atElapsedNs]. It must read only memory and return at once. */
    fun evaluate(sim: SimSlot, atElapsedNs: Long): GateResult
}

/**
 * The gate checks of one SIM over its context record.
 *
 * A gate that cannot decide reports `fired = false` with [GateKeys.UNKNOWN], so an unknown context
 * never lowers a verdict.
 *
 * `two_g_normal_here` applies only to findings with a downgrade tag. The analyzer descriptors
 * choose that: they list the gate only for downgrade signals.
 *
 * [evaluate] never throws: an error in a check gives the unknown result.
 */
class ContextGates(
    private val sim: SimSlot,
    private val records: ContextRecords,
    private val witnesses: WitnessLog,
    extras: Collection<ExtraGate> = emptyList(),
    private val witnessQuery: WitnessQuery? = null,
) : GateFunctions {
    private val extras: Map<GateId, ExtraGate> = extras
        .filter { it.id !in GateKeys.CONTEXT_GATES }
        .associateBy { it.id }

    init {
        require(!sim.isDevice) { "Gates are about one SIM slot, not the device." }
    }

    override fun evaluate(gate: GateId, atElapsedNs: Long): GateResult = evaluate(gate, atElapsedNs, null)

    /** Checks every gate in [gates] for a finding about [subject]. One result per gate, in order. */
    fun evaluateAll(gates: Set<GateId>, atElapsedNs: Long, subject: GateSubject?): List<GateResult> =
        gates.map { evaluate(it, atElapsedNs, subject) }

    /**
     * Checks [gate] for a finding at [atElapsedNs] about [subject]. Without a subject, the second
     * SIM witness gate cannot decide.
     */
    fun evaluate(gate: GateId, atElapsedNs: Long, subject: GateSubject?): GateResult = try {
        check(gate, atElapsedNs, subject)
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        unknown(gate, "error")
    }

    private fun check(gate: GateId, at: Long, subject: GateSubject?): GateResult {
        val record = records.record(sim)?.value
        val functions = ContextFunctions(record, at, history = null)
        return when (gate) {
            GateId.ATTACH_WINDOW -> attachWindow(functions)
            GateId.ROAMING_FOREIGN_PLMN -> roamingForeign(record, at)
            GateId.TWO_G_NORMAL_HERE -> twoGNormalHere(record, at)
            GateId.COVERAGE_HOLE -> coverageHole(record, at)
            GateId.SECOND_SIM_WITNESS -> secondSimWitness(record, at, subject)
            GateId.HOME_NETWORK -> when (functions.homeNetwork()) {
                null -> unknown(gate, "network_unknown")
                true -> fired(gate)
                false -> notFired(gate)
            }
            GateId.NOT_RECENT_LONG_DISCONNECT ->
                when (functions.recentLongDisconnect(GateTiming.NOT_RECENT_DISCONNECT_MINUTES)) {
                    null -> unknown(gate, "no_context")
                    true -> notFired(gate, "window_min" to GateTiming.NOT_RECENT_DISCONNECT_MINUTES.toString())
                    false -> fired(gate, "window_min" to GateTiming.NOT_RECENT_DISCONNECT_MINUTES.toString())
                }
            GateId.FAMILIAR_AREA -> familiarArea(record, at)
            GateId.ARRIVAL, GateId.INFLIGHT_MARITIME -> extra(gate, at)
        }
    }

    // The phone connected again a short time ago: an attach (boot, airplane mode off, SIM, modem
    // restart), or the return from a long signal loss, for example after a flight. The return from
    // a long signal loss opens the same 2-minute window as an attach.
    private fun attachWindow(functions: ContextFunctions): GateResult {
        val attach = functions.attachInWindow()
        if (attach == null) {
            val minutes = GateTiming.ATTACH_WINDOW_NS / GateTiming.MINUTE_NS
            return if (functions.recentLongDisconnect(minutes) == true) {
                fired(GateId.ATTACH_WINDOW, "trigger" to LONG_DISCONNECT_TRIGGER, "window_min" to minutes.toString())
            } else {
                notFired(GateId.ATTACH_WINDOW)
            }
        }
        return fired(
            GateId.ATTACH_WINDOW,
            "trigger" to attach.trigger.name.lowercase(),
            "age_s" to (attach.ageNs / GateTiming.SECOND_NS).toString(),
        )
    }

    private fun roamingForeign(record: ContextRecord?, at: Long): GateResult {
        val gate = GateId.ROAMING_FOREIGN_PLMN
        val home = record?.homePlmn ?: return unknown(gate, "home_unknown")
        val serving = record.servingPlmn.freshOrNull(at) ?: return unknown(gate, "serving_unknown")
        val roaming = record.roaming.freshOrNull(at) ?: return unknown(gate, "roaming_unknown")
        // The home network never goes into the evidence: it stays in memory only.
        val evidence = arrayOf("roaming" to roaming.toString(), "serving_mcc" to serving.mcc)
        return if (serving != home && roaming) fired(gate, *evidence) else notFired(gate, *evidence)
    }

    private fun twoGNormalHere(record: ContextRecord?, at: Long): GateResult {
        val gate = GateId.TWO_G_NORMAL_HERE
        val presence = record?.twoGPresence.freshOrNull(at) ?: return unknown(gate, "presence_unknown")
        val evidence = "presence" to presence.id
        // A network that is not learned never fires the gate.
        return if (presence == TwoGPresence.TWO_G_NORMAL_HERE) fired(gate, evidence) else notFired(gate, evidence)
    }

    private fun familiarArea(record: ContextRecord?, at: Long): GateResult {
        val gate = GateId.FAMILIAR_AREA
        val familiarity = record?.familiarity.freshOrNull(at) ?: return unknown(gate, "familiarity_unknown")
        val evidence = "days_seen" to familiarity.cellDaysSeen.toString()
        return if (familiarity.familiarArea) fired(gate, evidence) else notFired(gate, evidence)
    }

    private fun coverageHole(record: ContextRecord?, at: Long): GateResult {
        val gate = GateId.COVERAGE_HOLE
        val own = record ?: return unknown(gate, "no_context")
        val others = records.slots.filter { it != sim }.mapNotNull { records.record(it)?.value }
        if (others.isEmpty()) return notFired(gate, "reason" to "one_sim")
        val ownLoss = own.lastHighNetTypeLossNs
            ?.takeIf { (at - it) in -GateTiming.CLOCK_SKEW_NS..GateTiming.COVERAGE_LOSS_MAX_AGE_NS }
            ?: return notFired(gate, "reason" to "no_loss")
        val ownMean = meanRsrpBefore(own, ownLoss) ?: return unknown(gate, "no_signal_history")
        if (ownMean >= GateTiming.COVERAGE_RSRP_DBM) {
            return notFired(gate, "reason" to "signal_good", "rsrp_mean_dbm" to ownMean.roundToInt().toString())
        }
        var undecided = false
        for (other in others) {
            val otherLoss = other.lastHighNetTypeLossNs ?: continue
            val gap = abs(otherLoss - ownLoss)
            if (gap > GateTiming.COVERAGE_LOSS_PAIR_NS) continue
            val otherMean = meanRsrpBefore(other, otherLoss)
            if (otherMean == null) {
                undecided = true
                continue
            }
            if (otherMean < GateTiming.COVERAGE_RSRP_DBM) {
                return fired(
                    gate,
                    "loss_gap_s" to (gap / GateTiming.SECOND_NS).toString(),
                    "rsrp_mean_dbm" to ownMean.roundToInt().toString(),
                    "other_rsrp_mean_dbm" to otherMean.roundToInt().toString(),
                )
            }
        }
        return if (undecided) unknown(gate, "no_signal_history") else notFired(gate, "reason" to "other_sim")
    }

    /**
     * The mean 4G or 5G signal of [record] in the [GateTiming.COVERAGE_HISTORY_NS] before [lossNs],
     * or null when it has fewer than [GateTiming.COVERAGE_MIN_SAMPLES] samples.
     */
    private fun meanRsrpBefore(record: ContextRecord, lossNs: Long): Double? {
        val from = lossNs - GateTiming.COVERAGE_HISTORY_NS
        val samples = record.signalHistory
            .filter { it.atNs in from..lossNs && it.netType in HIGH_NET_TYPES }
            .map { it.rsrpDbm }
        if (samples.size < GateTiming.COVERAGE_MIN_SAMPLES) return null
        return samples.average()
    }

    private fun secondSimWitness(record: ContextRecord?, at: Long, subject: GateSubject?): GateResult {
        val gate = GateId.SECOND_SIM_WITNESS
        if (subject == null) return unknown(gate, "no_subject")
        ruleWitness(record, at, subject)?.let { return it }
        val ownPlmn = record?.servingPlmn.freshOrNull(at)
        val answer = witnesses.witness(sim, ownPlmn, subject.tags, subject.clusterKey, at)
        if (!answer.known) return unknown(gate, "network_unknown")
        val witness = answer.witness ?: return notFired(gate)
        return fired(
            gate,
            "witness_sim" to witness.sim.index.toString(),
            "tag" to witness.tag,
            "delta_s" to (abs(witness.atNs - at) / GateTiming.SECOND_NS).toString(),
        )
    }

    /**
     * The answer of the rule-based witness query for [subject], or null when there is no query, the
     * subject has no reason, or the query has no rule for it. Then the witness log decides.
     */
    private fun ruleWitness(record: ContextRecord?, at: Long, subject: GateSubject): GateResult? {
        val query = witnessQuery ?: return null
        val reason = subject.reason?.takeIf { it.isNotBlank() } ?: return null
        val otherSim = records.slots.firstOrNull { it != sim && !it.isDevice }
        val other = otherSim?.let { records.record(it)?.value }
        val result = query.query(sim, reason, at, record, other) ?: return null
        return if (result.id == GateId.SECOND_SIM_WITNESS) result else unknown(GateId.SECOND_SIM_WITNESS, "error")
    }

    private fun extra(gate: GateId, at: Long): GateResult {
        val source = extras[gate] ?: return unknown(gate, "not_available")
        val result = source.evaluate(sim, at)
        return if (result.id == gate) result else unknown(gate, "error")
    }

    private fun fired(gate: GateId, vararg evidence: Pair<String, String>): GateResult =
        GateResult(gate, fired = true, explanationKey = GateKeys.fired(gate), evidence = mapOf(*evidence))

    private fun notFired(gate: GateId, vararg evidence: Pair<String, String>): GateResult =
        GateResult(gate, fired = false, explanationKey = GateKeys.notFired(gate), evidence = mapOf(*evidence))

    private fun unknown(gate: GateId, reason: String): GateResult =
        GateResult(gate, fired = false, explanationKey = GateKeys.UNKNOWN, evidence = mapOf("reason" to reason))

    companion object {
        private val HIGH_NET_TYPES = setOf(NetType.NET_TYPE_LTE, NetType.NET_TYPE_NR_NSA, NetType.NET_TYPE_NR_SA)

        /** The attach window trigger of a return from a long signal loss. */
        const val LONG_DISCONNECT_TRIGGER: String = "long_disconnect"
    }
}

/**
 * The gate checks of every SIM. [gates] gives the same object for a SIM on every call.
 *
 * @param extras the gates that other parts of the app evaluate, for example the travel gates.
 * @param witnessQuery the rule-based second SIM witness query, or null when the app has none.
 */
class ContextGateProvider(
    private val records: ContextRecords,
    private val witnesses: WitnessLog,
    private val extras: Collection<ExtraGate> = emptyList(),
    private val witnessQuery: WitnessQuery? = null,
) {
    private val bySim = HashMap<SimSlot, ContextGates>()

    /** The SIM slots that have gate checks. */
    val slots: List<SimSlot> get() = records.slots

    /**
     * Emits each time the context record of a SIM changes (and once for each SIM when collection
     * starts). The gates read the records, so a gate answer can change only after an emission.
     */
    fun changes(): Flow<Unit> =
        records.slots.mapNotNull { records.record(it) }.map { flow -> flow.map { } }.merge()

    /**
     * The gate checks of [sim].
     *
     * @throws IllegalArgumentException if [sim] is the device slot.
     */
    fun gates(sim: SimSlot): ContextGates {
        require(!sim.isDevice) { "Gates are about one SIM slot, not the device." }
        return synchronized(bySim) {
            bySim.getOrPut(sim) { ContextGates(sim, records, witnesses, extras, witnessQuery) }
        }
    }
}
