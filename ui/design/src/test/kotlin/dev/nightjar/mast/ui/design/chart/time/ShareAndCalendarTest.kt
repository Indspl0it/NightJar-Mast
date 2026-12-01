package dev.nightjar.mast.ui.design.chart.time

import androidx.compose.ui.geometry.Offset
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.SpanState
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import org.junit.Assert.assertThrows
import org.junit.Test

class ShareAndCalendarTest {
    private val hour = 3_600_000L

    @Test
    fun entriesAreBestFirstWithWholePercentAndUnderOne() {
        val share = NetworkShare(
            mapOf(
                ChartNetworkType.TwoG to 1_000L,
                ChartNetworkType.FourG to 45 * hour,
                ChartNetworkType.FiveG to 54 * hour,
            ),
            unknownMillis = 10 * hour,
        )
        val entries = shareEntries(share)
        assertThat(entries.map { it.type }).containsExactly(
            ChartNetworkType.FiveG, ChartNetworkType.FourG, ChartNetworkType.TwoG,
        ).inOrder()
        // Shares are of all time, not watching included: 54 of 109 h, 45 of 109 h, 10 of 109 h.
        assertThat(entries[0].percent).isEqualTo(50)
        assertThat(entries[1].percent).isEqualTo(41)
        assertThat(entries[2].lessThanOne).isTrue()
        assertThat(notWatchingEntry(share)).isEqualTo(NotWatchingEntry(9, false))
    }

    @Test
    fun noUnknownTimeGivesNoNotWatchingEntryAndSharesOfKnownTime() {
        val share = NetworkShare(mapOf(ChartNetworkType.FiveG to 29 * hour, ChartNetworkType.FourG to 71 * hour))
        assertThat(notWatchingEntry(share)).isNull()
        assertThat(shareEntries(share).map { it.percent }).containsExactly(29, 71).inOrder()
    }

    @Test
    fun noKnownTimeGivesNoEntries() {
        val share = NetworkShare(emptyMap(), unknownMillis = hour)
        assertThat(shareEntries(share)).isEmpty()
        assertThat(notWatchingEntry(share)).isEqualTo(NotWatchingEntry(100, false))
        assertThat(notWatchingEntry(NetworkShare(emptyMap()))).isNull()
    }

