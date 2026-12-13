package dev.nightjar.mast.app.wiring.modemrules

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
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.runtime.PartialStateAction
import dev.nightjar.mast.policy.reconcile.diff.DesiredEncoder
import dev.nightjar.mast.ui.protect.rules.modem.ModemRuleValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ActionModemRuleValuesTest {
    /** An action whose setting holds [value]: "01" is on, "00" is off. A null value cannot be read. */
    private class Action(
        override val featureId: String,
        private val value: String?,
        private val slowMs: Long = 0,
        private val failing: Boolean = false,
    ) : ActionPlugin {
        override val meta = PluginMeta(featureId, 1, CORE_API_LEVEL..CORE_API_LEVEL, emptySet(), emptySet())
        override val signallingCost = false
        val targets = mutableListOf<Target>()

        override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind("test")

        override suspend fun observe(target: Target): ActualState {
            targets += target
            if (slowMs > 0) delay(slowMs)
            check(!failing) { "read failed" }
            return if (value == null) ActualState.unknown(target) else ActualState(target, value, absent = false)
        }

        override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome =
            PlanOutcome.of(desired, actual, "test")

        override suspend fun preflight(plan: Plan): PreflightResult = error("never called")

        override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = error("never called")

        override suspend fun verify(plan: Plan): VerifyResult = error("never called")

        override suspend fun revert(record: JournalRecord): RevertResult = error("never called")
    }

    private val encoder = DesiredEncoder { _, entry ->
        when (entry.value) {
            "on" -> "01"
            "off" -> "00"
            else -> null
        }
    }

    private fun reader(vararg actions: ActionPlugin) = ActionModemRuleValues({ actions.toList() }, encoder, timeoutMs = 1_000)

    @Test
    fun `the value is on, off or custom from the plans of the action`() = runTest {
        val values = reader(Action("a", "01"), Action("b", "00"), Action("c", "07"))
        assertThat(values.current("a", perSim = false)).isEqualTo(ModemRuleValue.ON)
        assertThat(values.current("b", perSim = false)).isEqualTo(ModemRuleValue.OFF)
        assertThat(values.current("c", perSim = false)).isEqualTo(ModemRuleValue.CUSTOM)
    }

    @Test
    fun `a value that cannot be read, a failed or slow read, or no action is unknown`() = runTest {
        val values = reader(Action("a", null), Action("b", "01", failing = true), Action("c", "01", slowMs = 5_000))
        assertThat(values.current("a", perSim = false)).isEqualTo(ModemRuleValue.UNKNOWN)
        assertThat(values.current("b", perSim = false)).isEqualTo(ModemRuleValue.UNKNOWN)
        assertThat(values.current("c", perSim = false)).isEqualTo(ModemRuleValue.UNKNOWN)
        assertThat(values.current("none", perSim = false)).isEqualTo(ModemRuleValue.UNKNOWN)
    }

    /** An action that holds its value per SIM slot, as the reconciler writes it: [on] slots read "01", others "00". */
    private class SlotAction(override val featureId: String, private val on: Set<SimSlot>) : ActionPlugin {
        override val meta = PluginMeta(featureId, 1, CORE_API_LEVEL..CORE_API_LEVEL, emptySet(), emptySet())
        override val signallingCost = false
        val targets = mutableListOf<Target>()

        override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind("test")

        override suspend fun observe(target: Target): ActualState {
            targets += target
            return ActualState(target, if (target.sim in on) "01" else "00", absent = false)
        }

        override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome =
            PlanOutcome.of(desired, actual, "test")

        override suspend fun preflight(plan: Plan): PreflightResult = error("never called")

        override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = error("never called")

        override suspend fun verify(plan: Plan): VerifyResult = error("never called")

        override suspend fun revert(record: JournalRecord): RevertResult = error("never called")
    }

    /** A group setting: "02" is partly on, and turning it on while partly on changes nothing more. */
    private class GroupAction(override val featureId: String, private val value: String) : ActionPlugin, PartialStateAction {
        override val partialValue = "02"
        override val meta = PluginMeta(featureId, 1, CORE_API_LEVEL..CORE_API_LEVEL, emptySet(), emptySet())
        override val signallingCost = false

        override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind("test")

        override suspend fun observe(target: Target): ActualState = ActualState(target, value, absent = false)

        override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
            val on = actual.value != "00"
            return if ((desired.value == "01") == on) PlanOutcome.NoChange else PlanOutcome.of(desired, actual, "test")
        }

        override suspend fun preflight(plan: Plan): PreflightResult = error("never called")

        override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = error("never called")

        override suspend fun verify(plan: Plan): VerifyResult = error("never called")

        override suspend fun revert(record: JournalRecord): RevertResult = error("never called")
    }

    @Test
    fun `a group setting that is on with a part missing reads partly on, and on only when complete`() = runTest {
        val slots = listOf(SimSlot(0), SimSlot(1))
        val partial = ActionModemRuleValues({ listOf(GroupAction("coarse_location", "02")) }, encoder, { slots }, timeoutMs = 1_000)
        assertThat(partial.current("coarse_location", perSim = false)).isEqualTo(ModemRuleValue.PARTIAL)
        val complete = ActionModemRuleValues({ listOf(GroupAction("coarse_location", "01")) }, encoder, { slots }, timeoutMs = 1_000)
        assertThat(complete.current("coarse_location", perSim = false)).isEqualTo(ModemRuleValue.ON)
        val off = ActionModemRuleValues({ listOf(GroupAction("coarse_location", "00")) }, encoder, { slots }, timeoutMs = 1_000)
        assertThat(off.current("coarse_location", perSim = false)).isEqualTo(ModemRuleValue.OFF)
    }

    /** An action with nothing to do for on or off now, as the tower avoid action with no untrusted tower: it plans no change. */
    private class IdleAction(override val featureId: String, private val value: String) : ActionPlugin {
        override val meta = PluginMeta(featureId, 1, CORE_API_LEVEL..CORE_API_LEVEL, emptySet(), emptySet())
        override val signallingCost = false

        override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind("test")

        override suspend fun observe(target: Target): ActualState = ActualState(target, value, absent = false)

        override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome = PlanOutcome.NoChange

        override suspend fun preflight(plan: Plan): PreflightResult = error("never called")

        override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = error("never called")

        override suspend fun verify(plan: Plan): VerifyResult = error("never called")

        override suspend fun revert(record: JournalRecord): RevertResult = error("never called")
    }

    @Test
    fun `a value 02 of an action without a partial state is never partly on`() = runTest {
        val slots = listOf(SimSlot(0), SimSlot(1))
        // Before the fix the tower avoid row read partly on while its sheet and journal said off.
        val other = ActionModemRuleValues({ listOf(IdleAction("auto_tower_avoid", "02")) }, encoder, { slots }, timeoutMs = 1_000)
        assertThat(other.current("auto_tower_avoid", perSim = false)).isEqualTo(ModemRuleValue.CUSTOM)
        val off = ActionModemRuleValues({ listOf(IdleAction("auto_tower_avoid", "00")) }, encoder, { slots }, timeoutMs = 1_000)
        assertThat(off.current("auto_tower_avoid", perSim = false)).isEqualTo(ModemRuleValue.OFF)
        val on = ActionModemRuleValues({ listOf(IdleAction("auto_tower_avoid", "01")) }, encoder, { slots }, timeoutMs = 1_000)
        assertThat(on.current("auto_tower_avoid", perSim = false)).isEqualTo(ModemRuleValue.ON)
    }

    @Test
    fun `a whole-phone feature applied on every bound SIM slot reads on, not the device target`() = runTest {
        // The reconciler applied the feature on SIM 1 and SIM 2; the device target was never written.
        val coarse = SlotAction("coarse_location", on = setOf(SimSlot(0), SimSlot(1)))
        val slots = listOf(SimSlot(0), SimSlot(1), SimSlot.DEVICE)
        val values = ActionModemRuleValues({ listOf(coarse) }, encoder, { slots }, timeoutMs = 1_000)
        assertThat(values.current("coarse_location", perSim = false)).isEqualTo(ModemRuleValue.ON)
        assertThat(coarse.targets.map { it.sim }.toSet()).containsExactly(SimSlot(0), SimSlot(1))
    }

    @Test
    fun `a whole-phone feature that differs between SIM slots is custom`() = runTest {
        val coarse = SlotAction("coarse_location", on = setOf(SimSlot(1)))
        val values = ActionModemRuleValues({ listOf(coarse) }, encoder, { listOf(SimSlot(0), SimSlot(1)) }, timeoutMs = 1_000)
        assertThat(values.current("coarse_location", perSim = false)).isEqualTo(ModemRuleValue.CUSTOM)
    }

    @Test
    fun `a per-SIM feature reads the first bound slot, and no bound slot reads the device target`() = runTest {
        val second = SlotAction("block_2g", on = setOf(SimSlot(1)))
        val values = ActionModemRuleValues({ listOf(second) }, encoder, { listOf(SimSlot(1)) }, timeoutMs = 1_000)
        assertThat(values.current("block_2g", perSim = true)).isEqualTo(ModemRuleValue.ON)
        val device = SlotAction("disable_mdt", on = setOf(SimSlot.DEVICE))
        val unbound = ActionModemRuleValues({ listOf(device) }, encoder, timeoutMs = 1_000)
        assertThat(unbound.current("disable_mdt", perSim = false)).isEqualTo(ModemRuleValue.ON)
        assertThat(device.targets.single().sim).isEqualTo(SimSlot.DEVICE)
    }

    @Test
    fun `actions of one feature must agree, and a per-SIM feature reads the first slot`() = runTest {
        val first = Action("a", "01")
        val values = reader(first, Action("a", "00"), Action("b", "01"), Action("b", "01"))
        assertThat(values.current("a", perSim = true)).isEqualTo(ModemRuleValue.CUSTOM)
        assertThat(values.current("b", perSim = false)).isEqualTo(ModemRuleValue.ON)
        assertThat(first.targets.single()).isEqualTo(Target("a", SimSlot(0)))
    }
}
