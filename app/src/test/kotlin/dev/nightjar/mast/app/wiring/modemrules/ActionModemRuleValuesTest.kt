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

    @Test
    fun `actions of one feature must agree, and a per-SIM feature reads the first slot`() = runTest {
        val first = Action("a", "01")
        val values = reader(first, Action("a", "00"), Action("b", "01"), Action("b", "01"))
        assertThat(values.current("a", perSim = true)).isEqualTo(ModemRuleValue.CUSTOM)
        assertThat(values.current("b", perSim = false)).isEqualTo(ModemRuleValue.ON)
        assertThat(first.targets.single()).isEqualTo(Target("a", SimSlot(0)))
    }
}
