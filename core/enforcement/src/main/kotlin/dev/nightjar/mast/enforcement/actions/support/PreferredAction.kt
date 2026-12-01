package dev.nightjar.mast.enforcement.actions.support

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.ChangeKind
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.TxnId

/**
 * One feature with two implementations: [preferred] (for example an OEM service) while
 * [preferredWorks] says it works on this phone, else [fallback] (for example a generic HAL path).
 * The runtime sees one action, so the two never both write the feature.
 *
 * - Observe and plan use the implementation that works now.
 * - Preflight, apply and verify follow the mechanism of the plan; revert follows the mechanism of
 *   the journal record, so a change always goes back the way it was made.
 * - Both implementations must use the same feature ID and the same canonical values, and
 *   different mechanism names ([preferredMechanism] is the one of [preferred]).
 */
class PreferredAction(
    private val preferred: ActionPlugin,
    private val preferredMechanism: String,
    private val preferredWorks: suspend () -> Boolean,
    private val fallback: ActionPlugin,
) : ActionPlugin {
    init {
        require(preferred.featureId == fallback.featureId) { "Both implementations must serve one feature." }
    }

    override val featureId: String = preferred.featureId
    override val meta: PluginMeta = preferred.meta
    override val signallingCost: Boolean = preferred.signallingCost || fallback.signallingCost

    private suspend fun current(): ActionPlugin = if (preferredWorks()) preferred else fallback

    private fun byMechanism(mechanism: String): ActionPlugin =
        if (mechanism == preferredMechanism) preferred else fallback

    override suspend fun changeKind(desired: DesiredState): ChangeKind = current().changeKind(desired)

    override suspend fun observe(target: Target): ActualState = current().observe(target)

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome = current().plan(desired, actual)

    override suspend fun preflight(plan: Plan): PreflightResult = byMechanism(plan.mechanism).preflight(plan)

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = byMechanism(plan.mechanism).apply(plan, txn)

    override suspend fun verify(plan: Plan): VerifyResult = byMechanism(plan.mechanism).verify(plan)

    override suspend fun revert(record: JournalRecord): RevertResult = byMechanism(record.mechanism).revert(record)
}
