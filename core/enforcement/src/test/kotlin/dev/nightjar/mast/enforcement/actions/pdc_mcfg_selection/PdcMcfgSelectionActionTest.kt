package dev.nightjar.mast.enforcement.actions.pdc_mcfg_selection

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.DeviceReadResult
import dev.nightjar.mast.dal.api.provider.extra.ModemConfig
import dev.nightjar.mast.dal.api.provider.extra.ModemConfigId
import dev.nightjar.mast.dal.api.provider.extra.ModemConfigProvider
import dev.nightjar.mast.enforcement.actions.support.InMemoryActionMemoryStore
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File

class PdcMcfgSelectionActionTest {

    /** A fake modem with a list of software configurations and one active configuration. */
    private class FakeConfigs(
        var active: ModemConfigId? = STOCK_ID,
        var listed: List<ModemConfigId> = listOf(STOCK_ID, OTHER_ID),
    ) : ModemConfigProvider {
        override val meta: PluginMeta = PluginMeta(
            id = "fake_modem_configs",
            version = 1,
            apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
            requires = emptySet(),
            provides = setOf(CapabilityId("ctl.pdc.select")),
        )

        /** The answer of the next selection, or null for a normal selection. */
        var answer: ControlResult? = null

        /** True when a selection is accepted but the modem keeps the old configuration. */
        var keepOld: Boolean = false

        val selections = mutableListOf<Pair<ModemConfigId, ModemConfigId?>>()
        val txns = mutableListOf<TxnId>()

        /** True when the configuration list cannot be read. */
        var listFails: Boolean = false

        override suspend fun configs(): DeviceReadResult<List<ModemConfig>> =
            if (listFails) {
                DeviceReadResult.Failed("test")
            } else {
                DeviceReadResult.Known(listed.map { ModemConfig(it, description = "", version = null) })
            }

        override suspend fun activeConfig(): DeviceReadResult<ModemConfigId?> = DeviceReadResult.Known(active)

        override suspend fun select(
            id: ModemConfigId,
            expectedPrevious: ModemConfigId?,
            txn: TxnId,
        ): ControlResult {
            answer?.let { return it }
            if (expectedPrevious != null && active != expectedPrevious) return ControlResult.Refused(RefuseReason.PREV_MISMATCH, "refused_prev_mismatch")
            selections += id to expectedPrevious
            txns += txn
            if (!keepOld) active = id
            return ControlResult.Done(active?.bytes())
        }

        override suspend fun revertSelection(previous: ModemConfigId, txn: TxnId): ControlResult {
            val now = active ?: return ControlResult.Failed("no active configuration")
            return if (now == previous) ControlResult.Done(previous.bytes()) else select(previous, now, txn)
        }
    }

    private val target = Target(PdcMcfgSelectionAction.ID, SimSlot.DEVICE)
    private val memory = InMemoryActionMemoryStore(PdcSelectionMemory())

    private fun action(configs: ModemConfigProvider?) = PdcMcfgSelectionAction(
        configs = configs,
        memory = memory,
        newTxn = { TxnId(99) },
    )

    private suspend fun planTo(action: PdcMcfgSelectionAction, value: String): PlanOutcome =
        action.plan(DesiredState(target, value, "test"), action.observe(target))

    private fun record(prev: String, new: String) = JournalRecord(
        txnId = TxnId(7),
        featureId = PdcMcfgSelectionAction.ID,
        actionId = PdcMcfgSelectionAction.ID,
        mechanism = PdcMcfgSelectionAction.MECHANISM,
        target = "pdc_mcfg_selection/device",
        sim = SimSlot.DEVICE,
        prevValue = prev,
        newValue = new,
        state = JournalState.COMMITTED,
        committedMs = 2_000L,
        trigger = "user",
        begunMs = 1_000,
    )

