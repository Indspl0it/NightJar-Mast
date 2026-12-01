package dev.nightjar.mast.ui.protect.lockdown

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.LockdownReport
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.protect.RecordingPolicyEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LockdownViewModelTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun reader(simCount: Int = 2) = object : ProtectionStateReader {
        override fun state(): Flow<ProtectionState> = flowOf(
            ProtectionState(
                policies = listOf(PolicyState(SimSlot.DEVICE, Level.GUARD, updatedMs = 1)) +
                    (0 until simCount).map { PolicyState(SimSlot(it), Level.GUARD, updatedMs = 1) },
                shields = emptyList(),
                updatedMs = 1,
            ),
        )
    }

    private fun TestScope.model(
        reader: ProtectionStateReader?,
        engine: PolicyEngineApi? = null,
    ) = LockdownViewModel(reader, engine).also { vm ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
    }

    @Test
    fun `columns follow the level model and hide unproven unknown towers`() {
        val state = LockdownUiState()
        assertThat(state.keepsWorking)
            .containsExactly(KeepsWorking.CALLS_4G_5G, KeepsWorking.MOBILE_DATA)
            .inOrder()
        assertThat(state.stops).containsExactly(Stops.TWO_G_THREE_G, Stops.UNENCRYPTED_LINKS).inOrder()
        assertThat(lockdownStops(unknownTowersProven = true)).contains(Stops.UNKNOWN_TOWERS)
        assertThat(state.durations)
            .containsExactly(LockdownEnd.ONE_HOUR, LockdownEnd.HERE, LockdownEnd.UNTIL_STOPPED)
            .inOrder()
    }

    @Test
    fun `lock down without a policy engine writes nothing and says why`() = runTest {
        val vm = model(reader())
        vm.uiState.first()
        vm.onLockDown()
        assertThat(vm.uiState.value.note).isEqualTo(LockdownNote.NOT_AVAILABLE_YET)
    }

    @Test
    fun `lock down starts a lockdown on the SIM of the sheet and closes the sheet`() = runTest {
        val engine = RecordingPolicyEngine()
        val vm = model(reader(), engine)
        vm.show(1)
        vm.onSelectDuration(2)
        vm.uiState.first()
        vm.onLockDown()
        assertThat(engine.lockdowns).containsExactly(SimSlot(1) to LockdownEnd.UNTIL_STOPPED)
        assertThat(vm.uiState.value.titleNumber).isEqualTo(2)
        assertThat(vm.uiState.value.done).isTrue()
        assertThat(vm.uiState.value.saving).isFalse()
        vm.onLockDown()
        assertThat(engine.lockdowns).hasSize(1)
    }

    @Test
    fun `with one SIM or no SIM the sheet is for the whole phone`() = runTest {
        for (count in 0..1) {
            val engine = RecordingPolicyEngine()
            val vm = model(reader(simCount = count), engine)
            vm.show(0)
            vm.uiState.first()
            assertThat(vm.uiState.value.titleNumber).isNull()
            vm.onLockDown()
            assertThat(engine.lockdowns).containsExactly(null to LockdownEnd.ONE_HOUR)
        }
    }

    @Test
    fun `a sheet for a SIM that is not in the phone is for the whole phone`() = runTest {
        val engine = RecordingPolicyEngine()
        val vm = model(reader(simCount = 2), engine)
        vm.show(5)
        vm.uiState.first()
        vm.onLockDown()
        assertThat(engine.lockdowns).containsExactly(null to LockdownEnd.ONE_HOUR)
    }

    @Test
    fun `an unknown state does not block lock down for all SIMs`() = runTest {
        val engine = RecordingPolicyEngine()
        val vm = model(null, engine)
        assertThat(vm.uiState.first { it.simIndex == null }.titleNumber).isNull()
        vm.onLockDown()
        assertThat(engine.lockdowns).containsExactly(null to LockdownEnd.ONE_HOUR)
    }

    @Test
    fun `a failed lock down says so and keeps the sheet open`() = runTest {
        val engine = RecordingPolicyEngine().apply { failure = IllegalStateException("not saved") }
        val vm = model(reader(), engine)
        vm.uiState.first()
        vm.onLockDown()
        assertThat(vm.uiState.value.note).isEqualTo(LockdownNote.FAILED)
        assertThat(vm.uiState.value.done).isFalse()
    }

    @Test
    fun `here with a policy engine explains when lockdown stops`() = runTest {
        val vm = model(reader(), RecordingPolicyEngine())
        vm.onSelectDuration(1)
        assertThat(vm.uiState.value.note).isEqualTo(LockdownNote.HERE_INFO)
    }

    @Test
    fun `here shows that no place exists and other chips clear the note`() = runTest {
        val vm = model(reader())
        vm.onSelectDuration(1)
        assertThat(vm.uiState.value.selected).isEqualTo(1)
        assertThat(vm.uiState.value.note).isEqualTo(LockdownNote.HERE_NOT_AVAILABLE)
        vm.onSelectDuration(2)
        assertThat(vm.uiState.value.note).isNull()
        vm.onSelectDuration(9)
        assertThat(vm.uiState.value.selected).isEqualTo(2)
    }

    @Test
    fun `showing the sheet again after a finished lockdown clears done and the chosen duration`() = runTest {
        val engine = RecordingPolicyEngine()
        val vm = model(reader(), engine)
        vm.show(null)
        vm.onSelectDuration(2)
        vm.uiState.first()
        vm.onLockDown()
        assertThat(vm.uiState.value.done).isTrue()
        vm.show(null)
        assertThat(vm.uiState.value.done).isFalse()
        assertThat(vm.uiState.value.selected).isEqualTo(0)
        assertThat(vm.uiState.value.saving).isFalse()
        assertThat(vm.uiState.value.note).isNull()
        vm.onLockDown()
        assertThat(engine.lockdowns).hasSize(2)
        assertThat(vm.uiState.value.done).isTrue()
    }

    @Test
    fun `failed and waiting changes keep the sheet open and are listed`() = runTest {
        val engine = RecordingPolicyEngine().apply {
            lockdownReports = listOf(
                LockdownReport(SimSlot(0), applied = listOf("a"), failed = listOf("block_2g"), pending = listOf("require_encryption")),
                LockdownReport(SimSlot(1), failed = listOf("block_2g"), pending = listOf("block_2g", "other")),
            )
        }
        val vm = model(reader(), engine)
        val opening = vm.show(null)
        vm.uiState.first()
        vm.onLockDown()
        val state = vm.uiState.value
        assertThat(state.done).isFalse()
        assertThat(state.saving).isFalse()
        assertThat(state.opening).isEqualTo(opening)
        assertThat(state.issues.failed).containsExactly("block_2g")
        assertThat(state.issues.pending).containsExactly("require_encryption", "other").inOrder()
    }

    @Test
    fun `a lockdown with no issues is done and shows no list`() = runTest {
        val vm = model(reader(), RecordingPolicyEngine().apply { lockdownReports = listOf(LockdownReport(SimSlot(0), applied = listOf("a"))) })
        vm.show(null)
        vm.uiState.first()
        vm.onLockDown()
        assertThat(vm.uiState.value.done).isTrue()
        assertThat(vm.uiState.value.issues.none).isTrue()
    }

    @Test
    fun `showing the sheet again clears the issues`() = runTest {
        val engine = RecordingPolicyEngine().apply {
            lockdownReports = listOf(LockdownReport(SimSlot(0), failed = listOf("block_2g")))
        }
        val vm = model(reader(), engine)
        vm.show(null)
        vm.uiState.first()
        vm.onLockDown()
        assertThat(vm.uiState.value.issues.none).isFalse()
        vm.show(null)
        assertThat(vm.uiState.value.issues.none).isTrue()
    }
}
