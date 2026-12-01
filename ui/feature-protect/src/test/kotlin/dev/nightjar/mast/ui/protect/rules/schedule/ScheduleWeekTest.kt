package dev.nightjar.mast.ui.protect.rules.schedule

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.ui.design.chart.time.LevelWindow
import dev.nightjar.mast.ui.design.chart.time.ProtectionLevel
import java.time.DayOfWeek
import org.junit.Test

class ScheduleWeekTest {
    private fun rule(
        days: Set<DayOfWeek>,
        start: Int,
        end: Int,
        level: Level? = Level.LOCKDOWN,
        enabled: Boolean = true,
    ) = ScheduleRule("r", days, start, end, level, enabled)

    private fun week(rules: List<ScheduleRule>) = scheduleWeek(
        rules = rules,
        defaultLevel = ProtectionLevel.Guard,
        today = DayOfWeek.WEDNESDAY,
        nowMinute = 14 * 60,
        dayLabel = { it.name.take(3) },
    )

    @Test
    fun `the week has seven days from Monday with the day labels`() {
        val data = week(emptyList())
        assertThat(data.days.map { it.label })
            .containsExactly("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN").inOrder()
        assertThat(data.days.all { it.windows.isEmpty() }).isTrue()
        assertThat(data.defaultLevel).isEqualTo(ProtectionLevel.Guard)
    }

    @Test
    fun `today and the now minute are passed to the chart`() {
        val data = week(emptyList())
        assertThat(data.days.filter { it.today }.map { it.label }).containsExactly("WED")
        assertThat(data.nowMinute).isEqualTo(14 * 60)
    }

    @Test
    fun `a window on one day stays on that day`() {
        val data = week(listOf(rule(setOf(DayOfWeek.TUESDAY), 9 * 60, 17 * 60)))
        assertThat(data.days[1].windows).containsExactly(LevelWindow(9 * 60, 17 * 60, ProtectionLevel.Lockdown))
        assertThat(data.days.filterIndexed { i, _ -> i != 1 }.all { it.windows.isEmpty() }).isTrue()
    }

    @Test
    fun `a window over midnight ends the day and goes on the next day`() {
        val data = week(listOf(rule(setOf(DayOfWeek.FRIDAY), 23 * 60, 6 * 60)))
        assertThat(data.days[4].windows).containsExactly(LevelWindow(23 * 60, 1_440, ProtectionLevel.Lockdown))
        assertThat(data.days[5].windows).containsExactly(LevelWindow(0, 6 * 60, ProtectionLevel.Lockdown))
    }

    @Test
    fun `a window on Sunday night continues on Monday`() {
        val data = week(listOf(rule(setOf(DayOfWeek.SUNDAY), 22 * 60, 7 * 60)))
        assertThat(data.days[6].windows).containsExactly(LevelWindow(22 * 60, 1_440, ProtectionLevel.Lockdown))
        assertThat(data.days[0].windows).containsExactly(LevelWindow(0, 7 * 60, ProtectionLevel.Lockdown))
    }

    @Test
    fun `a window that stops at midnight adds nothing to the next day`() {
        val data = week(listOf(rule(setOf(DayOfWeek.MONDAY), 22 * 60, 0)))
        assertThat(data.days[0].windows).containsExactly(LevelWindow(22 * 60, 1_440, ProtectionLevel.Lockdown))
        assertThat(data.days[1].windows).isEmpty()
    }

    @Test
    fun `a rule that is off, has no level or is not valid is not drawn`() {
        val data = week(
            listOf(
                rule(DayOfWeek.entries.toSet(), 9 * 60, 10 * 60, enabled = false),
                rule(DayOfWeek.entries.toSet(), 9 * 60, 10 * 60, level = null),
                rule(DayOfWeek.entries.toSet(), 9 * 60, 9 * 60),
                rule(DayOfWeek.entries.toSet(), -5, 60),
                rule(DayOfWeek.entries.toSet(), 60, 1_440),
            ),
        )
        assertThat(data.days.all { it.windows.isEmpty() }).isTrue()
    }

    @Test
    fun `the stricter level is drawn last where windows overlap`() {
        val data = week(
            listOf(
                rule(setOf(DayOfWeek.MONDAY), 8 * 60, 12 * 60, Level.LOCKDOWN),
                rule(setOf(DayOfWeek.MONDAY), 10 * 60, 14 * 60, Level.WATCH),
            ),
        )
        assertThat(data.days[0].windows.map { it.level })
            .containsExactly(ProtectionLevel.Watch, ProtectionLevel.Lockdown).inOrder()
    }

    @Test
    fun `the clock text is 24 hour with two digits`() {
        assertThat(clockText(0)).isEqualTo("00:00")
        assertThat(clockText(23 * 60 + 30)).isEqualTo("23:30")
        assertThat(clockText(-30)).isEqualTo("23:30")
        assertThat(windowText(23 * 60, 6 * 60)).isEqualTo("23:00–06:00")
    }

    @Test
    fun `levels map to the chart levels`() {
        assertThat(Level.WATCH.toProtection()).isEqualTo(ProtectionLevel.Watch)
        assertThat(Level.GUARD.toProtection()).isEqualTo(ProtectionLevel.Guard)
        assertThat(Level.LOCKDOWN.toProtection()).isEqualTo(ProtectionLevel.Lockdown)
    }
}
