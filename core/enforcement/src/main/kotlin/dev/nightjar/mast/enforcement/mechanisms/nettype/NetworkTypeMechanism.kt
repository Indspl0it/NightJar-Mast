package dev.nightjar.mast.enforcement.mechanisms.nettype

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
import dev.nightjar.mast.dal.api.plugin.TxnId

/**
 * The steps of an action whose mechanism is a contribution to the network-type controller. An
 * action plug-in delegates its `observe`, `plan`, `preflight`, `apply`, `verify` and `revert` to
 * one instance of this class, so the action never writes the mask by itself.
 *
 * The value of the action is the set of bits that it blocks, as 16 hex digits
 * ([NetworkTypeBits.toHex]). `0000000000000000` means "blocks nothing", so turning the action
 * off is a change to that value or the revert of its journal record. [desiredValue] gives the value
 * for "on".
 *
 * Every change is risky: it can cut service where only the blocked types exist.
 */
class NetworkTypeMechanism(
    private val controller: NetworkTypeController,
    val feature: NetworkTypeFeature,
) {
    /** The value that blocks [bits]. [bits] must be inside the allowed bits of the feature. */
    fun desiredValue(bits: Long): String {
        require(bits >= 0L && bits and feature.allowedBits.inv() == 0L) {
            "The bits are outside the bits that ${feature.featureId} may block."
        }
        return NetworkTypeBits.toHex(bits)
    }

    /** The value that blocks nothing. */
    val offValue: String get() = NetworkTypeBits.toHex(0L)

    suspend fun observe(target: Target): ActualState = controller.observe(feature, target)

    /**
     * Makes the plan from [actual] to [desired]. The desired value must be a valid value of this
     * feature; any other value throws [IllegalArgumentException], and the runtime then starts
     * nothing.
     */
    fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        require(desired.target.featureId == feature.featureId) { "The desired state is for another feature." }
        val bits = NetworkTypeBits.fromHex(desired.value)
        require(bits != null && bits and feature.allowedBits.inv() == 0L) {
            "The desired value is not a valid set of bits for ${feature.featureId}."
        }
        return PlanOutcome.of(desired, actual, NetworkTypeController.MECHANISM, risky = true)
    }

    /** What [plan] declares for every change: the mask mechanism, and risky. */
    fun changeKind(): ChangeKind = ChangeKind(NetworkTypeController.MECHANISM, risky = true)

    suspend fun preflight(plan: Plan): PreflightResult = controller.preflight(feature, plan)

    suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = controller.apply(feature, plan, txn)

    suspend fun verify(plan: Plan): VerifyResult = controller.verify(feature, plan)

    suspend fun revert(record: JournalRecord): RevertResult = controller.revert(feature, record)
}
