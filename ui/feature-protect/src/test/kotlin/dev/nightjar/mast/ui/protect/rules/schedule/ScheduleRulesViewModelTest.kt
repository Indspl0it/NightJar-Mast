package dev.nightjar.mast.ui.protect.rules.schedule

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.protect.rules.RulesSections
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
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
import java.io.IOException
import java.time.Clock
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduleRulesViewModelTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** An in-memory schedule store with the same limits as the real one. */
    private class FakePort(initial: List<ScheduleRule> = emptyList(), private val max: Int = 32) : ScheduleRulesPort {
        val state = MutableStateFlow(initial)
        var failure: Exception? = null

        override val schedules: Flow<List<ScheduleRule>> = state

        override suspend fun add(days: Set<DayOfWeek>, startMinute: Int, endMinute: Int, level: Level): String? {
            failure?.let { throw it }
            require(days.isNotEmpty() && startMinute != endMinute)
            if (state.value.size >= max) return null
            val id = "schedule-${state.value.size + 1}"
            state.value = state.value + ScheduleRule(id, days, startMinute, endMinute, level, enabled = true)
            return id
        }

        override suspend fun update(rule: ScheduleRule): Boolean {
            failure?.let { throw it }
            val old = state.value.firstOrNull { it.id == rule.id } ?: return false
            val next = rule.copy(level = rule.level ?: old.level)
            state.value = state.value.map { if (it.id == rule.id) next else it }
            return true
        }

        override suspend fun remove(id: String): Boolean {
            failure?.let { throw it }
            val before = state.value
            state.value = before.filterNot { it.id == id }
            return state.value.size != before.size
        }
    }

    private fun TestScope.model(port: ScheduleRulesPort?) = ScheduleRulesViewModel(port).also { vm ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
    }

    private val night = ScheduleRule(
        id = "schedule-1",
        days = setOf(DayOfWeek.SATURDAY),
        startMinute = 23 * 60,
        endMinute = 6 * 60,
        level = Level.GUARD,
        enabled = true,
    )

    @Test
    fun `no store says not available and changes nothing`() = runTest {
        val vm = model(null)
        assertThat(vm.uiState.value.schedules).isNull()
        vm.onAdd()
        assertThat(vm.uiState.value.editor).isNull()
        assertThat(vm.uiState.value.notice).isEqualTo(ScheduleNotice.NOT_AVAILABLE_YET)
    }

    @Test
    fun `a new schedule is saved with the default days, times and level`() = runTest {
        val port = FakePort()
        val vm = model(port)
        vm.uiState.first { it.schedules != null }
        vm.onAdd()
        assertThat(vm.uiState.value.editor).isEqualTo(NEW_SCHEDULE)
        vm.onSave()
        assertThat(port.state.value).hasSize(1)
        val saved = port.state.value.single()
        assertThat(saved.days).isEqualTo(NEW_SCHEDULE.days)
        assertThat(saved.startMinute).isEqualTo(22 * 60)
        assertThat(saved.endMinute).isEqualTo(7 * 60)
        assertThat(saved.level).isEqualTo(Level.LOCKDOWN)
        val ui = vm.uiState.value
        assertThat(ui.editor).isNull()
        assertThat(ui.notice).isEqualTo(ScheduleNotice.SAVED)
        assertThat(ui.schedules?.single()?.number).isEqualTo(1)
    }

    @Test
    fun `the editor changes days, times, level and switch of a saved schedule`() = runTest {
        val port = FakePort(listOf(night))
        val vm = model(port)
        vm.uiState.first { it.schedules?.isNotEmpty() == true }
        vm.onEdit("schedule-1")
        vm.onDay(DayOfWeek.SUNDAY)
        vm.onDay(DayOfWeek.SATURDAY)
        vm.onShiftStart(-SCHEDULE_STEP_MINUTES)
        vm.onShiftEnd(SCHEDULE_STEP_MINUTES * 2)
        vm.onLevel(Level.LOCKDOWN)
        vm.onToggleEnabled("schedule-1", false)
        assertThat(vm.uiState.value.editor?.enabled).isFalse()
        vm.onSave()
        val saved = port.state.value.single()
        assertThat(saved.days).containsExactly(DayOfWeek.SUNDAY)
        assertThat(saved.startMinute).isEqualTo(22 * 60 + 30)
        assertThat(saved.endMinute).isEqualTo(7 * 60)
        assertThat(saved.level).isEqualTo(Level.LOCKDOWN)
        assertThat(saved.enabled).isFalse()
    }

    @Test
    fun `the switch of a window writes at once and keeps days, times and level`() = runTest {
        val port = FakePort(listOf(night))
        val vm = model(port)
        vm.uiState.first { it.schedules?.isNotEmpty() == true }
        vm.onToggleEnabled("schedule-1", false)
        assertThat(port.state.value.single()).isEqualTo(night.copy(enabled = false))
        assertThat(vm.uiState.value.notice).isEqualTo(ScheduleNotice.SAVED)
        assertThat(vm.uiState.value.saving).isFalse()
        assertThat(vm.uiState.value.editor).isNull()
    }

    @Test
    fun `a switch write that fails says failed and changes nothing`() = runTest {
        val port = FakePort(listOf(night))
        val vm = model(port)
        vm.uiState.first { it.schedules?.isNotEmpty() == true }
        port.failure = IOException("disk")
        vm.onToggleEnabled("schedule-1", false)
        assertThat(vm.uiState.value.notice).isEqualTo(ScheduleNotice.FAILED)
        assertThat(vm.uiState.value.saving).isFalse()
        assertThat(port.state.value.single()).isEqualTo(night)
    }

    @Test
    fun `the switch without a store says not available`() = runTest {
        val vm = model(null)
        vm.onToggleEnabled("schedule-1", false)
        assertThat(vm.uiState.value.notice).isEqualTo(ScheduleNotice.NOT_AVAILABLE_YET)
    }

    @Test
    fun `a tap on the open window closes it`() = runTest {
        val vm = model(FakePort(listOf(night)))
        vm.uiState.first { it.schedules?.isNotEmpty() == true }
        vm.onEdit("schedule-1")
        assertThat(vm.uiState.value.editor?.id).isEqualTo("schedule-1")
        vm.onEdit("schedule-1")
        assertThat(vm.uiState.value.editor).isNull()
    }

    @Test
    fun `the default level and the now marker come from the reader and the clock`() = runTest {
        // 2026-11-30 is a Monday.
        val clock = Clock.fixed(Instant.parse("2026-11-30T14:02:00Z"), ZoneOffset.UTC)
        val protection = object : ProtectionStateReader {
            override fun state(): Flow<ProtectionState> = flowOf(
                ProtectionState(
                    policies = listOf(PolicyState(SimSlot.DEVICE, Level.GUARD, updatedMs = 1)),
                    shields = emptyList(),
                    updatedMs = 1,
                ),
            )
        }
        val vm = ScheduleRulesViewModel(FakePort(), protection, clock).also { vm ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        }
        val ui = vm.uiState.value
        assertThat(ui.defaultLevel).isEqualTo(Level.GUARD)
        assertThat(ui.today).isEqualTo(DayOfWeek.MONDAY)
        assertThat(ui.nowMinute).isEqualTo(14 * 60 + 2)
    }

    @Test
    fun `an unreadable level leaves the default unknown`() = runTest {
        val protection = object : ProtectionStateReader {
            override fun state(): Flow<ProtectionState> = flow { throw IllegalStateException("broken") }
        }
        val vm = ScheduleRulesViewModel(FakePort(), protection).also { vm ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        }
        assertThat(vm.uiState.value.defaultLevel).isNull()
    }

    @Test
    fun `times wrap around midnight`() {
        assertThat(shiftMinute(23 * 60 + 30, SCHEDULE_STEP_MINUTES)).isEqualTo(0)
        assertThat(shiftMinute(0, -SCHEDULE_STEP_MINUTES)).isEqualTo(23 * 60 + 30)
    }

    @Test
    fun `no day or the same start and stop saves nothing and says why`() = runTest {
        val port = FakePort(listOf(night))
        val vm = model(port)
        vm.uiState.first { it.schedules?.isNotEmpty() == true }
        vm.onEdit("schedule-1")
        vm.onDay(DayOfWeek.SATURDAY)
        vm.onSave()
        assertThat(vm.uiState.value.notice).isEqualTo(ScheduleNotice.NO_DAYS)
        vm.onDay(DayOfWeek.MONDAY)
        // From 06:00 to 23:00, the start.
        repeat(34) { vm.onShiftEnd(SCHEDULE_STEP_MINUTES) }
        vm.onSave()
        assertThat(vm.uiState.value.notice).isEqualTo(ScheduleNotice.SAME_TIME)
        assertThat(port.state.value.single()).isEqualTo(night)
        assertThat(vm.uiState.value.editor).isNotNull()
    }

    @Test
    fun `a full list and a failed write keep the editor open`() = runTest {
        val full = FakePort(listOf(night), max = 1)
        val vm = model(full)
        vm.uiState.first { it.schedules?.isNotEmpty() == true }
        vm.onAdd()
        vm.onSave()
        assertThat(vm.uiState.value.notice).isEqualTo(ScheduleNotice.FULL)
        assertThat(vm.uiState.value.editor).isNotNull()
        full.failure = IOException("disk")
        vm.onSave()
        assertThat(vm.uiState.value.notice).isEqualTo(ScheduleNotice.FAILED)
        assertThat(vm.uiState.value.saving).isFalse()
    }

    @Test
    fun `delete removes the schedule and closes the editor`() = runTest {
        val port = FakePort(listOf(night))
        val vm = model(port)
        vm.uiState.first { it.schedules?.isNotEmpty() == true }
        vm.onEdit("schedule-1")
        vm.onDelete()
        assertThat(port.state.value).isEmpty()
        assertThat(vm.uiState.value.editor).isNull()
        assertThat(vm.uiState.value.notice).isEqualTo(ScheduleNotice.DELETED)
    }

    @Test
    fun `each trigger row opens its own rules section`() {
        assertThat(RulesSections.forKind(TriggerKind.SCHEDULE)).isEqualTo(RulesSections.SCHEDULE)
        assertThat(RulesSections.forKind(TriggerKind.WIFI)).isEqualTo(RulesSections.WIFI)
        assertThat(RulesSections.forKind(TriggerKind.INCIDENT)).isEqualTo(RulesSections.ATTACK)
        assertThat(RulesSections.forKind(TriggerKind.PLACE)).isEqualTo(Route.Rules.SECTION_PLACES)
    }
}
