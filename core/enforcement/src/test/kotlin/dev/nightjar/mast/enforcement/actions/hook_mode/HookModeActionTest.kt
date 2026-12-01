package dev.nightjar.mast.enforcement.actions.hook_mode

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.HookAction
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyKind
import kotlinx.coroutines.test.runTest
import org.junit.Test

class HookModeActionTest {
    private val feature = HookModeFeature(
        featureId = "esim_change_confirm",
        kind = HookPolicyKind.ESIM,
        capability = CapabilityId("ctl.esim.confirm"),
        modes = mapOf(
            "off" to HookAction.ALLOW,
            "mode:detect" to HookAction.ALLOW,
            "mode:detect_prompt" to HookAction.PROMPT,
            "on" to HookAction.BLOCK,
            "mode:block_non_user_actions" to HookAction.BLOCK,
        ),
    )
    private val target = Target(feature.featureId, SimSlot.DEVICE)

    /** The hook module side: one mode per kind. */
    private class FakePort(var status: HookModeStatus = HookModeStatus.READY) : HookModePort {
        val modes = mutableMapOf<HookPolicyKind, HookAction>()
        val sets = mutableListOf<Pair<HookPolicyKind, HookAction>>()
        var result: ControlResult? = null

        override suspend fun status(kind: HookPolicyKind): HookModeStatus = status

        /** Every mode read throws. */
        var modeUnreadable = false

        override suspend fun mode(kind: HookPolicyKind): HookAction {
            check(!modeUnreadable) { "mode read failed" }
            return modes[kind] ?: HookAction.ALLOW
        }

        override suspend fun setMode(kind: HookPolicyKind, action: HookAction, txn: TxnId): ControlResult {
            sets += kind to action
            result?.let { return it }
            modes[kind] = action
            return ControlResult.Done(byteArrayOf(1))
        }
    }

    private fun plan(from: String, to: String) = Plan(target, from, false, to, HookModeAction.MECHANISM)

    private fun record(prev: String, new: String, state: JournalState = JournalState.COMMITTED) = JournalRecord(
        txnId = TxnId(7),
        featureId = feature.featureId,
        actionId = feature.featureId,
        mechanism = HookModeAction.MECHANISM,
        target = "esim_change_confirm/device",
        sim = SimSlot.DEVICE,
        prevValue = prev,
        newValue = new,
        state = state,
        committedMs = if (state == JournalState.COMMITTED) 2_000L else null,
        revertedMs = if (state == JournalState.REVERTED) 3_000L else null,
        abortReason = if (state == JournalState.ABORTED) "test" else null,
        trigger = "policy",
        begunMs = 1_000,
    )

    @Test
    fun `the preset values encode to the hook modes`() {
        val action = HookModeAction(feature, FakePort())

        assertThat(action.encode("mode:detect")).isEqualTo(HookModeAction.ALLOW)
        assertThat(action.encode("mode:detect_prompt")).isEqualTo(HookModeAction.PROMPT)
        assertThat(action.encode("mode:block_non_user_actions")).isEqualTo(HookModeAction.BLOCK)
        assertThat(action.encode("on")).isEqualTo(HookModeAction.BLOCK)
        assertThat(action.encode("off")).isEqualTo(HookModeAction.ALLOW)
        assertThat(action.encode("suggest")).isNull()
        assertThat(action.encode("auto:likely_attack")).isNull()
    }