    @Test
    fun negativeTimeIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { NetworkShare(mapOf(ChartNetworkType.FourG to -1L)) }
    }

    @Test
    fun partsFillTheWidthAndKeepTheMinimumForTinyShares() {
        val share = NetworkShare(
            mapOf(ChartNetworkType.FourG to 1_000_000L, ChartNetworkType.TwoG to 10L),
            unknownMillis = 500_000L,
        )
        val parts = shareParts(share, width = 100f, minPiece = 2f)
        assertThat(parts.first().x1).isEqualTo(0f)
        assertThat(parts.last().x2).isEqualTo(100f)
        val twoG = parts.first { it.key == ChartNetworkType.TwoG }
        assertThat(twoG.x2 - twoG.x1).isAtLeast(2f - 1e-3f)
        for (i in 1 until parts.size) assertThat(parts[i].x1).isEqualTo(parts[i - 1].x2)
        assertThat(parts.last().key).isNull()
    }

    @Test
    fun partsOfNothingAreEmpty() {
        assertThat(shareParts(NetworkShare(emptyMap()), 100f, 2f)).isEmpty()
        assertThat(shareParts(NetworkShare(mapOf(ChartNetworkType.FourG to 5L)), 0f, 2f)).isEmpty()
    }

    @Test
    fun gridStartsOnTheFirstDayOfTheWeek() {
        val nov = YearMonth.of(2026, 11) // 1 Nov 2026 is a Sunday
        val monday = monthGrid(nov, DayOfWeek.MONDAY)
        assertThat(monday.first().column).isEqualTo(6)
        assertThat(monday.first().row).isEqualTo(0)
        assertThat(monday.last().date).isEqualTo(LocalDate.of(2026, 11, 30))
        assertThat(monthRows(nov, DayOfWeek.MONDAY)).isEqualTo(6)
        val sunday = monthGrid(nov, DayOfWeek.SUNDAY)
        assertThat(sunday.first().column).isEqualTo(0)
        assertThat(monthRows(nov, DayOfWeek.SUNDAY)).isEqualTo(5)
    }

    @Test
    fun februaryOfALeapYearHasTwentyNineCells() {
        assertThat(monthGrid(YearMonth.of(2028, 2), DayOfWeek.MONDAY)).hasSize(29)
    }

    @Test
    fun cellsMirrorInRightToLeftAndTapsFindTheirDay() {
        val data = calendarData(listOf(LocalDate.of(2026, 11, 2)))
        val ltr = monthCalendarGeometry(data, metrics, DayOfWeek.MONDAY, rtl = false, simCount = 1)
        val rtl = monthCalendarGeometry(data, metrics, DayOfWeek.MONDAY, rtl = true, simCount = 1)
        val day = LocalDate.of(2026, 11, 2)
        val ltrCell = ltr.first { it.date == day }.cell
        val rtlCell = rtl.first { it.date == day }.cell
        assertThat(ltrCell.left + rtlCell.right).isWithin(0.01f).of(350f)
        assertThat(calendarDateAt(ltr, ltrCell.center)).isEqualTo(day)
        assertThat(calendarDateAt(ltr, Offset(-5f, -5f))).isNull()
        assertThat(ltrCell.height).isEqualTo(54f)
    }

    @Test
    fun stripsFollowTheTimeOfDayAndDaysWithoutDataHaveNoStrip() {
        val day = LocalDate.of(2026, 11, 2)
        val g = monthCalendarGeometry(calendarData(listOf(day)), metrics, DayOfWeek.MONDAY, rtl = false, simCount = 1)
        val cell = g.first { it.date == day }
        val pieces = cell.strips[0]
        assertThat(pieces.map { it.type }).containsExactly(ChartNetworkType.FourG, ChartNetworkType.FiveG, null).inOrder()
        for (i in 1 until pieces.size) assertThat(pieces[i].rect.left).isAtLeast(pieces[i - 1].rect.left)
        assertThat(pieces.last().rect.right).isWithin(0.01f).of(cell.tracks[0].right)
        assertThat(g.first { it.date == LocalDate.of(2026, 11, 3) }.strips[0]).isEmpty()
        // The strips sit at the bottom of the tile, 4 dp high.
        assertThat(cell.tracks[0].bottom).isWithin(0.01f).of(cell.cell.bottom - 8f)
        assertThat(cell.tracks[0].height).isEqualTo(4f)
    }

    @Test
    fun notEncryptedTimeSitsOnItsStripInsideTheTrack() {
        val day = LocalDate.of(2026, 11, 2)
        val start = day.atStartOfDay(ZoneId.of("UTC")).toInstant().toEpochMilli()
        val base = calendarData(listOf(day))
        val data = base.copy(
            days = base.days.map { it.copy(notEncrypted = listOf(listOf((start + 6 * hour)..(start + 12 * hour)))) },
        )
        val cell = monthCalendarGeometry(data, metrics, DayOfWeek.MONDAY, rtl = false, simCount = 1).first { it.date == day }
        val track = cell.tracks[0]
        val plain = cell.notEncrypted[0].single()
        assertThat(plain.top).isEqualTo(track.top)
        assertThat(plain.bottom).isEqualTo(track.bottom)
        // 06:00 to 12:00 is the second quarter of the track.
        assertThat(plain.left).isWithin(0.01f).of(track.left + track.width / 4f)
        assertThat(plain.right).isWithin(0.01f).of(track.left + track.width / 2f)
        assertThat(cell.notEncrypted).hasSize(1)
    }

    private val metrics = CalendarMetrics(
        width = 350f, headerHeight = 16f, cellHeight = 54f, columnGap = 4f, rowGap = 4f,
        stripHeight = 4f, stripGap = 2f, stripSide = 6f, stripBottom = 8f, minPiece = 1f,
    )

    private fun calendarData(days: List<LocalDate>): MonthCalendarData {
        val zone = ZoneId.of("UTC")
        return MonthCalendarData(
            YearMonth.of(2026, 11),
            zone,
            days.map { d ->
                val start = d.atStartOfDay(zone).toInstant().toEpochMilli()
                CalendarDay(
                    d,
                    listOf(
                        listOf(
                            ChartSpan(start, start + 8 * hour, SpanState.Known(ChartNetworkType.FourG)),
                            ChartSpan(start + 8 * hour, start + 20 * hour, SpanState.Known(ChartNetworkType.FiveG)),
                        ),
                    ),
                )
            },
        )
    }
}
