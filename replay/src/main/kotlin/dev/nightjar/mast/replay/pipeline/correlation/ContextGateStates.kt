package dev.nightjar.mast.replay.pipeline.correlation

import dev.nightjar.mast.context.gates.ContextGateProvider
import dev.nightjar.mast.context.gates.GateKeys
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.correlation.group.ElapsedClock
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * The gate states for the correlator, read from the gate checks of the context module.
 *
 * Only gates whose answer can change after the finding take part: what the phone learned about
 * 2G here, a coverage hole seen on both SIMs, a witness on the other SIM and a familiar area.
 * Gates that describe the moment of the finding (attach window, emergency session, arrival, a
 * recent long disconnection, roaming, home network, not in an emergency) keep the result that was
 * recorded on the finding: their state now says nothing about that moment. So a null cipher in an
 * emergency call never becomes an alert when the call ends.
 *
 * A later state can only fire a gate, never un-fire one: a gate is reported (as fired) only when
 * every slot says that it fires now. A gate that does not fire now, an unknown answer or slots that
 * disagree leave the gate out, so the result recorded at the finding time stays in force. So a
 * coverage hole that lowered a finding at 10:00 does not "stop firing" at 10:30 because the loss is
 * old now, and an old 2G finding never rises because the phone moved to a place where 2G is not
 * learned. The verdict of an open incident never falls, so a later fired state only holds back a
 * rise from new findings, which are close to now.
 *
 * The second SIM witness needs the finding subject, which a state has not, so it is not here: the
 * finding records it when it is made.
 */
class ContextGateStates(
    private val provider: ContextGateProvider,
    private val elapsed: ElapsedClock,
    private val gates: Set<GateId> = LATER_KNOWLEDGE_GATES,
) : GateStateSource {

    /**
     * Emits when the gate states of the slots change. The context records are the event source: a
     * record change makes a new read, and only a different result is passed on.
     */
    override fun changes(): Flow<Unit> {
        val all = provider.slots.toSet()
        return provider.changes().map { states(all) }.distinctUntilChanged().map { }
    }

    override fun states(sims: Set<SimSlot>): Map<GateId, Boolean> {
        val slots = sims.filterNot { it.isDevice }
        if (slots.isEmpty()) return emptyMap()
        val at = elapsed.elapsedNanos()
        val out = LinkedHashMap<GateId, Boolean>()
        for (gate in gates) {
            val results = slots.map { provider.gates(it).evaluate(gate, at) }
            if (results.any(::isUnknown)) continue
            if (results.all { it.fired }) out[gate] = true
        }
        return out
    }

    private fun isUnknown(result: GateResult): Boolean = result.explanationKey == GateKeys.UNKNOWN

    companion object {
        /** The gates whose answer can change after the finding. */
        val LATER_KNOWLEDGE_GATES: Set<GateId> = setOf(
            GateId.TWO_G_NORMAL_HERE,
            GateId.COVERAGE_HOLE,
            GateId.FAMILIAR_AREA,
        )
    }
}
