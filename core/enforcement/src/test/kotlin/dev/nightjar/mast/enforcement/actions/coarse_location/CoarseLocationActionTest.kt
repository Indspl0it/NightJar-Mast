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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The refusal reason key of the policy while it does not know yet if a feature works on this phone. */
private const val NOT_KNOWN_YET = "policy_shields_reason_availability_unknown"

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
    private class RefusingEngine(var refused: Set<String>) {
        val fake = FakePolicyEngine()

        /** The feature whose next write is cut off by a cancellation, as when the pass stops. */
        var cancelAt: String? = null
        val engine = object : PolicyEngineApi by fake {
            override suspend fun setOverride(sim: SimSlot, featureId: String, value: String?) {
                if (featureId == cancelAt) {
                    cancelAt = null
                    throw CancellationException("the pass stopped")
                }
                if (featureId in refused) throw IllegalStateException("refused")
                fake.setOverride(sim, featureId, value)
            }
        }

        fun overrideOf(sim: SimSlot, featureId: String): String? =
            fake.desired.value.firstOrNull { it.featureId == featureId && it.sim == sim }?.value
    }

    private val mdt = Member("disable_mdt", "00")
    private val lpp = Member("lpp_gating", "00")
    private val supl = Member("supl_xtra_control", "00")
    private val policy = FakePolicyEngine()
    private val memory = InMemoryActionMemoryStore(CoarseLocationMemory())

    private fun action(
        engine: PolicyEngineApi? = policy,
        members: List<ActionPlugin> = listOf(mdt, lpp, supl),
        check: MemberOverrideCheck = MemberOverrideCheck.TAKES_ALL,
    ) = CoarseLocationAction(policy = { engine }, members = { members }, memory = memory, check = check)

    /** The policy check that gives the same answer as [refusing]: a refused feature has the "not known yet" reason. */
    private fun checkOf(refusing: RefusingEngine) =
        object : MemberOverrideCheck {
            override suspend fun refusal(sim: SimSlot, featureId: String, value: String): String? =
                if (featureId in refusing.refused) NOT_KNOWN_YET else null

            override suspend fun absent(sim: SimSlot, featureId: String): Boolean = false
        }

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
    fun `a memory from before the unset list checks every member again and sets the missing one`() = runTest {
        // The file on a phone that ran an older build: the mode is on, and the SUPL member was never set.
        val old = """{"sims":{"0":{"disable_mdt":null,"lpp_gating":null,"supl_xtra_control":"on"}}}"""
        val loaded = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
            .decodeFromString(CoarseLocationMemory.serializer(), old)
        memory.save(loaded)
        mdt.value = "01"
        lpp.value = "01"
        supl.value = "00"
        val action = action()
        assertThat(action.observe(target).value).isEqualTo(PARTIAL)

        // Before the fix the mode counted every member as set, planned nothing, and stayed partly on for good.
        val change = action.plan(desired(ON), action.observe(target)) as PlanOutcome.Change
        assertThat(action.apply(change.plan, TxnId(1))).isEqualTo(ApplyResult.Applied(ON))

        assertThat(overrideOf("supl_xtra_control")).isEqualTo("mode:off")
        assertThat(overrideOf("disable_mdt")).isEqualTo("on")
        supl.value = "01"
        assertThat(action.observe(target).value).isEqualTo(ON)
        assertThat(action.plan(desired(ON), action.observe(target))).isEqualTo(PlanOutcome.NoChange)
    }

    @Test
    fun `turning off a mode from a memory before the unset list puts back every saved override`() = runTest {
        val old = """{"sims":{"0":{"disable_mdt":null,"lpp_gating":null,"supl_xtra_control":"on"}}}"""
        memory.save(kotlinx.serialization.json.Json.decodeFromString(CoarseLocationMemory.serializer(), old))
        val action = action()

        assertThat(action.apply(plan(PARTIAL, OFF), TxnId(2))).isEqualTo(ApplyResult.Applied(OFF))

        assertThat(overrideOf("supl_xtra_control")).isEqualTo("on")
    }

    @Test
    fun `turning off keeps a user override that the user set after the mode, also from an old memory`() = runTest {
        // The old memory saved no override for the LPP member. The user then set it to off by hand.
        val old = """{"sims":{"0":{"disable_mdt":null,"lpp_gating":null,"supl_xtra_control":"on"}}}"""
        memory.save(kotlinx.serialization.json.Json.decodeFromString(CoarseLocationMemory.serializer(), old))
        policy.setOverride(sim, "disable_mdt", "on")
        policy.setOverride(sim, "lpp_gating", "off")
        val action = action()

        assertThat(action.apply(plan(PARTIAL, OFF), TxnId(2))).isEqualTo(ApplyResult.Applied(OFF))

        // Before the fix turning off put back the saved "none" and deleted the user's off.
        assertThat(overrideOf("lpp_gating")).isEqualTo("off")
        assertThat(overrideOf("disable_mdt")).isNull()
        assertThat(overrideOf("supl_xtra_control")).isEqualTo("on")
    }

    @Test
    fun `an absent member keeps its user override through mode on and off, and plans nothing more`() = runTest {
        policy.setOverride(sim, "lpp_gating", "off")
        val lppAbsent = object : MemberOverrideCheck {
            override suspend fun refusal(sim: SimSlot, featureId: String, value: String): String? = null

            override suspend fun absent(sim: SimSlot, featureId: String): Boolean = featureId == "lpp_gating"
        }
        val action = action(check = lppAbsent)

        val change = action.plan(desired(ON), action.observe(target)) as PlanOutcome.Change
        action.apply(change.plan, TxnId(1))
        assertThat(overrideOf("lpp_gating")).isEqualTo("off")
        mdt.value = "01"
        supl.value = "01"
        // The absent member is no missing part: the mode is on, and the next pass plans no change.
        assertThat(action.observe(target).value).isEqualTo(ON)
        assertThat(action.plan(desired(ON), action.observe(target))).isEqualTo(PlanOutcome.NoChange)
        assertThat(action.membersNotAtValue(sim)).isEmpty()
        assertThat(action.memberReasons(sim)).isEmpty()

        assertThat(action.apply(plan(ON, OFF), TxnId(2))).isEqualTo(ApplyResult.Applied(OFF))
        assertThat(overrideOf("lpp_gating")).isEqualTo("off")
        assertThat(overrideOf("disable_mdt")).isNull()
    }

    @Test
    fun `a partly-on mode that stays partly on plans no change and never throws`() = runTest {
        val refusing = RefusingEngine(setOf("lpp_gating", "supl_xtra_control"))
        val action = action(engine = refusing.engine, check = checkOf(refusing))
        action.apply(plan(OFF, PARTIAL), TxnId(1))
        // The LPP member is taken now; the SUPL member is still refused, so the mode stays partly on.
        refusing.refused = setOf("supl_xtra_control")
        val actual = action.observe(target)
        val desired = action.resolve(desired(ON))
        assertThat(actual.value).isEqualTo(PARTIAL)
        assertThat(desired.value).isEqualTo(PARTIAL)

        // Before the fix the plan built a change from 02 to 02, which the plan model refuses with an exception.
        assertThat(action.plan(desired, actual)).isEqualTo(PlanOutcome.NoChange)

        // Once the SUPL member is taken too, the change to on sets both members.
        refusing.refused = emptySet()
        val change = action.plan(action.resolve(desired(ON)), action.observe(target)) as PlanOutcome.Change
        assertThat(change.plan.newValue).isEqualTo(ON)
        action.apply(change.plan, TxnId(2))
        assertThat(refusing.overrideOf(sim, "lpp_gating")).isEqualTo("on")
        assertThat(refusing.overrideOf(sim, "supl_xtra_control")).isEqualTo("mode:off")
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

    /** A policy engine whose overrides are for the whole phone, as for the members: a write sets every SIM. */
    private class WholePhoneEngine {
        val fake = FakePolicyEngine()
        val engine = object : PolicyEngineApi by fake {
            override suspend fun setOverride(sim: SimSlot, featureId: String, value: String?) {
                for (slot in fake.sims) fake.setOverride(slot, featureId, value)
            }
        }

        fun overrideOf(slot: SimSlot, featureId: String): String? =
            fake.desired.value.firstOrNull { it.featureId == featureId && it.sim == slot }?.value
    }

    @Test
    fun `the second SIM keeps the user values that the first SIM saved, so turning the mode off restores them`() = runTest {
        val whole = WholePhoneEngine()
        whole.engine.setOverride(sim, "supl_xtra_control", "on")
        val action = action(engine = whole.engine)
        val second = SimSlot(1)
        fun planOn(slot: SimSlot) = Plan(Target(CoarseLocationAction.ID, slot), OFF, false, ON, CoarseLocationAction.MECHANISM, true)
        fun planOff(slot: SimSlot) = Plan(Target(CoarseLocationAction.ID, slot), ON, false, OFF, CoarseLocationAction.MECHANISM, true)

        action.apply(planOn(sim), TxnId(1))
        // Before the fix the second SIM saved the mode's own values (mode:off, on, on) as the user values.
        action.apply(planOn(second), TxnId(2))
        assertThat(whole.overrideOf(second, "supl_xtra_control")).isEqualTo("mode:off")

        action.apply(planOff(sim), TxnId(3))
        action.apply(planOff(second), TxnId(4))
        for (slot in listOf(sim, second)) {
            assertThat(whole.overrideOf(slot, "supl_xtra_control")).isEqualTo("on")
            assertThat(whole.overrideOf(slot, "disable_mdt")).isNull()
            assertThat(whole.overrideOf(slot, "lpp_gating")).isNull()
        }
    }

    @Test
    fun `a member whose override is refused is named as a part without its value`() = runTest {
        val refusing = RefusingEngine(setOf("supl_xtra_control"))
        val action = action(engine = refusing.engine)
        assertThat(action.membersNotAtValue(sim)).isEmpty()
        assertThat(action.apply(plan(OFF, ON), TxnId(1))).isInstanceOf(ApplyResult.Applied::class.java)
        mdt.value = "01"
        lpp.value = "01"
        supl.value = "03"
        assertThat(action.observe(target).value).isEqualTo(PARTIAL)
        assertThat(action.membersNotAtValue(sim)).containsExactly("supl_xtra_control")
        supl.value = "01"
        assertThat(action.membersNotAtValue(sim)).isEmpty()
        assertThat(action.observe(target).value).isEqualTo(ON)
    }

    @Test
    fun `a member override that the policy refused is set by a later pass when the policy allows it`() = runTest {
        // The SUPL override is refused at first, for example while the install level is not known yet.
        val refusing = RefusingEngine(emptySet())
        refusing.engine.setOverride(sim, "supl_xtra_control", "on")
        refusing.refused = setOf("supl_xtra_control")
        val action = action(engine = refusing.engine, check = checkOf(refusing))
        // The runtime asks for the value that turning on gives now: partly on, so the journal never says on.
        val resolved = action.resolve(desired(ON))
        assertThat(resolved.value).isEqualTo(PARTIAL)
        val first = action.plan(resolved, action.observe(target)) as PlanOutcome.Change
        assertThat(action.preflight(first.plan)).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(first.plan, TxnId(1))).isEqualTo(ApplyResult.Applied(PARTIAL))
        assertThat(action.verify(first.plan)).isInstanceOf(VerifyResult.Verified::class.java)
        mdt.value = "01"
        lpp.value = "01"
        supl.value = "03"
        assertThat(refusing.overrideOf(sim, "supl_xtra_control")).isEqualTo("on")
        assertThat(action.memberReasons(sim)).containsExactly("supl_xtra_control", NOT_KNOWN_YET)

        // While the policy still refuses it, a pass plans no change, so it writes no journal row.
        assertThat(action.plan(desired(ON), action.observe(target))).isEqualTo(PlanOutcome.NoChange)

        // Before the fix the plan of a partly-on mode was no change for good, so the SUPL override never landed.
        refusing.refused = emptySet()
        assertThat(action.resolve(desired(ON)).value).isEqualTo(ON)
        val change = action.plan(desired(ON), action.observe(target)) as PlanOutcome.Change
        assertThat(action.apply(change.plan, TxnId(3))).isEqualTo(ApplyResult.Applied(ON))
        assertThat(action.verify(change.plan)).isInstanceOf(VerifyResult.Verified::class.java)
        assertThat(refusing.overrideOf(sim, "supl_xtra_control")).isEqualTo("mode:off")
        assertThat(action.memberReasons(sim)).isEmpty()
        assertThat(action.plan(desired(ON), action.observe(target))).isEqualTo(PlanOutcome.NoChange)

        // Turning the mode off puts back the user value of SUPL.
        assertThat(action.apply(plan(PARTIAL, OFF), TxnId(4))).isEqualTo(ApplyResult.Applied(OFF))
        assertThat(refusing.overrideOf(sim, "supl_xtra_control")).isEqualTo("on")
        assertThat(refusing.overrideOf(sim, "disable_mdt")).isNull()
    }

    @Test
    fun `a member that is absent on this phone is no missing part, and the mode is on with the others`() = runTest {
        // The phone profile has no modem setting files for LPP: the member is absent here.
        val refusing = RefusingEngine(setOf("lpp_gating"))
        val check = object : MemberOverrideCheck {
            override suspend fun refusal(sim: SimSlot, featureId: String, value: String): String? =
                if (featureId == "lpp_gating") "registry_reason_profile_no_entry" else null

            override suspend fun absent(sim: SimSlot, featureId: String): Boolean = featureId == "lpp_gating"
        }
        val action = action(engine = refusing.engine, check = check)
        assertThat(action.resolve(desired(ON)).value).isEqualTo(ON)

        val change = action.plan(desired(ON), action.observe(target)) as PlanOutcome.Change
        assertThat(action.preflight(change.plan)).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(change.plan, TxnId(1))).isEqualTo(ApplyResult.Applied(ON))
        assertThat(action.verify(change.plan)).isInstanceOf(VerifyResult.Verified::class.java)
        mdt.value = "01"
        supl.value = "01"
        lpp.value = null

        // Before the fix the absent member made the mode partly on for good.
        assertThat(action.observe(target).value).isEqualTo(ON)
        assertThat(action.membersNotAtValue(sim)).isEmpty()
        assertThat(action.memberReasons(sim)).isEmpty()
        assertThat(refusing.overrideOf(sim, "lpp_gating")).isNull()
        assertThat(action.plan(desired(ON), action.observe(target))).isEqualTo(PlanOutcome.NoChange)
    }

    @Test
    fun `while the policy refuses every member at start the change is refused before the journal`() = runTest {
        val refusing = RefusingEngine(setOf("disable_mdt", "lpp_gating", "supl_xtra_control"))
        val action = action(engine = refusing.engine, check = checkOf(refusing))
        val change = action.plan(desired(ON), action.observe(target)) as PlanOutcome.Change

        // A preflight refusal writes no journal row; the reconciler asks again on an availability event.
        assertThat(action.preflight(change.plan)).isInstanceOf(PreflightResult.Refused::class.java)
        refusing.refused = emptySet()
        assertThat(action.preflight(change.plan)).isEqualTo(PreflightResult.Ready)
    }

    @Test
    fun `a change cut off before the last member is completed by the next pass`() = runTest {
        val refusing = RefusingEngine(emptySet())
        refusing.cancelAt = "supl_xtra_control"
        val action = action(engine = refusing.engine)
        val cut = runCatching { action.apply(plan(OFF, ON), TxnId(1)) }
        assertThat(cut.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        assertThat(refusing.overrideOf(sim, "disable_mdt")).isEqualTo("on")
        assertThat(refusing.overrideOf(sim, "supl_xtra_control")).isNull()

        // Before the fix the saved memory made the mode count as on, and the plan was no change.
        val change = action.plan(desired(ON), action.observe(target)) as PlanOutcome.Change
        assertThat(action.apply(change.plan, TxnId(2))).isEqualTo(ApplyResult.Applied(ON))
        assertThat(refusing.overrideOf(sim, "supl_xtra_control")).isEqualTo("mode:off")
    }

    @Test
    fun `turning the mode off for one SIM keeps the member overrides while another SIM has it on`() = runTest {
        val whole = WholePhoneEngine()
        val action = action(engine = whole.engine)
        val second = SimSlot(1)
        fun planOf(slot: SimSlot, from: String, to: String) =
            Plan(Target(CoarseLocationAction.ID, slot), from, false, to, CoarseLocationAction.MECHANISM, true)

        action.apply(planOf(sim, OFF, ON), TxnId(1))
        action.apply(planOf(second, OFF, ON), TxnId(2))
        assertThat(action.apply(planOf(sim, ON, OFF), TxnId(3))).isEqualTo(ApplyResult.Applied(OFF))
        assertThat(whole.overrideOf(second, "disable_mdt")).isEqualTo("on")
        assertThat(action.observe(Target(CoarseLocationAction.ID, sim)).value).isEqualTo(OFF)
        assertThat(action.observe(Target(CoarseLocationAction.ID, second)).value).isNotEqualTo(OFF)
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

        // The result is honest: partly on while a member override is not set.
        assertThat(action.apply(plan(OFF, ON), TxnId(1))).isEqualTo(ApplyResult.Applied(PARTIAL))
        // Without a policy check the refusal counts as a failed write: it waits for the user.
        assertThat(action.memberReasons(sim)).containsExactly("lpp_gating", CoarseLocationAction.REASON_FAILED)
        assertThat(action.plan(desired(ON), action.observe(target))).isEqualTo(PlanOutcome.NoChange)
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
