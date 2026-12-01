package dev.nightjar.mast.enforcement.actions.network_hint_policy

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
import dev.nightjar.mast.enforcement.actions.network_type.NetworkTypeBlockAction
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeFeature
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeMechanism
import dev.nightjar.mast.enforcement.runtime.DesiredValueResolver

/**
 * The network hint policy: on each SIM, it blocks the network types that the network the SIM is
 * registered on says it no longer runs ([NetworkHints]). Only 2G and 3G can be blocked. The block
 * is a contribution to the network-type controller, so it combines with block 2G and block 3G.
 *
 * Feature values: `on` follows the hints, `off` blocks nothing. The policy value is [FOLLOW] (`01`)
 * or [OFF] (`00`). [plan] turns [FOLLOW] into the bits of the hint of the current network, so a new
 * hint or another network gives a new plan at the next run. The journal and [observe] use the
 * controller value (the blocked bits as 16 hex digits), so a revert goes through the controller.
 * Without a hint the action blocks nothing.
 *
 * Every change runs at once. None waits for a call.
 */
class NetworkHintPolicyAction(
    private val mechanism: NetworkTypeMechanism,
    private val hints: NetworkHints,
) : ActionPlugin, DesiredValueResolver {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(ALLOWED_TYPES),
        provides = emptySet(),
    )

    override val featureId: String = ID
    override val signallingCost: Boolean = true

    override suspend fun changeKind(desired: DesiredState): ChangeKind = mechanism.changeKind()

    override suspend fun observe(target: Target): ActualState = mechanism.observe(target)

    /**
     * Turns [FOLLOW] into the blocked bits of the hint of the current network and [OFF] into no
     * bits, as the controller value. A controller value that this action may set stays as it is.
     */
    override suspend fun resolve(desired: DesiredState): DesiredState? {
        if (desired.target.featureId != featureId || desired.target.sim.isDevice) return null
        val bits = when (desired.value) {
            FOLLOW -> {
                hints.load()
                hints.wantedBits(desired.target.sim.index) and FEATURE.allowedBits
            }
            OFF -> 0L
            else -> NetworkTypeBits.fromHex(desired.value)?.takeIf { it >= 0L && it and FEATURE.allowedBits.inv() == 0L }
                ?: return null
        }
        return desired.copy(value = mechanism.desiredValue(bits))
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        val resolved = resolve(desired) ?: return PlanOutcome.Unknown
        return mechanism.plan(resolved, actual)
    }

    override suspend fun preflight(plan: Plan): PreflightResult = mechanism.preflight(plan)

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        return mechanism.apply(plan, txn)
    }

    override suspend fun verify(plan: Plan): VerifyResult = mechanism.verify(plan)

    override suspend fun revert(record: JournalRecord): RevertResult {
        return mechanism.revert(record)
    }

    companion object {
        /** The feature and action ID. */
        const val ID: String = "network_hint_policy"

        /** The policy value that follows the hints. */
        const val FOLLOW: String = "01"

        /** The policy value that blocks nothing. */
        const val OFF: String = "00"

        /** The control capability of the allowed network types. */
        val ALLOWED_TYPES: CapabilityId = CapabilityId("ctl.net_type.allowed_types")

        /** The controller feature: it may block 2G and 3G. */
        val FEATURE: NetworkTypeFeature = NetworkTypeFeature(ID, NetworkTypeBits.TWO_G or NetworkTypeBits.THREE_G)

        /** `on` is [FOLLOW], `off` is [OFF], any other value is not encoded. */
        fun encode(featureValue: String): String? = when (featureValue) {
            "on" -> FOLLOW
            "off" -> OFF
            else -> null
        }
    }
}
