package dev.nightjar.mast.enforcement.actions.forwarding_revert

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
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The unconditional call forwarding of one SIM: read from the call forwarding indicator of the
 * framework, erased with the MMI code `##21#` through the phone service as root.
 */
interface ForwardingPort {
    /** True when the indicator shows unconditional forwarding on SIM [slot], null when not known. */
    suspend fun isForwarding(slot: Int): Boolean?

    /** Erases the unconditional forwarding of SIM [slot]. */
    suspend fun erase(slot: Int): ControlResult

    /**
     * The call forwarding indicator of SIM [slot]: its value at once when the collection starts,
     * then each change. Cold: the collection registers the framework callback and its end removes
     * it. The flow ends at once when the indicator cannot be read.
     */
    fun indicatorChanges(slot: Int): Flow<Boolean>
}

/**
 * Forwarding revert: erases the unconditional call forwarding of a SIM, so calls ring on the phone
 * again. Conditional forwarding (busy, no reply, not reachable, often to voicemail) stays.
 *
 * Values, in the canonical form of this action (hexadecimal bytes): [FORWARDING] (`01`) while the
 * indicator shows unconditional forwarding, [NOT_FORWARDING] (`00`) otherwise. Only `on` is
 * encoded (to [NOT_FORWARDING]); the `suggest` presets change nothing.
 *
 * The indicator follows the network answer, so the action waits for it after the erase: it
 * collects [ForwardingPort.indicatorChanges] until the indicator shows no forwarding, with no
 * repeated reads. A revert cannot forward calls again: the forwarding number is not known.
 *
 * @param settleMs The longest wait for the indicator after an erase.
 */
class ForwardingRevertAction(
    private val port: ForwardingPort?,
    private val settleMs: Long = SETTLE_MS,
) : ActionPlugin {
    override val featureId: String = ID

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(FORWARDING_SET, FORWARDING_QUERY),
        provides = emptySet(),
    )

    override val signallingCost: Boolean = false

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM)

    override suspend fun observe(target: Target): ActualState {
        val forwarding = port ?: return ActualState.unknown(target)
        if (target.sim.isDevice) return ActualState.unknown(target)
        val on = read(forwarding, target.sim.index) ?: return ActualState.unknown(target)
        return ActualState(target, if (on) FORWARDING else NOT_FORWARDING)
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.target.featureId != ID || desired.value != NOT_FORWARDING) return PlanOutcome.Unknown
        if (!actual.known || actual.absent) return PlanOutcome.Unknown
        return PlanOutcome.of(desired, actual, MECHANISM)
    }

    override suspend fun preflight(plan: Plan): PreflightResult {
        if (port == null) return PreflightResult.Unsupported
        if (plan.target.sim.isDevice) return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the action needs one SIM")
        if (plan.newValue != NOT_FORWARDING) {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "only the erase of the forwarding is supported")
        }
        return PreflightResult.Ready
    }

    @Suppress("ReturnCount")
    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        val forwarding = port ?: return ApplyResult.Unsupported
        if (plan.target.sim.isDevice) return ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "the action needs one SIM")
        if (plan.newValue != NOT_FORWARDING) {
            return ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "only the erase of the forwarding is supported")
        }
        val slot = plan.target.sim.index
        val result = call { forwarding.erase(slot) } ?: ControlResult.Failed("the forwarding erase failed")
        if (result !is ControlResult.Done) return ApplyResult.of(result)
        // The indicator changes when the network answers the MMI code. Wait for that change.
        val cleared = call {
            withTimeoutOrNull(settleMs) { forwarding.indicatorChanges(slot).first { !it } }
        }
        // The erase removes the forwarding number and no copy of it is kept, so every applied erase says
        // that the old value was not saved.
        if (cleared == false) return ApplyResult.Applied(NOT_FORWARDING, oldValueNotSaved = true)
        // The wait ended without a clear indicator: one read tells what the indicator shows now.
        return when (read(forwarding, slot)) {
            false -> ApplyResult.Applied(NOT_FORWARDING, oldValueNotSaved = true)
            true -> ApplyResult.Applied(FORWARDING, oldValueNotSaved = true)
            null -> ApplyResult.Uncertain("the indicator cannot be read")
        }
    }

    override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    override suspend fun revert(record: JournalRecord): RevertResult =
        RevertResult.NothingToRevert("The forwarding number was not saved, so calls cannot be forwarded to it again.")

    private suspend fun read(forwarding: ForwardingPort, slot: Int): Boolean? = call { forwarding.isForwarding(slot) }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> call(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "A forwarding call failed (${e::class.java.simpleName}).")
        null
    }

    companion object {
        const val ID: String = "forwarding_revert"

        /** The mechanism name in the journal. */
        const val MECHANISM: String = "mmi_erase_cfu"

        /** The indicator shows unconditional forwarding. */
        const val FORWARDING: String = "01"

        /** No unconditional forwarding. */
        const val NOT_FORWARDING: String = "00"

        val FORWARDING_SET: CapabilityId = CapabilityId("ctl.ss.forwarding_set")
        val FORWARDING_QUERY: CapabilityId = CapabilityId("obs.ss.forwarding_query")

        private const val TAG = "NjForwardingRevert"
        private const val SETTLE_MS = 10_000L

        /** `on` is [NOT_FORWARDING]. Other values (`off`, `suggest`) are not encoded. */
        fun encode(featureValue: String): String? = if (featureValue == "on") NOT_FORWARDING else null
    }
}
