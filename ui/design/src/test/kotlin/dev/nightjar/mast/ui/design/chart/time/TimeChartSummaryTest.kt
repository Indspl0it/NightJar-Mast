package dev.nightjar.mast.ui.design.chart.time

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.time.TimeChartFixtures.at
import dev.nightjar.mast.ui.design.chart.time.TimeChartFixtures.today
import dev.nightjar.mast.ui.design.chart.time.TimeChartFixtures.zone
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Every time chart builds its TalkBack summary sentence from its data, in the current locale. The design
 * fixtures give the design sentence patterns. The edge cases cover empty, unknown and out-of-range data.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rGB")
class TimeChartSummaryTest {
    private val res = ApplicationProvider.getApplicationContext<Context>().resources

    /**
     * English (United Kingdom), the design date order. Dates follow the locale pattern from the platform
     * data, which reads "Sat, 21 Nov" for a weekday with day and month, and "Sun 8" without the month.
     */
    private val text = TimeChartText(res, Locale.UK)

    // Summary words.

    @Test
    fun axisHoursFollowTheTwelveHourSetting() {
        val six = java.time.ZonedDateTime.of(2026, 11, 21, 6, 0, 0, 0, zone)
        assertThat(text.hour(six)).isEqualTo("06")
        val twelve = TimeChartText(res, Locale.ENGLISH, is24Hour = false)
        assertThat(twelve.hour(six).replace('\u202F', ' ')).isEqualTo("6 AM")
    }

    @Test
    fun listsJoinWithCommasAndAnd() {
        assertThat(text.list(emptyList())).isEmpty()
        assertThat(text.list(listOf("A"))).isEqualTo("A")
        assertThat(text.list(listOf("A", "B"))).isEqualTo("A and B")
        assertThat(text.list(listOf("A", "B", "C"))).isEqualTo("A, B and 1 more")
        assertThat(text.list(listOf("A", "B", "C", "D", "E"))).isEqualTo("A, B and 3 more")
        assertThat(text.bounded(listOf("a", "b"))).containsExactly("a", "b").inOrder()
        assertThat(text.bounded(listOf("a", "b", "c"))).containsExactly("a", "b", "1 more item.").inOrder()
        assertThat(text.bounded(emptyList())).isEmpty()
    }

    @Test
    fun durationsInWordsAndShortForm() {
        assertThat(text.duration(-5L)).isEqualTo("less than 1 minute")
        assertThat(text.duration(59_999L)).isEqualTo("less than 1 minute")
        assertThat(text.duration(MINUTE_MILLIS)).isEqualTo("1 minute")
        assertThat(text.duration(5 * MINUTE_MILLIS)).isEqualTo("5 minutes")
        assertThat(text.duration(2 * HOUR_MILLIS)).isEqualTo("2 hours")
        assertThat(text.duration(HOUR_MILLIS + 5 * MINUTE_MILLIS)).isEqualTo("1 hour 5 minutes")
        assertThat(text.duration(Long.MAX_VALUE)).isNotEmpty()
        assertThat(text.shortDuration(0L)).isEqualTo("<1m")
        assertThat(text.shortDuration(4 * MINUTE_MILLIS)).isEqualTo("4m")
        assertThat(text.shortDuration(2 * HOUR_MILLIS)).isEqualTo("2h")
        assertThat(text.shortDuration(2 * HOUR_MILLIS + 5 * MINUTE_MILLIS)).isEqualTo("2h 5m")
    }

    @Test
    fun onlyTheLabelsThatAreReadAreBuilt() {
        val labelled = mutableListOf<Int>()
        val items = (1..1_440).toList()
        val listed = text.list(items) {
            labelled += it
            "n$it"
        }
        assertThat(listed).isEqualTo("n1, n2 and 1438 more")
        assertThat(labelled).containsExactly(1, 2).inOrder()
        labelled.clear()
        val read = text.bounded(items) {
            labelled += it
            "s$it."
        }
        assertThat(read).containsExactly("s1.", "s2.", "1438 more items.").inOrder()
        assertThat(labelled).containsExactly(1, 2).inOrder()
    }

    @Test
    fun boundedEventsKeepTheMostSevereInTimeOrder() {
        val levels = listOf(null, ChartMarkLevel.Warn, null, ChartMarkLevel.Bad, null)
        val read = text.boundedBySeverity(levels.indices.toList(), { levels[it] }) { "e$it." }
        assertThat(read).containsExactly("e1.", "e3.", "3 more items.").inOrder()
        val neutral = text.boundedBySeverity(listOf(0, 1, 2), { null }) { "e$it." }
        assertThat(neutral).containsExactly("e0.", "e1.", "1 more item.").inOrder()
        val few = text.boundedBySeverity(listOf(0, 1), { ChartMarkLevel.Bad }) { "e$it." }
        assertThat(few).containsExactly("e0.", "e1.").inOrder()
    }

    /** Epoch milliseconds of minute [m] of yesterday (Friday). The day has no daylight saving change. */
    private fun fridayMinute(m: Int): Long = at(0, 0, today.minusDays(1)) + m * MINUTE_MILLIS

    @Test
    fun datesFollowTheLocalePatternAndDigits() {
        assertThat(text.weekdayDate(today)).isEqualTo("Sat, 21 Nov")
        assertThat(text.weekdayAndDay(today)).isEqualTo("Sat 21")
        assertThat(text.dayAndMonth(today)).isEqualTo("21 Nov")
        // Each locale gets its own best pattern for the same fields.
        for (locale in listOf(Locale.US, Locale.GERMANY, Locale.forLanguageTag("hi-IN"))) {
            val local = TimeChartText(res, locale)
            assertThat(local.weekdayDate(today))
                .isEqualTo(localeFormatter(locale, WEEKDAY_DAY_MONTH_SKELETON).format(today))
            assertThat(local.weekdayAndDay(today))
                .isEqualTo(localeFormatter(locale, WEEKDAY_DAY_SKELETON).format(today))
            assertThat(local.dayAndMonth(today)).isEqualTo(localeFormatter(locale, DAY_MONTH_SKELETON).format(today))
        }
        assertThat(TimeChartText(res, Locale.US).weekdayDate(today)).isNotEqualTo("Sat, 21 Nov")
        // A locale with its own digits never shows Western digits.
        val arabic = TimeChartText(res, Locale.forLanguageTag("ar-EG-u-nu-arab"))
        val six = java.time.ZonedDateTime.of(2026, 11, 21, 6, 0, 0, 0, zone)
        val labels = listOf(arabic.weekdayDate(today), arabic.dayAndMonth(today), arabic.hour(six), arabic.clock(six))
        for (label in labels) {
            assertThat(label.none { it in '0'..'9' }).isTrue()
        }
    }
}
