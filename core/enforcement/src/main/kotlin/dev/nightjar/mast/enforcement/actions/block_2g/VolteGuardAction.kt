package dev.nightjar.mast.enforcement.actions.block_2g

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
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.root_toggle.RootTogglePort
import dev.nightjar.mast.enforcement.actions.root_toggle.TwoGBlocked
import dev.nightjar.mast.enforcement.actions.root_toggle.ToggleWrite
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle

/**
 * The VoLTE switch of one SIM (advanced calling), changed by the [VoiceGuard] so that 2G can go
 * off. Each change is one journal transaction with the value from before, so Restore everything
 * and the uninstall restore (the root binder mirror of the toggle write) put it back.
 *
 * Values: `01` VoLTE on, `00` VoLTE off. A value that cannot be read is unknown, and then no plan
 * exists: the old value must be known before the change.
 */
class VolteGuardAction(
    private val toggles: RootTogglePort,
    capability: CapabilityId,
    private val twoG: TwoGBlocked? = null,
) : ActionPlugin {
    override val featureId: String = FEATURE_ID
    override val signallingCost: Boolean = false

    override val meta: PluginMeta = PluginMeta(
        id = FEATURE_ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(capability),
        provides = emptySet(),
    )

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM)

    override suspend fun observe(target: Target): ActualState {
        if (target.featureId != FEATURE_ID || target.sim.isDevice) return ActualState.unknown(target)
        return when (toggles.read(RootToggle.IMS_VOLTE, target.sim.index)) {
            true -> ActualState(target, ON)
            false -> ActualState(target, OFF)
            null -> ActualState.unknown(target)
        }
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.target.featureId != FEATURE_ID || desired.value != ON && desired.value != OFF) return PlanOutcome.Unknown
        return PlanOutcome.of(desired, actual, MECHANISM)
    }

    override suspend fun preflight(plan: Plan): PreflightResult = PreflightResult.Ready

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        val enabled = valueToBool(plan.newValue) ?: return ApplyResult.Failed("not a valid value")
        return when (val written = toggles.write(RootToggle.IMS_VOLTE, plan.target.sim.index, enabled)) {
            ToggleWrite.Done -> ApplyResult.Applied(null)
            is ToggleWrite.NotWritten -> ApplyResult.Failed(written.reason)
            is ToggleWrite.Uncertain -> ApplyResult.Uncertain(written.reason)
        }
    }

    override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    override suspend fun revert(record: JournalRecord): RevertResult {
        val sim = record.sim ?: return RevertResult.Refused(RefuseReason.NOT_AVAILABLE, "no SIM in the record")
        val target = Target(FEATURE_ID, sim)
        RevertResult.precheck(record, observe(target))?.let { return it }
        val back = valueToBool(record.prevValue) ?: return RevertResult.Failed("no previous value")
        // VoLTE off with 2G blocked (by any feature) leaves no voice: VoLTE stays on until 2G is
        // allowed. A 2G state that cannot be read counts the same, so a change of NightJar never
        // cuts voice by a guess. The reason says which of the two it was.
        if (!back && twoG != null) {
            when (twoG.blocked(sim.index)) {
                true -> return RevertResult.Refused(RefuseReason.NOT_AVAILABLE, VOLTE_KEPT_FOR_VOICE)
                null -> return RevertResult.Refused(RefuseReason.NOT_AVAILABLE, VOLTE_KEPT_2G_UNREADABLE)
                false -> Unit
            }
        }
        // A revert to the old value never waits for a call.
        return when (val written = toggles.write(RootToggle.IMS_VOLTE, sim.index, back)) {
            ToggleWrite.Done -> RevertResult.Reverted(boolToValue(back))
            is ToggleWrite.NotWritten -> RevertResult.Failed(written.reason)
            is ToggleWrite.Uncertain -> RevertResult.Uncertain(written.reason)
        }
    }

    companion object {
        /** The feature and action ID. No policy feature has it: only the voice guard uses it. */
        const val FEATURE_ID: String = "volte_guard"

        /** The mechanism name in the journal. */
        const val MECHANISM: String = "volte_guard_toggle"

        /** Why a revert to VoLTE off is refused while 2G is blocked on the SIM. */
        const val VOLTE_KEPT_FOR_VOICE: String = "volte_kept_for_voice"

        /** Why a revert to VoLTE off is refused when the 2G state of the SIM cannot be read. */
        const val VOLTE_KEPT_2G_UNREADABLE: String = "volte_kept_2g_unreadable"

        const val ON: String = "01"
        const val OFF: String = "00"

        /** The target of the VoLTE switch of SIM [slot]. */
        fun targetOf(slot: Int): Target = Target(FEATURE_ID, SimSlot(slot))

        private fun valueToBool(value: String?): Boolean? = when (value) {
            ON -> true
            OFF -> false
            else -> null
        }

        private fun boolToValue(value: Boolean): String = if (value) ON else OFF
    }
}
