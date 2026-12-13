package dev.nightjar.mast.enforcement.runtime

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.dal.api.plugin.TxnId

/**
 * One check that must pass before an enforcement change is applied, for example "a backup is
 * present" or "the target is on the allow-list".
 *
 * A module adds a check through a Hilt `@IntoSet` binding of this interface. The runtime runs every
 * bound check for every transaction, after the journal record is persisted and before the action
 * applies anything. The runtime never needs an edit to add a check.
 *
 * A check must not change any device state. It must return soon: the runtime stops it after
 * [RuntimeConfig.readTimeout] and counts that as a refusal. An exception is a refusal too.
 */
interface PreflightCheck {
    /** A short stable name in lower case, for example `backup_present`. It goes into the abort reason. */
    val name: String

    /** Returns [PreflightResult.Ready] when the change can start, otherwise the reason why not. */
    suspend fun check(context: PreflightContext): PreflightResult

    /**
     * True while a part that every change needs is down now, such as the bridge link. An apply that fails or is
     * refused in that time did not reach the phone because of that part: the runtime gives the cause "not
     * ready", so the change runs again on the next pass and is never held as a failed write. It only reads a
     * state that is in memory: it never waits.
     */
    val systemDown: Boolean get() = false
}

/**
 * What a [PreflightCheck] knows about the change.
 *
 * @property action the facts of the action. A check never gets the action itself, so it cannot
 *   apply anything.
 * @property plan the change: target, previous value, new value and mechanism.
 * @property txn the journal transaction of the change.
 * @property trigger why the change runs, for example `policy` or `user`.
 */
data class PreflightContext(
    val action: ActionFacts,
    val plan: Plan,
    val txn: TxnId,
    val trigger: String,
)

/**
 * The facts of an action that the checks and the journal use.
 *
 * @property actionId the plug-in ID of the action.
 * @property featureId the feature that the action serves.
 * @property signallingCost true when the change causes network signalling.
 */
data class ActionFacts(
    val actionId: String,
    val featureId: String,
    val signallingCost: Boolean,
) {
    companion object {
        /** The facts of [action]. */
        fun of(action: ActionPlugin): ActionFacts = ActionFacts(
            actionId = action.meta.id,
            featureId = action.featureId,
            signallingCost = action.signallingCost,
        )
    }
}
