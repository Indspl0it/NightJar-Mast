package dev.nightjar.mast.ui.protect.lockdown

import dev.nightjar.mast.core.api.model.policy.LockdownReport

/**
 * The changes of a Lockdown that reached the radio on one SIM, or on the whole phone.
 *
 * @property simIndex The SIM slot index, or null for the whole phone ("All SIMs").
 * @property featureIds The applied feature IDs, without repeats, in report order.
 */
data class AppliedGroup(val simIndex: Int?, val featureIds: List<String>)

/**
 * The items of a Lockdown change that the radio does not have yet, for the Lockdown sheet, and the items
 * that it has.
 *
 * @property failed Feature IDs that did not reach the radio, without repeats, in report order.
 * @property pending Feature IDs with no result yet, or that wait for a call to end.
 * @property applied The applied changes by SIM, in SIM order, the whole phone last. A group with no
 *   change is left out.
 */
data class LockdownIssues(
    val failed: List<String> = emptyList(),
    val pending: List<String> = emptyList(),
    val applied: List<AppliedGroup> = emptyList(),
) {
    /** True when every item is applied: nothing to list. */
    val none: Boolean get() = failed.isEmpty() && pending.isEmpty()

    /** The number of applied changes over all groups. */
    val appliedCount: Int get() = applied.sumOf { it.featureIds.size }
}

/** The failed and pending items of every SIM in [this]. An item that failed on any SIM is only failed. */
fun List<LockdownReport>.issues(): LockdownIssues {
    val failed = flatMap { it.failed }.distinct()
    val pending = flatMap { it.pending }.distinct().filterNot { it in failed }
    val applied = groupBy { report -> report.sim.index.takeUnless { report.sim.isDevice } }
        .map { (sim, reports) -> AppliedGroup(sim, reports.flatMap { it.applied }.distinct()) }
        .filter { it.featureIds.isNotEmpty() }
        .sortedBy { it.simIndex ?: Int.MAX_VALUE }
    return LockdownIssues(failed, pending, applied)
}
