package dev.nightjar.mast.context.gates

import dev.nightjar.mast.core.api.model.detection.GateId

/**
 * The explanation keys of the gate results. Each key is the name of a string resource in
 * `strings_gates.xml`: the "Could it be harmless?" line of the gate.
 */
object GateKeys {
    /** The context needed for the gate is not known, so the gate does not lower the warning. */
    const val UNKNOWN: String = "gate_context_unknown"

    /** The key of a gate that held, for example `gate_attach_window`. */
    fun fired(gate: GateId): String = "gate_${gate.id}"

    /** The key of a gate that did not hold, for example `gate_attach_window_not`. */
    fun notFired(gate: GateId): String = "gate_${gate.id}_not"

    /** The gates that the context evaluates itself. The travel gates come from [ExtraGate]s. */
    val CONTEXT_GATES: Set<GateId> = setOf(
        GateId.ATTACH_WINDOW,
        GateId.ROAMING_FOREIGN_PLMN,
        GateId.TWO_G_NORMAL_HERE,
        GateId.COVERAGE_HOLE,
        GateId.SECOND_SIM_WITNESS,
        GateId.HOME_NETWORK,
        GateId.NOT_RECENT_LONG_DISCONNECT,
        GateId.FAMILIAR_AREA,
    )
}
