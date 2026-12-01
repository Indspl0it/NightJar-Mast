package dev.nightjar.mast.context.gates

import dev.nightjar.mast.context.state.ContextRecord
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * The rule-based second SIM witness query. The app binds it to the witness rules of the detection
 * module. The second SIM witness gate asks it first, for a finding whose subject gives its reason.
 *
 * It must read only memory and return at once. Its result must keep the gate rule: unknown never
 * fires, so an unknown witness never lowers a verdict.
 */
fun interface WitnessQuery {
    /**
     * The gate result for a finding of [sim] with the reason [reason] at [atElapsedNs], or null when
     * the query has no rule for that reason (then the witness log decides).
     *
     * @param own the context record of [sim], or null when there is none.
     * @param other the context record of the other SIM, or null on a phone with one SIM.
     */
    fun query(sim: SimSlot, reason: String, atElapsedNs: Long, own: ContextRecord?, other: ContextRecord?): GateResult?
}
