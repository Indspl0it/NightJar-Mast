package dev.nightjar.mast.app.wiring.schedule

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.policy.triggers.schedule.FileScheduleStore
import dev.nightjar.mast.policy.triggers.schedule.Schedule
import dev.nightjar.mast.policy.triggers.schedule.ScheduleTarget
import dev.nightjar.mast.ui.protect.rules.schedule.ScheduleRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.DayOfWeek
import java.time.LocalTime

@OptIn(ExperimentalCoroutinesApi::class)
class StoreScheduleRulesPortTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun store(): FileScheduleStore =
        FileScheduleStore(File(folder.root, "schedules.json"), UnconfinedTestDispatcher())

    @Test
    fun `add stores a level schedule with the first free ID`() = runTest {
        val store = store()
        val port = StoreScheduleRulesPort(store)
        val id = port.add(setOf(DayOfWeek.MONDAY), 22 * 60, 7 * 60, Level.LOCKDOWN)
        assertThat(id).isEqualTo("schedule-1")
        val saved = store.schedules.first().single()
        assertThat(saved.start).isEqualTo(LocalTime.of(22, 0))
        assertThat(saved.end).isEqualTo(LocalTime.of(7, 0))
        assertThat(saved.target).isEqualTo(ScheduleTarget.ToLevel(Level.LOCKDOWN))
        assertThat(port.add(setOf(DayOfWeek.TUESDAY), 60, 120, Level.GUARD)).isEqualTo("schedule-2")
        assertThat(port.schedules.first().map { it.id }).containsExactly("schedule-1", "schedule-2").inOrder()
    }

    @Test
    fun `update keeps a shield set when the screen gives no level`() = runTest {
        val store = store()
        val shields = ScheduleTarget.ToValues(mapOf("block_2g" to PresetValue.On))
        store.put(Schedule("work", setOf(DayOfWeek.FRIDAY), LocalTime.of(9, 0), LocalTime.of(17, 0), shields))
        val port = StoreScheduleRulesPort(store)
        val rule = ScheduleRule("work", setOf(DayOfWeek.SATURDAY), 10 * 60, 18 * 60, level = null, enabled = false)
        assertThat(port.update(rule)).isTrue()
        val saved = store.schedules.first().single()
        assertThat(saved.target).isEqualTo(shields)
        assertThat(saved.days).containsExactly(DayOfWeek.SATURDAY)
        assertThat(saved.enabled).isFalse()
        assertThat(port.update(rule.copy(id = "gone"))).isFalse()
    }

    @Test
    fun `remove deletes the schedule`() = runTest {
        val store = store()
        val port = StoreScheduleRulesPort(store)
        val id = port.add(setOf(DayOfWeek.MONDAY), 0, 60, Level.WATCH)
        assertThat(port.remove(requireNotNull(id))).isTrue()
        assertThat(port.remove(id)).isFalse()
        assertThat(store.schedules.first()).isEmpty()
    }
}
