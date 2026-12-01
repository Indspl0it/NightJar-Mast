package dev.nightjar.mast.core.api.action

import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.dal.api.plugin.Plugin
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId

/**
 * One protective action, for example "block 2G" or "block null ciphering".
 *
 * The enforcement engine calls the steps in this order: [observe], [plan], [preflight], [apply],
 * [verify]. Every change has a journal transaction, so [apply] takes a [TxnId]. A one-tap revert
 * calls [revert] with the journal record of the change.
 *
 * All values that [observe] returns and [plan] uses are in the one canonical form of the
 * mechanism (see [CanonicalValue]). Radio-level values are lower-case hexadecimal bytes, the same
 * form as the read-back and the journal.
 *
 * A module contributes an action through a Hilt `@IntoSet` binding of this interface.
 *
 * @since apiLevel 1
 */
public interface ActionPlugin : Plugin {
    /**
     * The ID of the feature that this action serves, for example `block_2g`.
     *
     * @since apiLevel 1
     */
    public val featureId: String

    /**
     * True when the change causes network signalling. The engine then applies the rate limit.
     *
     * @since apiLevel 1
     */
    public val signallingCost: Boolean

    /**
     * Declares how this action applies the change to [desired], without planning it. The engine uses
     * it for a change whose current value cannot be read, where [plan] cannot run. The answer must
     * equal the mechanism and the risk flag that [plan] puts in a [PlanOutcome.Change] for the same
     * [desired] value. An action that has more than one mechanism answers for the one that [plan]
     * would use now.
     *
     * @since apiLevel 1
     */
    public suspend fun changeKind(desired: DesiredState): ChangeKind

    /**
     * Reads the current value of [target] in the canonical form of the mechanism. Returns
     * [ActualState.unknown] when the value cannot be read.
     *
     * @since apiLevel 1
     */
    public suspend fun observe(target: Target): ActualState

    /**
     * Makes the plan for the change from [actual] to [desired].
     *
     * @return [PlanOutcome.NoChange] when the setting already has the desired value,
     *   [PlanOutcome.Unknown] when [actual] is not known, otherwise [PlanOutcome.Change].
     *   [PlanOutcome.of] gives this result for the common case.
     * @since apiLevel 1
     */
    public suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome

    /**
     * Checks that [plan] can start. The checks are backup present, target on the
     * allow-list, change supported and rate limit not reached.
     *
     * @since apiLevel 1
     */
    public suspend fun preflight(plan: Plan): PreflightResult

    /**
     * Applies [plan] in the journal transaction [txn].
     *
     * The action passes [Plan.previousValue] (or [Plan.previousAbsent]) to the guarded writer as
     * the expected previous value. The write runs in a non-cancellable context with a bounded
     * timeout ([guardedApply]). [ApplyResult.Failed] means nothing was written.
     * [ApplyResult.Uncertain] (timeout, error or cancellation after the request was sent) means
     * the engine reads the setting and settles the change from the value it finds. It does not
     * revert the change.
     *
     * @since apiLevel 1
     */
    public suspend fun apply(plan: Plan, txn: TxnId): ApplyResult

    /**
     * Reads the target of [plan] back and compares it with the new value.
     *
     * @since apiLevel 1
     */
    public suspend fun verify(plan: Plan): VerifyResult

    /**
     * Writes back the previous value of the change that [record] describes.
     *
     * The current value must still be the new value of [record]. Otherwise the result is
     * [RevertResult.Refused] with [RefuseReason.PREV_MISMATCH] and nothing changes
     * ([RevertResult.precheck]). The write follows the same timeout, non-cancellable and
     * uncertain rules as [apply] ([guardedRevert]).
     *
     * @since apiLevel 1
     */
    public suspend fun revert(record: JournalRecord): RevertResult
}
