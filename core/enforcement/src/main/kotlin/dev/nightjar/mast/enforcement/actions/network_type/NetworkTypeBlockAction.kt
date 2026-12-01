package dev.nightjar.mast.enforcement.actions.network_type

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
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeController
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeFeature
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeMechanism

/**
 * An action that blocks a group of network types on one SIM, for example "block 2G" or
 * "block 3G", through the network-type controller. The controller is the only writer of the
 * allowed network types mask (user reason) through the root binder. It records the mask before the
 * first change and puts it back when the last block of the slot is removed.
 *
 * Values, in the canonical form of the controller: the blocked bits as 16 hex digits. [onValue] is
 * all bits of the group, [offValue] is no bit.
 *
 * Rules:
 * - Every change and every revert runs at once. None waits for a call.
 * - The controller never writes a mask that allows no type, that is GSM only, or that removes
 *   LTE and NR.
 * - The action causes signalling (the modem registers again), so the runtime applies the
 *   signalling cap.
 *
 * @param capability The control capability that the action needs, for the capability registry.
 */
class NetworkTypeBlockAction(
    private val mechanism: NetworkTypeMechanism,
    capability: CapabilityId,
) : ActionPlugin {
    private val feature: NetworkTypeFeature = mechanism.feature

    override val meta: PluginMeta = PluginMeta(
        id = feature.featureId,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(capability),
        provides = emptySet(),
    )

    override val featureId: String = feature.featureId
    override val signallingCost: Boolean = true

    /** The value that blocks every type of the group. */
    val onValue: String = mechanism.desiredValue(feature.allowedBits)

    /** The value that blocks nothing. */
    val offValue: String = mechanism.offValue

    /** The canonical value of a feature value: `on` is [onValue], `off` is [offValue], else null. */
    fun encode(featureValue: String): String? = encode(feature, featureValue)

    override suspend fun changeKind(desired: DesiredState): ChangeKind = mechanism.changeKind()

    override suspend fun observe(target: Target): ActualState = mechanism.observe(target)

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.target.featureId != featureId || !isValue(desired.value)) return PlanOutcome.Unknown
        return mechanism.plan(desired, actual)
    }

    override suspend fun preflight(plan: Plan): PreflightResult = mechanism.preflight(plan)

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        return mechanism.apply(plan, txn)
    }

    override suspend fun verify(plan: Plan): VerifyResult = mechanism.verify(plan)

    override suspend fun revert(record: JournalRecord): RevertResult {
        // The revert of a block allows types again and never waits. Only the revert of a removal
        // blocks a type again, which is a change.
        return mechanism.revert(record)
    }

    /** True when [value] is a set of bits that this action may block. */
    private fun isValue(value: String): Boolean {
        val bits = NetworkTypeBits.fromHex(value) ?: return false
        return bits and feature.allowedBits.inv() == 0L
    }

    companion object {
        /** The feature value that turns the block on. */
        const val ON: String = "on"

        /** The feature value that turns the block off. */
        const val OFF: String = "off"

        private val OFF_BITS_TEXT: String = NetworkTypeBits.toHex(0L)

        /** The mechanism name of the controller in the journal. */
        const val MECHANISM: String = NetworkTypeController.MECHANISM

        /**
         * The canonical value of a feature value for [feature]: `on` blocks all its bits, `off`
         * blocks none. Any other value is not encoded, and the caller must not plan it.
         */
        fun encode(feature: NetworkTypeFeature, featureValue: String): String? = when (featureValue) {
            ON -> NetworkTypeBits.toHex(feature.allowedBits)
            OFF -> OFF_BITS_TEXT
            else -> null
        }
    }
}