    @Test
    fun `the feature is hidden outside research mode and off at every level`() {
        val candidates = listOf(File(FEATURE_FILE), File("core/enforcement/$FEATURE_FILE"))
        val text = candidates.first { it.isFile }.readText()
        assertThat(text).contains("research_only: true")
        assertThat(text).contains("watch: \"off\"")
        assertThat(text).contains("guard: \"off\"")
        assertThat(text).contains("lockdown: \"off\"")
    }

    @Test
    fun `a selection is applied, read back and verified`() = runTest {
        val configs = FakeConfigs()
        val action = action(configs)
        assertThat(action.observe(target)).isEqualTo(ActualState(target, STOCK_ID.hex))

        val plan = (planTo(action, OTHER_ID.hex) as PlanOutcome.Change).plan
        assertThat(plan.previousValue).isEqualTo(STOCK_ID.hex)
        assertThat(plan.risky).isTrue()
        assertThat(action.preflight(plan)).isEqualTo(PreflightResult.Ready)

        assertThat(action.apply(plan, TxnId(5))).isEqualTo(ApplyResult.Applied(OTHER_ID.hex))
        assertThat(configs.selections).containsExactly(OTHER_ID to STOCK_ID)
        assertThat(action.verify(plan)).isInstanceOf(VerifyResult.Verified::class.java)
        assertThat(memory.load()?.stock).isEqualTo(STOCK_ID.hex)
    }

