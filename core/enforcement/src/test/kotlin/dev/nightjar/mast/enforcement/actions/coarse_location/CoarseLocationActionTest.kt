package dev.nightjar.mast.enforcement.actions.coarse_location

import com.google.common.truth.Truth.assertThat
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
import dev.nightjar.mast.core.api.fakes.service.FakePolicyEngine
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.coarse_location.CoarseLocationAction.Companion.OFF
import dev.nightjar.mast.enforcement.actions.coarse_location.CoarseLocationAction.Companion.ON
import dev.nightjar.mast.enforcement.actions.coarse_location.CoarseLocationAction.Companion.PARTIAL
import dev.nightjar.mast.enforcement.actions.support.InMemoryActionMemoryStore
import kotlinx.coroutines.test.runTest
import org.junit.Test

class CoarseLocationActionTest {
    private val sim = SimSlot(0)
    private val target = Target(CoarseLocationAction.ID, sim)

    /** A member action that only reports a value. The mode never asks a member to change. */
    private class Member(override val featureId: String, var value: String?) : ActionPlugin {
        override val meta = PluginMeta(
            id = "member_$featureId",
            version = 1,
            apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
            requires = emptySet(),
            provides = emptySet(),
        )
        override val signallingCost = false
        override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(meta.id)

        override suspend fun observe(target: Target) = ActualState(target, value)
        override suspend fun plan(desired: DesiredState, actual: ActualState) = PlanOutcome.Unknown
        override suspend fun preflight(plan: Plan) = PreflightResult.Unsupported
        override suspend fun apply(plan: Plan, txn: TxnId) = ApplyResult.Unsupported
        override suspend fun verify(plan: Plan) = VerifyResult.Unknown("not used")
        override suspend fun revert(record: JournalRecord) = RevertResult.Unsupported
    }

    /** A policy engine that refuses overrides of the features in [refused]. */
    private class RefusingEngine(val refused: Set<String>) {
        val fake = FakePolicyEngine()
        val engine = object : PolicyEngineApi by fake {
            override suspend fun setOverride(sim: SimSlot, featureId: String, value: String?) {
                if (featureId in refused) throw IllegalStateException("refused")
                fake.setOverride(sim, featureId, value)
            }
        }
    }

    private val mdt = Member("disable_mdt", "00")
    private val lpp = Member("lpp_gating", "00")
    private val supl = Member("supl_xtra_control", "00")
    private val policy = FakePolicyEngine()
    private val memory = InMemoryActionMemoryStore(CoarseLocationMemory())

    private fun action(
        engine: PolicyEngineApi? = policy,
        members: List<ActionPlugin> = listOf(mdt, lpp, supl),
    ) = CoarseLocationAction(policy = { engine }, members = { members }, memory = memory)

    private fun plan(from: String, to: String) =
        Plan(target, from, false, to, CoarseLocationAction.MECHANISM, risky = true)

    private fun desired(value: String) = DesiredState(target, value, "level")

    private fun record(prev: String, new: String, state: JournalState = JournalState.COMMITTED) = JournalRecord(
        txnId = TxnId(1),
        featureId = CoarseLocationAction.ID,
        actionId = CoarseLocationAction.ID,
        mechanism = CoarseLocationAction.MECHANISM,
        target = CoarseLocationAction.ID,
        sim = sim,
        prevValue = prev,
        newValue = new,
        state = state,
        committedMs = if (state == JournalState.COMMITTED) 2_000L else null,
        revertedMs = if (state == JournalState.REVERTED) 3_000L else null,
        abortReason = if (state == JournalState.ABORTED) "test" else null,
        trigger = "user",
        begunMs = 1_000,
    )

    private fun overrideOf(featureId: String): String? =
        policy.desired.value.firstOrNull { it.featureId == featureId && it.sim == sim }?.value

    private fun membersOn() {
        mdt.value = "01"
        lpp.value = "01"
        supl.value = "01"
    }

    @Test
    fun `only on and off are encoded`() {
        assertThat(CoarseLocationAction.encode("on")).isEqualTo(ON)
        assertThat(CoarseLocationAction.encode("off")).isEqualTo(OFF)
        assertThat(CoarseLocationAction.encode("suggest")).isNull()
    }

    @Test
    fun `turning the mode on sets each member override and verifies`() = runTest {
        val action = action()
        assertThat(action.observe(target).value).isEqualTo(OFF)
        val change = action.plan(desired(ON), action.observe(target)) as PlanOutcome.Change

        assertThat(action.apply(change.plan, TxnId(1))).isEqualTo(ApplyResult.Applied(ON))
        assertThat(action.verify(change.plan)).isInstanceOf(VerifyResult.Verified::class.java)
        assertThat(overrideOf("disable_mdt")).isEqualTo("on")
        assertThat(overrideOf("lpp_gating")).isEqualTo("on")
        assertThat(overrideOf("supl_xtra_control")).isEqualTo("mode:off")
    }

    @Test
    fun `the mode is partly on until every member has its value`() = runTest {
        val action = action()
        action.apply(plan(OFF, ON), TxnId(1))
        assertThat(action.observe(target).value).isEqualTo(PARTIAL)
        // Partly on is on for the plan: nothing more to change.
        assertThat(action.plan(desired(ON), action.observe(target))).isEqualTo(PlanOutcome.NoChange)

        membersOn()
        assertThat(action.observe(target).value).isEqualTo(ON)
    }

    @Test
    fun `a missing member leaves the mode partly on and the others set`() = runTest {
        val action = action(members = listOf(mdt, supl))
        action.apply(plan(OFF, ON), TxnId(1))
        mdt.value = "01"
        supl.value = "01"

        assertThat(action.observe(target).value).isEqualTo(PARTIAL)
        assertThat(overrideOf("disable_mdt")).isEqualTo("on")
    }

