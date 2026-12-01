package dev.nightjar.mast.ui.protect.home

import dev.nightjar.mast.ui.protect.state.hold.ShieldHold
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.read.DayCount
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.read.ShieldState
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.protect.RecordingPolicyEngine
import dev.nightjar.mast.ui.protect.home.vm.ProtectNotice
import dev.nightjar.mast.ui.protect.home.vm.ProtectUiState
import dev.nightjar.mast.ui.protect.home.vm.ProtectViewModel
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.protect.home.vm.ShieldKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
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
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class ProtectViewModelTest {
    private val today = LocalDate.of(2026, 11, 22)
    private val clock = Clock.fixed(Instant.parse("2026-11-22T10:00:00Z"), ZoneOffset.UTC)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeReader(initial: ProtectionState) : ProtectionStateReader {
        val flow = MutableStateFlow(initial)
        override fun state(): Flow<ProtectionState> = flow
    }

    private fun state(
        level: Level = Level.GUARD,
        shields: List<ShieldState> = listOf(
            ShieldState("block_2g", enabled = true, available = true, blockedThisWeek = 1),
            ShieldState("hide_sim_id", enabled = true, available = false),
        ),
    ) = ProtectionState(
        policies = listOf(PolicyState(SimSlot.DEVICE, level, updatedMs = 1)),
        shields = shields,
        blockedPerDay = listOf(DayCount(today.minusDays(2), 1)),
        updatedMs = 1,
    )

    private fun TestScope.model(
        reader: ProtectionStateReader?,
        engine: PolicyEngineApi? = null,
        holds: Flow<Map<String, ShieldHold>> = flowOf(emptyMap()),
    ) =
        ProtectViewModel(reader, null, clock, flowOf(null), engine, null, holds).also { vm ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        }

    private suspend fun ProtectViewModel.loaded(): ProtectUiState = uiState.first { !it.loading }

    @Test
    fun `no source shows not available yet and never a level`() = runTest {
        val vm = model(reader = null)
        val ui = vm.loaded()
        assertThat(ui.dataAvailable).isFalse()
        assertThat(ui.level).isNull()
        assertThat(ui.week).isNull()
        assertThat(ui.shields.map { it.featureId }).containsExactlyElementsIn(ShieldKey.entries.map { it.featureId })
        assertThat(ui.shields.all { it.availability == ShieldAvailability.NOT_AVAILABLE_YET && !it.on }).isTrue()
        assertThat(ui.shieldsOn).isEqualTo(0)
    }

    @Test
    fun `a shield that is on and refused shows its hold and follows the source without a timer`() = runTest {
        val held = MutableStateFlow<Map<String, ShieldHold>>(emptyMap())
        val vm = model(FakeReader(state()), holds = held)
        assertThat(vm.loaded().shields.first { it.featureId == "block_2g" }.hold).isNull()

        held.value = mapOf("block_2g" to ShieldHold.WAITING_FOR_HOOK)
        val shown = vm.uiState.first { ui -> ui.shields.any { it.hold != null } }
        assertThat(shown.shields.first { it.featureId == "block_2g" }.hold).isEqualTo(ShieldHold.WAITING_FOR_HOOK)

        held.value = emptyMap()
        assertThat(vm.uiState.first { ui -> ui.shields.all { it.hold == null } }.shields).isNotEmpty()
    }

    @Test
    fun `a row that cannot work keeps its own reason and takes no hold`() = runTest {
        val held = flowOf(mapOf("hide_sim_id" to ShieldHold.NOT_READY))
        val ui = model(FakeReader(state()), holds = held).loaded()
        val row = ui.shields.first { it.featureId == "hide_sim_id" }
        assertThat(row.availability).isEqualTo(ShieldAvailability.NOT_ON_THIS_PHONE)
        assertThat(row.hold).isNull()
    }

    @Test
    fun `state maps level, week and shields`() = runTest {
        val vm = model(FakeReader(state()))
        val ui = vm.loaded()
        assertThat(ui.level).isEqualTo(Level.GUARD)
        assertThat(ui.week?.total).isEqualTo(1)
        assertThat(ui.week?.days?.size).isEqualTo(7)
        assertThat(ui.week?.days?.last()?.day).isEqualTo(today)
        assertThat(ui.week?.days?.last()?.count).isNull()
        assertThat(ui.shieldsOn).isEqualTo(1)
    }

    @Test
    fun `level change without a policy engine writes nothing and says why`() = runTest {
        val reader = FakeReader(state())
        val vm = model(reader)
        vm.loaded()
        vm.onSelectLevel(Level.WATCH)
        assertThat(vm.uiState.value.notice).isEqualTo(ProtectNotice.ACTION_NOT_AVAILABLE_YET)
        assertThat(vm.uiState.value.level).isEqualTo(Level.GUARD)
        vm.onNoticeShown()
        assertThat(vm.uiState.value.notice).isNull()
    }

    @Test
    fun `level change goes to the policy engine for every SIM`() = runTest {
        val engine = RecordingPolicyEngine()
        val vm = model(FakeReader(state()), engine = engine)
        vm.loaded()
        vm.onSelectLevel(Level.WATCH)
        assertThat(engine.levels).containsExactly(SimSlot.DEVICE to Level.WATCH)
        assertThat(vm.uiState.value.notice).isNull()
        assertThat(vm.uiState.value.saving).isFalse()
    }

    @Test
    fun `the same level or lockdown as a level writes nothing`() = runTest {
        val engine = RecordingPolicyEngine()
        val vm = model(FakeReader(state(level = Level.GUARD)), engine = engine)
        vm.loaded()
        vm.onSelectLevel(Level.GUARD)
        vm.onSelectLevel(Level.LOCKDOWN)
        assertThat(engine.levels).isEmpty()
        assertThat(vm.uiState.value.notice).isNull()
    }

    @Test
    fun `a failed level change says so`() = runTest {
        val engine = RecordingPolicyEngine().apply { failure = IllegalStateException("store") }
        val vm = model(FakeReader(state()), engine = engine)
        vm.loaded()
        vm.onSelectLevel(Level.WATCH)
        assertThat(vm.uiState.value.notice).isEqualTo(ProtectNotice.CHANGE_FAILED)
        assertThat(vm.uiState.value.level).isEqualTo(Level.GUARD)
    }

    @Test
    fun `lockdown on any slot is the effective level`() = runTest {
        val locked = state().copy(
            policies = listOf(
                PolicyState(
                    SimSlot.DEVICE,
                    Level.WATCH,
                    lockdown = dev.nightjar.mast.core.api.model.policy.ActiveLockdown.oneHour(10),
                    updatedMs = 1,
                ),
            ),
        )
        val ui = model(FakeReader(locked)).loaded()
        assertThat(ui.level).isEqualTo(Level.LOCKDOWN)
        assertThat(ui.lockdownActive).isTrue()
    }
}