    @Test
    fun `a memory that cannot be read counts as empty and the selection applies`() = runTest {
        val configs = FakeConfigs()
        val action = action(configs)
        val plan = (planTo(action, OTHER_ID.hex) as PlanOutcome.Change).plan
        memory.state = null

        assertThat(action.preflight(plan)).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(plan, TxnId(5))).isEqualTo(ApplyResult.Applied(OTHER_ID.hex))
        assertThat(configs.active).isEqualTo(OTHER_ID)
    }

    @Test
    fun `a memory that cannot be written still selects and says the stock ID was not saved`() = runTest {
        val configs = FakeConfigs()
        val action = action(configs)
        val plan = (planTo(action, OTHER_ID.hex) as PlanOutcome.Change).plan
        memory.writable = false

        assertThat(action.apply(plan, TxnId(5))).isEqualTo(ApplyResult.Applied(OTHER_ID.hex, oldValueNotSaved = true))
        assertThat(configs.active).isEqualTo(OTHER_ID)
    }

    @Test
    fun `a revert goes on with a memory that cannot be written`() = runTest {
        val configs = FakeConfigs()
        val action = action(configs)
        val plan = (planTo(action, OTHER_ID.hex) as PlanOutcome.Change).plan
        action.apply(plan, TxnId(5))
        memory.writable = false

        assertThat(action.revert(record(prev = STOCK_ID.hex, new = OTHER_ID.hex))).isEqualTo(RevertResult.Reverted(STOCK_ID.hex))
    }

    @Test
    fun `a read-back of another configuration is a mismatch`() = runTest {
        val configs = FakeConfigs().apply { keepOld = true }
        val action = action(configs)
        val plan = (planTo(action, OTHER_ID.hex) as PlanOutcome.Change).plan

        action.apply(plan, TxnId(5))

        assertThat(action.verify(plan)).isInstanceOf(VerifyResult.Mismatch::class.java)
    }

    @Test
    fun `the revert selects the previous configuration in its own transaction`() = runTest {
        val configs = FakeConfigs()
        val action = action(configs)
        val plan = (planTo(action, OTHER_ID.hex) as PlanOutcome.Change).plan
        action.apply(plan, TxnId(5))

        val result = action.revert(record(prev = STOCK_ID.hex, new = OTHER_ID.hex))

        assertThat(result).isEqualTo(RevertResult.Reverted(STOCK_ID.hex))
        assertThat(configs.active).isEqualTo(STOCK_ID)
        assertThat(configs.txns.last()).isEqualTo(TxnId(99))
        // NightJar holds no change any more.
        assertThat(memory.load()?.stock).isNull()
    }

    @Test
    fun `off goes back to the stock configuration and changes nothing without a change`() = runTest {
        val configs = FakeConfigs()
        val action = action(configs)
        assertThat(planTo(action, PdcMcfgSelectionAction.STOCK)).isEqualTo(PlanOutcome.NoChange)

        val plan = (planTo(action, OTHER_ID.hex) as PlanOutcome.Change).plan
        action.apply(plan, TxnId(5))

        val back = (planTo(action, PdcMcfgSelectionAction.STOCK) as PlanOutcome.Change).plan
        assertThat(back.newValue).isEqualTo(STOCK_ID.hex)
        assertThat(action.apply(back, TxnId(6))).isEqualTo(ApplyResult.Applied(STOCK_ID.hex))
        assertThat(memory.load()?.stock).isNull()
    }

    @Test
    fun `a configuration that an update removed is refused and the active one stays`() = runTest {
        val configs = FakeConfigs()
        val action = action(configs)
        val plan = (planTo(action, OTHER_ID.hex) as PlanOutcome.Change).plan
        configs.listed = listOf(STOCK_ID)

        val result = action.preflight(plan)

        assertThat((result as PreflightResult.Refused).reason).isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        assertThat(configs.selections).isEmpty()
        assertThat(configs.active).isEqualTo(STOCK_ID)
    }

    @Test
    fun `a selection with an unknown previous configuration applies with no expected value and says so`() = runTest {
        val configs = FakeConfigs()
        val action = action(configs)
        val plan = (planTo(action, OTHER_ID.hex) as PlanOutcome.Change).plan
            .copy(previousValue = null, previousUnknown = true)

        assertThat(action.preflight(plan)).isEqualTo(PreflightResult.Ready)
        val result = action.apply(plan, TxnId(1))

        assertThat(result).isInstanceOf(ApplyResult.Applied::class.java)
        assertThat((result as ApplyResult.Applied).oldValueNotSaved).isTrue()
        assertThat(configs.selections).containsExactly(OTHER_ID to null)
    }

    @Test
    fun `a configuration list that cannot be read does not stop the selection`() = runTest {
        val configs = FakeConfigs()
        val action = action(configs)
        val plan = (planTo(action, OTHER_ID.hex) as PlanOutcome.Change).plan
        configs.listFails = true

        assertThat(action.preflight(plan)).isEqualTo(PreflightResult.Ready)
    }

    @Test
    fun `no provider or no active configuration plans or applies nothing`() = runTest {
        val bound = action(FakeConfigs())
        val plan = (planTo(bound, OTHER_ID.hex) as PlanOutcome.Change).plan

        val none = action(null)
        assertThat(none.observe(target)).isEqualTo(ActualState.unknown(target))
        assertThat(none.preflight(plan)).isEqualTo(PreflightResult.Unsupported)

        val empty = action(FakeConfigs(active = null))
        assertThat(empty.observe(target).absent).isTrue()
        assertThat(planTo(empty, OTHER_ID.hex)).isEqualTo(PlanOutcome.Unknown)
    }

    @Test
    fun `off and a named configuration encode, on does not`() {
        assertThat(PdcMcfgSelectionAction.encode("off")).isEqualTo(PdcMcfgSelectionAction.STOCK)
        assertThat(PdcMcfgSelectionAction.encode("mode:cfg_${OTHER_ID.hex}")).isEqualTo(OTHER_ID.hex)
        assertThat(PdcMcfgSelectionAction.encode("mode:cfg_xyz")).isNull()
        assertThat(PdcMcfgSelectionAction.encode("on")).isNull()
    }

    @Test
    fun `the action needs the selection and restart capabilities and costs signalling`() {
        val action = action(FakeConfigs())
        assertThat(action.meta.requires).containsExactly(CapabilityId("ctl.pdc.select"), CapabilityId("ctl.modem.restart"))
        assertThat(action.signallingCost).isTrue()
    }

    private companion object {
        const val FEATURE_FILE = "src/main/assets/features/pdc-mcfg-selection.yaml"
        val STOCK_ID = ModemConfigId("0a0b0c01")
        val OTHER_ID = ModemConfigId("0a0b0c02")
    }
}