    @Test
    fun `a refused member override does not stop the others`() = runTest {
        val refusing = RefusingEngine(setOf("lpp_gating"))
        val action = action(engine = refusing.engine)

        assertThat(action.apply(plan(OFF, ON), TxnId(1))).isEqualTo(ApplyResult.Applied(ON))
        val set = refusing.fake.desired.value.associate { it.featureId to it.value }
        assertThat(set).containsEntry("disable_mdt", "on")
        assertThat(set).doesNotContainKey("lpp_gating")
    }

    @Test
    fun `no member override at all refuses and forgets the mode`() = runTest {
        val refusing = RefusingEngine(setOf("disable_mdt", "lpp_gating", "supl_xtra_control"))
        val action = action(engine = refusing.engine)

        assertThat(action.apply(plan(OFF, ON), TxnId(1))).isInstanceOf(ApplyResult.Refused::class.java)
        assertThat(action.observe(target).value).isEqualTo(OFF)
    }

    @Test
    fun `turning the mode off removes its overrides and keeps earlier user overrides`() = runTest {
        policy.setOverride(sim, "supl_xtra_control", "mode:strip_imsi")
        val action = action()
        action.apply(plan(OFF, ON), TxnId(1))
        assertThat(overrideOf("supl_xtra_control")).isEqualTo("mode:off")

        assertThat(action.apply(plan(PARTIAL, OFF), TxnId(2))).isEqualTo(ApplyResult.Applied(OFF))
        assertThat(overrideOf("disable_mdt")).isNull()
        assertThat(overrideOf("lpp_gating")).isNull()
        assertThat(overrideOf("supl_xtra_control")).isEqualTo("mode:strip_imsi")
        assertThat(action.observe(target).value).isEqualTo(OFF)
    }

    @Test
    fun `a level value of a member is not taken as a user override`() = runTest {
        policy.setPreset(listOf(DesiredStateEntry(sim, "disable_mdt", "on", source = "level", computedMs = 0)))
        val action = action()
        action.apply(plan(OFF, ON), TxnId(1))
        action.apply(plan(PARTIAL, OFF), TxnId(2))

        val entry = policy.desired.value.first { it.featureId == "disable_mdt" }
        assertThat(entry.source).isEqualTo("level")
    }

    @Test
    fun `revert of turning on turns the mode off`() = runTest {
        val action = action()
        action.apply(plan(OFF, ON), TxnId(1))

        assertThat(action.revert(record(OFF, ON))).isEqualTo(RevertResult.Reverted(OFF))
        assertThat(overrideOf("disable_mdt")).isNull()
        assertThat(action.observe(target).value).isEqualTo(OFF)
    }

    @Test
    fun `revert of turning off turns the mode on again`() = runTest {
        val action = action()
        assertThat(action.revert(record(ON, OFF))).isEqualTo(RevertResult.Reverted(ON))
        assertThat(overrideOf("lpp_gating")).isEqualTo("on")
    }

    @Test
    fun `revert of an aborted or finished change does nothing`() = runTest {
        val action = action()
        assertThat(action.revert(record(OFF, ON, JournalState.ABORTED)))
            .isInstanceOf(RevertResult.NothingToRevert::class.java)
        assertThat(action.revert(record(OFF, ON))).isInstanceOf(RevertResult.NothingToRevert::class.java)
        assertThat(policy.desired.value).isEmpty()
    }

    @Test
    fun `drift in a member makes the mode partly on again`() = runTest {
        val action = action()
        action.apply(plan(OFF, ON), TxnId(1))
        membersOn()
        assertThat(action.observe(target).value).isEqualTo(ON)

        lpp.value = "00"
        assertThat(action.observe(target).value).isEqualTo(PARTIAL)
    }

    @Test
    fun `memory that cannot be read counts as empty and the mode turns on`() = runTest {
        val action = action()
        memory.state = null
        assertThat(action.observe(target).value).isEqualTo(OFF)
        assertThat(action.preflight(plan(OFF, ON))).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(plan(OFF, ON), TxnId(1))).isEqualTo(ApplyResult.Applied(ON))
        assertThat(overrideOf("disable_mdt")).isEqualTo("on")
    }

    @Test
    fun `memory that cannot be written still turns the mode on and says the old value was not saved`() = runTest {
        val action = action()
        memory.writable = false
        assertThat(action.apply(plan(OFF, ON), TxnId(1))).isEqualTo(ApplyResult.Applied(ON, oldValueNotSaved = true))
        assertThat(overrideOf("disable_mdt")).isEqualTo("on")
    }

    @Test
    fun `a revert with memory that cannot be read has nothing to revert`() = runTest {
        val action = action()
        memory.state = null
        assertThat(action.revert(record(OFF, ON))).isInstanceOf(RevertResult.NothingToRevert::class.java)
    }

    @Test
    fun `without a policy engine the mode is not supported`() = runTest {
        val action = action(engine = null)
        assertThat(action.preflight(plan(OFF, ON))).isEqualTo(PreflightResult.Unsupported)
        assertThat(action.apply(plan(OFF, ON), TxnId(1))).isEqualTo(ApplyResult.Unsupported)
    }

    @Test
    fun `the mode never counts itself as a member`() = runTest {
        lateinit var self: CoarseLocationAction
        self = CoarseLocationAction(policy = { policy }, members = { listOf(self, mdt, lpp, supl) }, memory = memory)
        self.apply(plan(OFF, ON), TxnId(1))
        membersOn()
        assertThat(self.observe(target).value).isEqualTo(ON)
    }
}
