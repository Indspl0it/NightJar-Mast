package dev.nightjar.mast.ui.protect.lockdown

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.LockdownReport
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.protect.RecordingPolicyEngine
import dev.nightjar.mast.ui.protect.shield.ShieldVoiceHold
import dev.nightjar.mast.ui.protect.shield.ShieldVoiceHolds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/** End lockdown and Cancel lockdown from the sheet, the call-held state and the voice line inputs. */
@OptIn(ExperimentalCoroutinesApi::class)
class LockdownEndAndVoiceTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val reader = object : ProtectionStateReader {
        override fun state(): Flow<ProtectionState> = flowOf(
            ProtectionState(
                policies = listOf(
                    PolicyState(SimSlot.DEVICE, Level.GUARD, updatedMs = 1),
                    PolicyState(SimSlot(0), Level.GUARD, updatedMs = 1),
                    PolicyState(SimSlot(1), Level.GUARD, updatedMs = 1),
                ),
                shields = emptyList(),
                updatedMs = 1,
            ),
        )
    }

    private class Calls(initial: CallActivity) : CallContext {
        val flow = MutableStateFlow(initial)
        override val state: StateFlow<CallActivity> = flow
        override val ended: SharedFlow<Unit> = MutableSharedFlow()
    }

    private class Holds : ShieldVoiceHolds {
        val bySim = MutableStateFlow<Map<Int, ShieldVoiceHold>>(emptyMap())
        val asked = mutableListOf<Pair<String, Int?>>()
        override fun hold(featureId: String, simIndex: Int?): Flow<ShieldVoiceHold?> {
            asked += featureId to simIndex
            return bySim.map { it[simIndex] }
        }
    }

    /** An engine whose end waits for [gate], to hold a second tap while the first end runs. */
    private class SlowEnd(private val gate: CompletableDeferred<Unit>) : PolicyEngineApi by RecordingPolicyEngine() {
        var ends = 0
        override suspend fun endLockdown(): List<LockdownReport> {
            ends++
            gate.await()
            return emptyList()
        }
    }

    private fun TestScope.model(
        engine: PolicyEngineApi? = RecordingPolicyEngine(),
        calls: CallContext = CallContext.NONE,
        holds: ShieldVoiceHolds? = null,
    ) = LockdownViewModel(reader, engine, null, null, calls, holds).also { vm ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
    }

    @Test
    fun `end lockdown ends through the engine and closes the sheet`() = runTest {
        val engine = RecordingPolicyEngine()
        val vm = model(engine)
        val opening = vm.show(null)
        vm.onEndLockdown()
        val ui = vm.uiState.first { it.done }
        assertThat(ui.opening).isEqualTo(opening)
        assertThat(ui.ending).isFalse()
        assertThat(engine.endCalls).isEqualTo(1)
    }

    @Test
    fun `a failed end keeps the sheet open and says so`() = runTest {
        val engine = RecordingPolicyEngine().apply { failure = IllegalStateException("end failed") }
        val vm = model(engine)
        vm.show(null)
        vm.onEndLockdown()
        val ui = vm.uiState.first { it.note != null }
        assertThat(ui.note).isEqualTo(LockdownNote.END_FAILED)
        assertThat(ui.done).isFalse()
        assertThat(ui.ending).isFalse()
    }

    @Test
    fun `end with no engine says not available and changes nothing`() = runTest {
        val vm = model(engine = null)
        vm.show(null)
        vm.onEndLockdown()
        assertThat(vm.uiState.value.note).isEqualTo(LockdownNote.NOT_AVAILABLE_YET)
        assertThat(vm.uiState.value.done).isFalse()
    }

    @Test
    fun `a second tap while the end runs sends no second end`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val engine = SlowEnd(gate)
        val vm = model(engine)
        vm.show(null)
        vm.onEndLockdown()
        assertThat(vm.uiState.value.ending).isTrue()
        vm.onEndLockdown()
        gate.complete(Unit)
        vm.uiState.first { it.done }
        assertThat(engine.ends).isEqualTo(1)
    }

    @Test
    fun `pending changes during a call show the call-held sheet`() = runTest {
        val calls = Calls(CallActivity.CALL)
        val engine = RecordingPolicyEngine().apply {
            lockdownReports = listOf(
                LockdownReport(SimSlot(0), applied = listOf("block_2g"), pending = listOf("block_3g")),
            )
        }
        val vm = model(engine, calls)
        vm.show(null)
        vm.onLockDown()
        val ui = vm.uiState.first { !it.issues.none }
        assertThat(ui.heldByCall).isTrue()
        assertThat(ui.issues.applied).containsExactly(AppliedGroup(0, listOf("block_2g")))
        assertThat(engine.lockdowns.single().second).isEqualTo(LockdownEnd.ONE_HOUR)

        calls.flow.value = CallActivity.IDLE
        assertThat(vm.uiState.value.heldByCall).isFalse()
        assertThat(vm.uiState.value.issues.pending).containsExactly("block_3g")
    }

    @Test
    fun `voice holds come from the 2G block of each SIM`() = runTest {
        val holds = Holds()
        val vm = model(holds = holds)
        assertThat(vm.uiState.value.voiceKnown).isTrue()
        assertThat(vm.uiState.value.voiceHolds).isEmpty()
        assertThat(holds.asked).containsExactly("block_2g" to 0, "block_2g" to 1)

        holds.bySim.value = mapOf(1 to ShieldVoiceHold.VOLTE_OFF_BY_USER)
        assertThat(vm.uiState.value.voiceHolds).containsExactly(1, ShieldVoiceHold.VOLTE_OFF_BY_USER)
    }

    @Test
    fun `no voice hold source gives no voice line input`() = runTest {
        val vm = model()
        assertThat(vm.uiState.value.voiceKnown).isFalse()
        assertThat(vm.uiState.value.voiceHolds).isEmpty()
    }
}
