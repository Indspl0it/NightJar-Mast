package dev.nightjar.mast.ui.protect.rules.attack

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.protect.RecordingPolicyEngine
import dev.nightjar.mast.ui.protect.rules.overrides.OverrideNotice
import dev.nightjar.mast.ui.protect.rules.overrides.RuleOverridesPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
class AttackRulesViewModelTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeOverrides(initial: Map<String, String> = emptyMap()) : RuleOverridesPort {
        val state = MutableStateFlow(initial)
        override val overrides: Flow<Map<String, String>> = state
    }

    private fun TestScope.model(engine: RecordingPolicyEngine?, port: RuleOverridesPort?) =
        AttackRulesViewModel(engine, port).also { vm ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        }

    @Test
    fun `both rules read as off while no override is stored`() = runTest {
        val vm = model(RecordingPolicyEngine(), FakeOverrides())
        val rows = vm.uiState.first { state -> state.rules.rows.all { it.known } }.rules.rows
        assertThat(rows.map { it.featureId }).containsExactly(LOCKDOWN_ON_ATTACK, AIRPLANE_ON_ATTACK).inOrder()
        assertThat(rows.map { it.selected }).containsExactly(VALUE_OFF, VALUE_OFF)
    }

    @Test
    fun `turning lock down on attack on writes the override for the whole phone`() = runTest {
        val engine = RecordingPolicyEngine()
        val port = FakeOverrides()
        val vm = model(engine, port)
        vm.onChoice(LOCKDOWN_ON_ATTACK, VALUE_ON)
        assertThat(engine.overrides).containsExactly(Triple(SimSlot.DEVICE, LOCKDOWN_ON_ATTACK, VALUE_ON))
        assertThat(vm.uiState.value.rules.notice).isEqualTo(OverrideNotice.SAVED)
        port.state.value = mapOf(LOCKDOWN_ON_ATTACK to VALUE_ON)
        val row = vm.uiState.value.rules.rows.first { it.featureId == LOCKDOWN_ON_ATTACK }
        assertThat(row.selected).isEqualTo(VALUE_ON)
    }

    @Test
    fun `airplane mode opt-in writes the automatic value`() = runTest {
        val engine = RecordingPolicyEngine()
        val vm = model(engine, FakeOverrides(mapOf(AIRPLANE_ON_ATTACK to VALUE_OFF)))
        vm.onChoice(AIRPLANE_ON_ATTACK, VALUE_AUTO)
        assertThat(engine.overrides).containsExactly(Triple(SimSlot.DEVICE, AIRPLANE_ON_ATTACK, VALUE_AUTO))
    }

    @Test
    fun `a refused write says so and the row keeps the stored value`() = runTest {
        val engine = RecordingPolicyEngine().apply { failure = IllegalStateException("not on this phone") }
        val vm = model(engine, FakeOverrides())
        vm.onChoice(AIRPLANE_ON_ATTACK, VALUE_AUTO)
        assertThat(vm.uiState.value.rules.notice).isEqualTo(OverrideNotice.FAILED)
        val row = vm.uiState.value.rules.rows.first { it.featureId == AIRPLANE_ON_ATTACK }
        assertThat(row.selected).isEqualTo(VALUE_OFF)
        vm.onNoticeShown()
        assertThat(vm.uiState.value.rules.notice).isNull()
    }

    @Test
    fun `no engine changes nothing and says why`() = runTest {
        val vm = model(null, null)
        vm.onChoice(LOCKDOWN_ON_ATTACK, VALUE_ON)
        assertThat(vm.uiState.value.rules.notice).isEqualTo(OverrideNotice.NOT_AVAILABLE_YET)
        assertThat(vm.uiState.value.rules.rows.none { it.known }).isTrue()
    }
}
