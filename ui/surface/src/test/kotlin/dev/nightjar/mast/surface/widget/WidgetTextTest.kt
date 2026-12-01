package dev.nightjar.mast.ui.surface.widget

import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.ui.surface.tile.TileIcon
import dev.nightjar.mast.ui.surface.tile.TileWord
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WidgetTextTest {

    private val resources: Resources = ApplicationProvider.getApplicationContext<Context>().resources

    @Test
    fun simRowsAreNumberedFromOne() {
        assertThat(WidgetText.simLabel(resources, 0)).isEqualTo("SIM 1")
        assertThat(WidgetText.simLabel(resources, 1)).isEqualTo("SIM 2")
    }

    @Test
    fun theTalkBackTextsNameTheVerdictAndTheTarget() {
        val sim = WidgetSim(0, WidgetNet.TWO_G, TileIcon.BURST, TileWord.LIKELY_ATTACK)
        val model = WidgetModel(TileIcon.BURST, TileWord.LIKELY_ATTACK, WidgetHealth.LIVE, listOf(sim))

        assertThat(WidgetText.contentDescription(resources, model)).isEqualTo("NightJar. Threat. Open Status.")
        assertThat(WidgetText.simContentDescription(resources, sim))
            .isEqualTo("SIM 1. 2G. Threat. Open the radio details.")
    }

    @Test
    fun everyValueHasItsOwnText() {
        assertThat(TileWord.entries.map { resources.getString(WidgetText.wordRes(it)) }.toSet()).hasSize(TileWord.entries.size)
        assertThat(WidgetNet.entries.map { resources.getString(WidgetText.netRes(it)) }.toSet()).hasSize(WidgetNet.entries.size)
    }

    @Test
    fun theMonitoringChipUsesTheFourWords() {
        fun word(health: WidgetHealth) = resources.getString(WidgetText.healthRes(health))

        assertThat(word(WidgetHealth.LIVE)).isEqualTo("Live")
        assertThat(word(WidgetHealth.LIMITED)).isEqualTo("Limited")
        assertThat(word(WidgetHealth.BLIND)).isEqualTo("Limited")
        assertThat(word(WidgetHealth.OFF)).isEqualTo("Not monitored")
        assertThat(word(WidgetHealth.STARTING)).isEqualTo("Starting")
        assertThat(word(WidgetHealth.NOT_KNOWN)).isEqualTo("Not known")
    }

    @Test
    fun aWideSimRowShowsTheBandAfterTheNetworkType() {
        val withBand = WidgetSim(0, WidgetNet.FIVE_G, TileIcon.CIRCLE, TileWord.ALL_CLEAR, band = "n78")
        val noBand = WidgetSim(1, WidgetNet.FOUR_G, TileIcon.CIRCLE, TileWord.ALL_CLEAR)
        val unknown = WidgetSim(1, WidgetNet.NOT_KNOWN, TileIcon.UNKNOWN, TileWord.NOT_KNOWN, band = "B3")

        assertThat(WidgetText.wideNetLabel(resources, withBand)).isEqualTo("5G n78")
        assertThat(WidgetText.wideNetLabel(resources, noBand)).isEqualTo("4G")
        assertThat(WidgetText.wideNetLabel(resources, unknown)).isEqualTo("Not known")
        assertThat(WidgetText.simContentDescription(resources, withBand))
            .isEqualTo("SIM 1. 5G n78. Secure. Open the radio details.")
    }

    @Test
    fun theFooterShowsLevelAndCheckedTimeAndLeavesOutWhatIsNotKnown() {
        val empty = WidgetModel.UNKNOWN
        val both = empty.copy(level = Level.WATCH, checkedMinute = 7L)
        val timeOnly = empty.copy(checkedMinute = 7L)
        val levelOnly = empty.copy(level = Level.GUARD)
        val clock: (Long) -> String = { millis -> "t" + millis / 60_000L }

        assertThat(WidgetText.footer(resources, both, clock)).isEqualTo("Detect · checked t7")
        assertThat(WidgetText.footer(resources, timeOnly, clock)).isEqualTo("Checked t7")
        assertThat(WidgetText.footer(resources, levelOnly, clock)).isEqualTo("Prevent")
        assertThat(WidgetText.footer(resources, empty, clock)).isNull()
    }

    @Test
    fun theTextsHoldNoLongNumbersThatCouldBeIdentifiers() {
        val all = WidgetNet.entries.map { resources.getString(WidgetText.netRes(it)) } +
            WidgetHealth.entries.map { resources.getString(WidgetText.healthRes(it)) }

        all.forEach { assertThat(it).doesNotContainMatch("[0-9]{4,}") }
    }
}
