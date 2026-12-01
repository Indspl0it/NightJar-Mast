package dev.nightjar.mast.policy.triggers.schedule

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class ScheduleWindowsTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private val newYork = ZoneId.of("America/New_York")
    private val weekdays = setOf(
        DayOfWeek.MONDAY,
        DayOfWeek.TUESDAY,
        DayOfWeek.WEDNESDAY,
        DayOfWeek.THURSDAY,
        DayOfWeek.FRIDAY,
    )

    private fun schedule(days: Set<DayOfWeek>, start: String, end: String, id: String = "night") =
        Schedule(id, days, LocalTime.parse(start), LocalTime.parse(end), ScheduleTarget.ToLevel(Level.LOCKDOWN))

    private fun ms(text: String, zone: ZoneId): Long =
        ZonedDateTime.of(LocalDateTime.parse(text), zone).toInstant().toEpochMilli()

    private val night = schedule(weekdays, "22:00", "07:00")

    @Test
    fun `a weekday night window opens at 22 00 and closes at 07 00 the next day`() {
        // 2026-03-23 is a Monday.
        val window = ScheduleWindows.activeAt(night, ms("2026-03-23T22:00:30", berlin), berlin)
        assertThat(window).isEqualTo(
            ScheduleWindow("night", ms("2026-03-23T22:00:00", berlin), ms("2026-03-24T07:00:00", berlin)),
        )
        assertThat(ScheduleWindows.activeAt(night, ms("2026-03-23T21:59:59", berlin), berlin)).isNull()
        assertThat(ScheduleWindows.activeAt(night, ms("2026-03-24T07:00:00", berlin), berlin)).isNull()
    }

    @Test
    fun `the Friday window runs into Saturday and the weekend has no window`() {
        assertThat(ScheduleWindows.activeAt(night, ms("2026-03-28T03:00:00", berlin), berlin)).isNotNull()
        assertThat(ScheduleWindows.activeAt(night, ms("2026-03-29T03:00:00", berlin), berlin)).isNull()
        assertThat(ScheduleWindows.activeAt(night, ms("2026-03-30T03:00:00", berlin), berlin)).isNull()
    }

    @Test
    fun `a window over the spring change follows local wall time and is one hour shorter`() {
        val weekend = schedule(setOf(DayOfWeek.SATURDAY), "22:00", "07:00")
        val window = checkNotNull(ScheduleWindows.windowOn(weekend, LocalDate.parse("2026-03-28"), berlin))
        assertThat(window.endMs).isEqualTo(ms("2026-03-29T07:00:00", berlin))
        assertThat(window.endMs - window.startMs).isEqualTo(8L * 3_600_000)
    }

    @Test
    fun `a window over the autumn change follows local wall time and is one hour longer`() {
        val weekend = schedule(setOf(DayOfWeek.SATURDAY), "22:00", "07:00")
        val window = checkNotNull(ScheduleWindows.windowOn(weekend, LocalDate.parse("2026-10-31"), newYork))
        assertThat(window.endMs).isEqualTo(ms("2026-11-01T07:00:00", newYork))
        assertThat(window.endMs - window.startMs).isEqualTo(10L * 3_600_000)
    }

    @Test
    fun `a start time that does not exist moves forward by the jump`() {
        val early = schedule(setOf(DayOfWeek.SUNDAY), "02:30", "04:00")
        val window = checkNotNull(ScheduleWindows.windowOn(early, LocalDate.parse("2026-03-29"), berlin))
        assertThat(window.startMs).isEqualTo(ms("2026-03-29T03:30:00", berlin))
        assertThat(window.endMs - window.startMs).isEqualTo(30L * 60_000)
    }

    @Test
    fun `a window that the jump makes empty does not open`() {
        val gap = schedule(setOf(DayOfWeek.SUNDAY), "02:30", "03:00")
        assertThat(ScheduleWindows.windowOn(gap, LocalDate.parse("2026-03-29"), berlin)).isNull()
        // The next week has the window again.
        assertThat(ScheduleWindows.windowOn(gap, LocalDate.parse("2026-04-05"), berlin)).isNotNull()
    }

    @Test
    fun `the next start skips days without a window`() {
        val next = ScheduleWindows.nextStartAfter(night, ms("2026-03-27T23:00:00", berlin), berlin)
        assertThat(next).isEqualTo(ms("2026-03-30T22:00:00", berlin))
    }

    @Test
    fun `the plan lists open windows first opened first and gives the next change`() {
        val evening = schedule(weekdays, "21:00", "23:00", id = "evening")
        val plan = ScheduleWindows.plan(
            listOf(night, evening, evening.copy(id = "off", enabled = false)),
            ms("2026-03-23T22:30:00", berlin),
            berlin,
        )
        assertThat(plan.active.map { it.first.id }).containsExactly("evening", "night").inOrder()
        assertThat(plan.nextChangeMs).isEqualTo(ms("2026-03-23T23:00:00", berlin))
        val idle = ScheduleWindows.plan(listOf(night), ms("2026-03-24T08:00:00", berlin), berlin)
        assertThat(idle.active).isEmpty()
        assertThat(idle.nextChangeMs).isEqualTo(ms("2026-03-24T22:00:00", berlin))
        assertThat(ScheduleWindows.plan(emptyList(), 0L, berlin).nextChangeMs).isNull()
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a schedule with the same start and end is not valid`() {
        schedule(weekdays, "07:00", "07:00")
    }
}
