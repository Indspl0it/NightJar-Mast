package dev.nightjar.mast.ui.design.chart.time

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

class LevelBarsTest {
    @Test
    fun noWindowIsOneRunOfTheDefault() {
        val runs = levelRuns(emptyList(), ProtectionLevel.Guard)
        assertThat(runs).containsExactly(LevelRun(0, 1440, ProtectionLevel.Guard))
    }

    @Test
    fun aWindowCutsTheDefaultInThree() {
        val runs = levelRuns(listOf(LevelWindow(23 * 60, 24 * 60, ProtectionLevel.Lockdown)), ProtectionLevel.Guard)
        assertThat(runs.map { it.level }).containsExactly(ProtectionLevel.Guard, ProtectionLevel.Lockdown).inOrder()
        assertThat(runs.last().fromMinute).isEqualTo(1380)
    }

    @Test
    fun aWindowPastMidnightCoversBothEnds() {
        val runs = levelRuns(listOf(LevelWindow(22 * 60, 6 * 60, ProtectionLevel.Lockdown)), ProtectionLevel.Watch)
        assertThat(runs).containsExactly(
            LevelRun(0, 360, ProtectionLevel.Lockdown),
            LevelRun(360, 1320, ProtectionLevel.Watch),
            LevelRun(1320, 1440, ProtectionLevel.Lockdown),
        ).inOrder()
    }

    @Test
    fun aLaterWindowWinsAndSameLevelNeighboursJoin() {
        val runs = levelRuns(
            listOf(
                LevelWindow(0, 600, ProtectionLevel.Guard),
                LevelWindow(300, 700, ProtectionLevel.Lockdown),
                LevelWindow(700, 800, ProtectionLevel.Lockdown),
            ),
            ProtectionLevel.Watch,
        )
        assertThat(runs).containsExactly(
            LevelRun(0, 300, ProtectionLevel.Guard),
            LevelRun(300, 800, ProtectionLevel.Lockdown),
            LevelRun(800, 1440, ProtectionLevel.Watch),
        ).inOrder()
    }

    @Test
    fun anEmptyWindowChangesNothingAndBadMinutesAreRejected() {
        assertThat(levelRuns(listOf(LevelWindow(100, 100, ProtectionLevel.Lockdown)), ProtectionLevel.Watch)).hasSize(1)
        assertThrows(IllegalArgumentException::class.java) { LevelWindow(1440, 0, ProtectionLevel.Guard) }
        assertThrows(IllegalArgumentException::class.java) { LevelWindow(0, 1441, ProtectionLevel.Guard) }
    }

    @Test
    fun weekRowsStackAndOnlyTodayGetsTheNowMarker() {
        val data = ScheduleWeekData(
            days = listOf(
                ScheduleDay("Mon", emptyList()),
                ScheduleDay("Tue", listOf(LevelWindow(720, 1080, ProtectionLevel.Lockdown)), today = true),
            ),
            defaultLevel = ProtectionLevel.Guard,
            nowMinute = 720,
        )
        val g = scheduleWeekGeometry(data, ScheduleMetrics(width = 400f, labelWidth = 40f, rowHeight = 14f, rowGap = 6f), rtl = false)
        assertThat(g[1].top).isEqualTo(20f)
        assertThat(g[0].nowX).isNull()
        assertThat(g[1].nowX).isWithin(0.01f).of(220f)
        assertThat(g[1].runs).hasSize(3)
        assertThat(g[1].runs[1].first.left).isWithin(0.01f).of(220f)
    }

    @Test
    fun weekRowsMirrorInRightToLeft() {
        val data = ScheduleWeekData(
            listOf(ScheduleDay("Mon", listOf(LevelWindow(0, 720, ProtectionLevel.Lockdown)))),
            ProtectionLevel.Watch,
        )
        val g = scheduleWeekGeometry(data, ScheduleMetrics(400f, 40f, 14f, 6f), rtl = true)
        val lockdown = g[0].runs.first { it.second == ProtectionLevel.Lockdown }.first
        assertThat(lockdown.right).isWithin(0.01f).of(360f)
    }

    @Test
    fun attackExampleHoldsTimesInsideTheStrip() {
        val data = AttackExampleData(
            lengthMinutes = 120,
            runs = listOf(LevelRun(0, 60, ProtectionLevel.Guard), LevelRun(60, 120, ProtectionLevel.Lockdown), LevelRun(50, 50, ProtectionLevel.Watch)),
            attackMinute = 60,
            times = listOf(StripTime(60, "14:01"), StripTime(500, "late")),
        )
        val g = attackExampleGeometry(data, width = 200f, barHeight = 16f, rtl = false)
        assertThat(g.runs).hasSize(2)
        assertThat(g.attack.x).isEqualTo(100f)
        assertThat(g.timeXs[1]).isEqualTo(200f)
    }
}
