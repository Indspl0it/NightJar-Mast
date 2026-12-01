package dev.nightjar.mast.baseline.stats

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.stats.TestTimes.HOUR
import dev.nightjar.mast.baseline.stats.TestTimes.T0
import dev.nightjar.mast.baseline.stats.TestTimes.T0_WEEK
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset

class BinCalendarTest {

    private val utc = ZoneOffset.UTC

    @Test
    fun `monday midnight is bin 0 and sunday last hour is bin 167`() {
        val monday = BinCalendar.position(T0, utc)
        assertThat(monday).isEqualTo(BinPosition(T0_WEEK, 0, 0))
        assertThat(monday.weekdayHourBin).isEqualTo(0)

        // Sunday 2026-11-22 23:30 UTC belongs to the week before.
        val sunday = BinCalendar.position(1_795_390_200_000L, utc)
        assertThat(sunday.weekdayHourBin).isEqualTo(167)
        assertThat(sunday.week).isEqualTo(T0_WEEK - 1)
    }

    @Test
    fun `wednesday afternoon bin`() {
        // Wednesday 2026-11-25 14:10 UTC: 2 x 24 + 14 = 62.
        val position = BinCalendar.position(1_795_615_800_000L, utc)
        assertThat(position.weekdayHourBin).isEqualTo(62)
        assertThat(position.week).isEqualTo(T0_WEEK)
        assertThat(position.binFor(MetricBinning.WEEK)).isEqualTo(0)
    }

    @Test
    fun `bins use local time in a half hour zone`() {
        // Sunday 2026-11-22 20:00 UTC is Monday 01:30 in UTC+05:30.
        val position = BinCalendar.position(1_795_377_600_000L, ZoneOffset.ofHoursMinutes(5, 30))
        assertThat(position).isEqualTo(BinPosition(T0_WEEK, 0, 1))
        // The next hour starts at 02:00 local, which is 20:30 UTC.
        val next = BinCalendar.nextBoundary(1_795_377_600_000L, ZoneOffset.ofHoursMinutes(5, 30), MetricBinning.WEEKDAY_HOUR)
        assertThat(next).isEqualTo(1_795_377_600_000L + 30 * TestTimes.MINUTE)
    }

    @Test
    fun `repeated hour at the end of DST maps to one bin`() {
        val berlin = ZoneId.of("Europe/Berlin")
        // 2026-10-25 00:30 UTC is 02:30 summer time. 01:30 UTC is 02:30 winter time.
        val first = BinCalendar.position(1_792_888_200_000L, berlin)
        val second = BinCalendar.position(1_792_891_800_000L, berlin)
        assertThat(first.weekdayHourBin).isEqualTo(6 * 24 + 2)
        assertThat(second.weekdayHourBin).isEqualTo(6 * 24 + 2)
        assertThat(first.week).isEqualTo(second.week)
        // Hour boundaries follow real time: 01:00 UTC, then 02:00 UTC.
        val start = 1_792_886_400_000L
        val b1 = BinCalendar.nextBoundary(start, berlin, MetricBinning.WEEKDAY_HOUR)
        val b2 = BinCalendar.nextBoundary(b1, berlin, MetricBinning.WEEKDAY_HOUR)
        assertThat(b1).isEqualTo(start + HOUR)
        assertThat(b2).isEqualTo(start + 2 * HOUR)
    }

    @Test
    fun `week boundary is the next local monday`() {
        val wednesday = T0 + 2 * TestTimes.DAY + 5 * HOUR
        assertThat(BinCalendar.nextBoundary(wednesday, utc, MetricBinning.WEEK)).isEqualTo(T0 + TestTimes.WEEK)
        // Exactly at a Monday start, the boundary is the next Monday.
        assertThat(BinCalendar.nextBoundary(T0, utc, MetricBinning.WEEK)).isEqualTo(T0 + TestTimes.WEEK)
    }

    @Test
    fun `week start round trips`() {
        assertThat(BinCalendar.weekStartMs(T0_WEEK, utc)).isEqualTo(T0)
        assertThat(BinCalendar.weekStartMs(T0_WEEK - 3, utc)).isEqualTo(T0 - 3 * TestTimes.WEEK)
        // The first Monday after the epoch is 1970-01-05, week 1.
        assertThat(BinCalendar.position(4 * TestTimes.DAY, utc).week).isEqualTo(1L)
        assertThat(BinCalendar.position(3 * TestTimes.DAY, utc).week).isEqualTo(0L)
    }

    @Test
    fun `boundaries always move forward`() {
        var t = T0 - 1
        repeat(200) {
            val next = BinCalendar.nextBoundary(t, ZoneId.of("Europe/Berlin"), MetricBinning.WEEKDAY_HOUR)
            assertThat(next).isGreaterThan(t)
            t = next
        }
    }
}