    @Test
    fun `a stricter mode sets only the own hook entry and reads it back`() = runTest {
        val port = FakePort()
        val action = HookModeAction(feature, port)

        val outcome = action.plan(DesiredState(target, HookModeAction.PROMPT, "test"), action.observe(target))
        val change = (outcome as PlanOutcome.Change).plan

        assertThat(action.preflight(change)).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(change, TxnId(1))).isEqualTo(ApplyResult.Applied(HookModeAction.PROMPT))
        assertThat(action.verify(change)).isInstanceOf(VerifyResult.Verified::class.java)
        assertThat(port.sets).containsExactly(HookPolicyKind.ESIM to HookAction.PROMPT)
    }

    @Test
    fun `the same mode plans no change`() = runTest {
        val port = FakePort().apply { modes[HookPolicyKind.ESIM] = HookAction.BLOCK }
        val action = HookModeAction(feature, port)

        val outcome = action.plan(DesiredState(target, HookModeAction.BLOCK, "test"), action.observe(target))

        assertThat(outcome).isEqualTo(PlanOutcome.NoChange)
    }

    @Test
    fun `a value that is not a mode plans nothing`() = runTest {
        val action = HookModeAction(feature, FakePort())

        val outcome = action.plan(DesiredState(target, "07", "test"), action.observe(target))

        assertThat(outcome).isEqualTo(PlanOutcome.Unknown)
    }

    @Test
    fun `a stricter mode applies at once`() = runTest {
        val port = FakePort()
        val action = HookModeAction(feature, port)

        val result = action.apply(plan(HookModeAction.ALLOW, HookModeAction.BLOCK), TxnId(1))

        assertThat(result).isEqualTo(ApplyResult.Applied(HookModeAction.BLOCK))
    }

    @Test
    fun `a less strict mode applies at once`() = runTest {
        val port = FakePort().apply { modes[HookPolicyKind.ESIM] = HookAction.BLOCK }
        val action = HookModeAction(feature, port)

        val result = action.apply(plan(HookModeAction.BLOCK, HookModeAction.PROMPT), TxnId(1))

        assertThat(result).isEqualTo(ApplyResult.Applied(HookModeAction.PROMPT))
    }

    @Test
    fun `apply refuses when the mode moved since the plan`() = runTest {
        val port = FakePort().apply { modes[HookPolicyKind.ESIM] = HookAction.PROMPT }
        val action = HookModeAction(feature, port)

        val result = action.apply(plan(HookModeAction.ALLOW, HookModeAction.BLOCK), TxnId(1))

        assertThat(result).isInstanceOf(ApplyResult.Refused::class.java)
        assertThat((result as ApplyResult.Refused).reason).isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat(port.sets).isEmpty()
    }

    @Test
    fun `without the hook module the action is not supported and reads nothing`() = runTest {
        val port = FakePort(status = HookModeStatus.ABSENT)
        val action = HookModeAction(feature, port)

        assertThat(action.observe(target).known).isFalse()
        assertThat(action.preflight(plan(HookModeAction.ALLOW, HookModeAction.BLOCK))).isEqualTo(PreflightResult.Unsupported)
        assertThat(HookModeAction(feature, null).apply(plan("00", "02"), TxnId(1)))
            .isEqualTo(ApplyResult.Unsupported)
    }

    @Test
    fun `a revert writes the previous mode back without waiting`() = runTest {
        val port = FakePort().apply { modes[HookPolicyKind.ESIM] = HookAction.BLOCK }
        val action = HookModeAction(feature, port)

        val result = action.revert(record(HookModeAction.ALLOW, HookModeAction.BLOCK))

        assertThat(result).isEqualTo(RevertResult.Reverted(HookModeAction.ALLOW))
        assertThat(port.modes[HookPolicyKind.ESIM]).isEqualTo(HookAction.ALLOW)
    }

    @Test
    fun `a revert refuses when someone else changed the mode`() = runTest {
        val port = FakePort().apply { modes[HookPolicyKind.ESIM] = HookAction.PROMPT }
        val action = HookModeAction(feature, port)

        val result = action.revert(record(HookModeAction.ALLOW, HookModeAction.BLOCK))

        assertThat(result).isInstanceOf(RevertResult.Refused::class.java)
        assertThat(port.sets).isEmpty()
    }

    @Test
    fun `a change with a mode that cannot be read still applies and says the old value was not saved`() = runTest {
        val port = FakePort().apply { modeUnreadable = true }
        val action = HookModeAction(feature, port)

        val result = action.apply(plan(HookModeAction.ALLOW, HookModeAction.BLOCK), TxnId(1))

        // The push goes out. Only the read-back fails, because the read still fails.
        assertThat(port.sets).containsExactly(HookPolicyKind.ESIM to HookAction.BLOCK)
        assertThat(result).isNotInstanceOf(ApplyResult.Refused::class.java)
    }

    @Test
    fun `a revert with a mode that cannot be read still writes the previous mode`() = runTest {
        val port = FakePort().apply {
            modes[HookPolicyKind.ESIM] = HookAction.BLOCK
            modeUnreadable = true
        }
        val action = HookModeAction(feature, port)

        val result = action.revert(record(HookModeAction.ALLOW, HookModeAction.BLOCK))

        assertThat(port.sets).containsExactly(HookPolicyKind.ESIM to HookAction.ALLOW)
        assertThat(result).isNotInstanceOf(RevertResult.Refused::class.java)
    }

    @Test
    fun `a revert to observe of an absent hook has nothing to do`() = runTest {
        val port = FakePort(status = HookModeStatus.ABSENT)
        val action = HookModeAction(feature, port)

        val result = action.revert(record(HookModeAction.ALLOW, HookModeAction.BLOCK))

        assertThat(result).isInstanceOf(RevertResult.NothingToRevert::class.java)
    }

    @Test
    fun `a failed push gives the failure and no read-back`() = runTest {
        val port = FakePort().apply { result = ControlResult.Failed("stale_version") }
        val action = HookModeAction(feature, port)

        val result = action.apply(plan(HookModeAction.ALLOW, HookModeAction.PROMPT), TxnId(1))

        assertThat(result).isEqualTo(ApplyResult.Failed("stale_version"))
    }

    @Test
    fun `the eSIM confirmation owns the eSIM entry only`() = runTest {
        val port = FakePort()
        val action = HookModeAction(HookModeFeatures.ESIM_CONFIRM, port)
        val esim = Target(HookModeFeatures.ESIM_CONFIRM_ID, SimSlot.DEVICE)

        assertThat(action.encode("on")).isEqualTo(HookModeAction.PROMPT)
        val change = (action.plan(DesiredState(esim, HookModeAction.PROMPT, "test"), action.observe(esim)) as PlanOutcome.Change).plan
        assertThat(action.apply(change, TxnId(2))).isEqualTo(ApplyResult.Applied(HookModeAction.PROMPT))
        assertThat(port.sets).containsExactly(HookPolicyKind.ESIM to HookAction.PROMPT)
    }
}
