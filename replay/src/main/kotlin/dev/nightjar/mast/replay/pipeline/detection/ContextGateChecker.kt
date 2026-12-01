package dev.nightjar.mast.replay.pipeline.detection

import dev.nightjar.mast.context.gates.ContextGateProvider
import dev.nightjar.mast.context.gates.GateSubject
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.runtime.exec.FindingSubject
import dev.nightjar.mast.detection.runtime.exec.GateChecker

/**
 * The gate checker of the detector scheduler: the gate checks of the context module, at the time of
 * the finding and for its tags and tower cluster. The correlator reads the same provider, so both
 * see the same second SIM witness log.
 *
 * - A gate that cannot decide gives `fired = false` with the unknown key, so an unknown context
 *   never lowers a verdict.
 * - A device-wide finding has no SIM context: no gate is checked, so the finding claims no check.
 * - Without the finding subject (the short form) no gate is checked: every gate needs the time.
 * - The finding reason goes to the gate subject, so the rule-based second SIM witness can decide.
 */
class ContextGateChecker(private val provider: ContextGateProvider) : GateChecker {

    override fun check(gates: List<GateId>, sim: SimSlot, context: GuardContext): List<GateResult> = emptyList()

    override fun check(
        gates: List<GateId>,
        sim: SimSlot,
        context: GuardContext,
        subject: FindingSubject,
    ): List<GateResult> {
        if (sim.isDevice || gates.isEmpty()) return emptyList()
        val about = GateSubject(subject.tags, subject.clusterKey, subject.reason.takeIf { it.isNotBlank() })
        return provider.gates(sim).evaluateAll(gates.toCollection(LinkedHashSet()), subject.atElapsedNs, about)
    }
}
