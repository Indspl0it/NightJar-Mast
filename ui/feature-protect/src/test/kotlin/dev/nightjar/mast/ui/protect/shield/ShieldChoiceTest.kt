package dev.nightjar.mast.ui.protect.shield

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.read.ShieldState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.protect.RecordingPolicyEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/** The Level default / On / Off choice of the shield sheet. */
@OptIn(ExperimentalCoroutinesApi::class)
class ShieldChoiceTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun entry(sim: SimSlot, value: String, source: String = "override") =
        DesiredStateEntry(sim, "block_2g", value, source, 1)

    @Test
    fun `no override means the level decides`() {
        assertThat(shieldChoiceOf(emptyList(), "block_2g", null)).isEqualTo(ShieldChoice.LEVEL_DEFAULT)
        assertThat(shieldChoiceOf(listOf(entry(SimSlot.DEVICE, "on", source = "level")), "block_2g", null))
            .isEqualTo(ShieldChoice.LEVEL_DEFAULT)
    }

    @Test
    fun `an override of the SIM wins over an override of the whole phone`() {
        val desired = listOf(entry(SimSlot.DEVICE, "on"), entry(SimSlot(1), "off"))
        assertThat(shieldChoiceOf(desired, "block_2g", 1)).isEqualTo(ShieldChoice.OFF)
        assertThat(shieldChoiceOf(desired, "block_2g", 0)).isEqualTo(ShieldChoice.ON)
        assertThat(shieldChoiceOf(desired, "block_2g", null)).isEqualTo(ShieldChoice.ON)
    }

    @Test
    fun `an override value that is neither on nor off counts as level default`() {
        assertThat(shieldChoiceOf(listOf(entry(SimSlot.DEVICE, "auto:likely_attack")), "block_2g", null))
            .isEqualTo(ShieldChoice.LEVEL_DEFAULT)
    }

    @Test
    fun `choosing On or Off writes that override for the whole phone`() = runTest {
        val engine = RecordingPolicyEngine()
        val reader = object : ProtectionStateReader {
            override fun state(): Flow<ProtectionState> = flowOf(
                ProtectionState(
                    policies = listOf(PolicyState(SimSlot.DEVICE, Level.GUARD, updatedMs = 1)),
                    shields = listOf(ShieldState("block_2g", enabled = true, available = true)),
                    updatedMs = 1,
                ),
            )
        }
        val vm = ShieldSheetViewModel(reader, null, engine = engine)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", null)
        vm.uiState.first { it is ShieldSheetUiState.Ready }
        vm.onChoose(ShieldChoice.OFF)
        assertThat(engine.overrides).containsExactly(Triple(SimSlot.DEVICE, "block_2g", "off"))
        vm.onChoose(ShieldChoice.ON)
        assertThat(engine.overrides.last()).isEqualTo(Triple(SimSlot.DEVICE, "block_2g", "on"))
    }

    @Test
    fun `choosing without a policy engine writes nothing and says so`() = runTest {
        val reader = object : ProtectionStateReader {
            override fun state(): Flow<ProtectionState> = flowOf(
                ProtectionState(
                    policies = emptyList(),
                    shields = listOf(ShieldState("block_2g", enabled = true, available = true)),
                    updatedMs = 1,
                ),
            )
        }
        val vm = ShieldSheetViewModel(reader, null)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", null)
        vm.uiState.first { it is ShieldSheetUiState.Ready }
        vm.onChoose(ShieldChoice.ON)
        val ready = vm.uiState.first { it is ShieldSheetUiState.Ready && it.notice != null } as ShieldSheetUiState.Ready
        assertThat(ready.notice).isEqualTo(ShieldNotice.NOT_AVAILABLE_YET)
    }

    @Test
    fun `a scope for a SIM that is not in the phone is ignored`() = runTest {
        val reader = object : ProtectionStateReader {
            override fun state(): Flow<ProtectionState> = flowOf(
                ProtectionState(
                    policies = listOf(SimSlot(0), SimSlot(1)).map { PolicyState(it, Level.GUARD, updatedMs = 1) },
                    shields = listOf(ShieldState("block_2g", enabled = true, available = true)),
                    updatedMs = 1,
                ),
            )
        }
        val vm = ShieldSheetViewModel(reader, null)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", null)
        vm.uiState.first { it is ShieldSheetUiState.Ready && it.simNumbers == listOf(1, 2) }
        vm.onScope(5)
        assertThat((vm.uiState.value as ShieldSheetUiState.Ready).scopeSim).isNull()
        vm.onScope(2)
        assertThat((vm.uiState.first { it is ShieldSheetUiState.Ready && it.scopeSim == 2 } as ShieldSheetUiState.Ready).scopeSim)
            .isEqualTo(2)
    }
}
