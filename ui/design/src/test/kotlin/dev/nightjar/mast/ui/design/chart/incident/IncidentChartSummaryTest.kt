package dev.nightjar.mast.ui.design.chart.incident

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.incident.IncidentChartFixtures.at
import dev.nightjar.mast.ui.design.chart.incident.IncidentChartFixtures.zone
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The TalkBack summary sentence of the incident scale charts, built from the design fixture models,
 * plus the shared text helpers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IncidentChartSummaryTest {

    private val text = ChartText(RuntimeEnvironment.getApplication().resources, Locale.UK, zone, is24Hour = true)

    // Shared text.

    @Test
    fun joinBuildsSentenceLists() {
        assertThat(text.join(emptyList())).isEmpty()
        assertThat(text.join(listOf("A"))).isEqualTo("A")
        assertThat(text.join(listOf("A", "B"))).isEqualTo("A and B")
        assertThat(text.join(listOf("A", "B", "C", "D"))).isEqualTo("A, B, C and D")
    }

    @Test
    fun sentenceAddsAFullStopOnlyWhenTheTextHasNoEndMark() {
        assertThat(text.sentence("2G blocked")).isEqualTo("2G blocked.")
        assertThat(text.sentence("Who are you?")).isEqualTo("Who are you?")
        assertThat(text.sentence("Done. ")).isEqualTo("Done.")
    }

    @Test
    fun clockTimesFollowTheTwelveHourSetting() {
        val twelve = ChartText(RuntimeEnvironment.getApplication().resources, Locale.US, zone, is24Hour = false)
        val clock = twelve.clock(at(14, 2))
        assertThat(clock).contains("2:02")
        assertThat(clock).endsWith("PM")
        assertThat(clock).doesNotContain("14")
        val seconds = twelve.clockSeconds(at(14, 2, 5))
        assertThat(seconds).contains("2:02:05")
        assertThat(seconds).endsWith("PM")
    }

    @Test
    fun clockTimesUseTwentyFourHoursWhenSet() {
        assertThat(text.clock(at(9, 5))).isEqualTo("09:05")
        assertThat(text.clockSeconds(at(14, 2, 5))).isEqualTo("14:02:05")
        val us24 = ChartText(RuntimeEnvironment.getApplication().resources, Locale.US, zone, is24Hour = true)
        assertThat(us24.clock(at(14, 2))).isEqualTo("14:02")
    }

    @Test
    fun markLevelNamesMatchTheVerdictWords() {
        assertThat(text.markLevel(ChartMarkLevel.Warn)).isEqualTo("Suspicious")
        assertThat(text.markLevel(ChartMarkLevel.Bad)).isEqualTo("Threat")
    }
}
