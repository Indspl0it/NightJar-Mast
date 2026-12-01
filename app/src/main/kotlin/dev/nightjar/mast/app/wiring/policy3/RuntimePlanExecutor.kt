package dev.nightjar.mast.app.wiring.policy3

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.RefusalCause as RuntimeCause
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import dev.nightjar.mast.policy.reconcile.diff.ExecutionResult
import dev.nightjar.mast.policy.reconcile.diff.PlanExecutor
import dev.nightjar.mast.policy.reconcile.diff.RefusalCause

/**
 * [PlanExecutor] over the enforcement runtime: every plan of the reconciler runs as one journalled
 * transaction with all the runtime's checks. Nothing in the reconciler writes to the device itself.
 *
 * A transaction that stays open (`Unresolved`) is reported as failed, so the reconciler reports it
 * and does not count it as done.
 */
class RuntimePlanExecutor(
    private val execute: suspend (EnforcementRequest) -> TransactionOutcome,
) : PlanExecutor {
    override suspend fun execute(action: ActionPlugin, desired: DesiredState, trigger: String): ExecutionResult =
        resultOf(execute(EnforcementRequest(action, desired, trigger)))

    override suspend fun executeToStock(action: ActionPlugin, desired: DesiredState, trigger: String): ExecutionResult =
        resultOf(execute(EnforcementRequest(action, desired, trigger, toStock = true)))

    companion object {
        /** The typed cause of the reconciler for the cause of the runtime. The match is by case, so a new cause breaks the build here. */
        fun causeOf(cause: RuntimeCause): RefusalCause = when (cause) {
            RuntimeCause.HOOK_NOT_LINKED -> RefusalCause.HOOK_NOT_LINKED
            RuntimeCause.LOOP_GUARD -> RefusalCause.LOOP_GUARD
            RuntimeCause.CAPABILITY_MISSING -> RefusalCause.CAPABILITY_MISSING
            RuntimeCause.NOT_PERMITTED -> RefusalCause.NOT_PERMITTED
            RuntimeCause.UNSUPPORTED -> RefusalCause.UNSUPPORTED
            RuntimeCause.VALUE_MOVED -> RefusalCause.VALUE_MOVED
            RuntimeCause.APPLY_FAILED -> RefusalCause.APPLY_FAILED
            RuntimeCause.CHECK_ERROR -> RefusalCause.CHECK_ERROR
            RuntimeCause.NOT_READY -> RefusalCause.NOT_READY
        }

        /** The reconciler result of one runtime outcome. */
        fun resultOf(outcome: TransactionOutcome): ExecutionResult = when (outcome) {
            TransactionOutcome.NoChange -> ExecutionResult.NoChange
            is TransactionOutcome.NotStarted -> ExecutionResult.NotStarted(outcome.reason)
            is TransactionOutcome.Aborted -> ExecutionResult.Aborted(outcome.reason, causeOf(outcome.cause))
            is TransactionOutcome.Committed ->
                if (outcome.oldValueNotSaved) ExecutionResult.CommittedOldValueNotSaved else ExecutionResult.Committed
            is TransactionOutcome.Failed -> ExecutionResult.Failed(outcome.reason)
            is TransactionOutcome.Unresolved -> ExecutionResult.Failed(outcome.reason)
        }
    }
}
