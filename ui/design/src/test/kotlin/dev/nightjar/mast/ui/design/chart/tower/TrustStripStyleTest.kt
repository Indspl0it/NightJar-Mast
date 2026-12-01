package dev.nightjar.mast.ui.design.chart.tower

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.icon.NjSymbolStyle
import dev.nightjar.mast.ui.design.icon.NjSymbols
import dev.nightjar.mast.ui.design.theme.light.njLightColors
import dev.nightjar.mast.ui.design.theme.njDarkColors
import org.junit.Test

/** The trust strip follows the kit: neutral text tones only, filled icons for a result, an outline for not measured. */
class TrustStripStyleTest {

    @Test
    fun everyIconIsInTheBundledSymbolFont() {
        for (result in TrustResult.entries) assertThat(NjSymbols.names).contains(result.symbol())
    }

    @Test
    fun passedAndFailedAreFilledAndNotMeasuredIsOutlined() {
        assertThat(TrustResult.Passed.symbolStyle()).isEqualTo(NjSymbolStyle.Active)
        assertThat(TrustResult.Failed.symbolStyle()).isEqualTo(NjSymbolStyle.Active)
        assertThat(TrustResult.NotMeasured.symbolStyle()).isEqualTo(NjSymbolStyle.Regular)
    }

    @Test
    fun barsUseTextTonesAndNeverTheAccentOrASeverityHue() {
        for (colors in listOf(njDarkColors, njLightColors)) {
            assertThat(colors.trustBarColor(TrustResult.Passed)).isEqualTo(colors.text2)
            assertThat(colors.trustBarColor(TrustResult.Failed)).isEqualTo(colors.text1)
            assertThat(colors.trustBarColor(TrustResult.NotMeasured)).isEqualTo(colors.text4)
            val forbidden = setOf(colors.primary, colors.verdictOk, colors.verdictWarn, colors.verdictBad)
            for (result in TrustResult.entries) {
                assertThat(forbidden).doesNotContain(colors.trustBarColor(result))
                assertThat(forbidden).doesNotContain(colors.trustIconColor(result))
                assertThat(forbidden).doesNotContain(colors.trustLabelColor(result))
            }
        }
    }

    @Test
    fun aFailedCheckReadsFirstAndANotMeasuredOneIsDimmed() {
        val c = njDarkColors
        assertThat(c.trustLabelColor(TrustResult.Failed)).isEqualTo(c.text1)
        assertThat(c.trustLabelColor(TrustResult.Passed)).isEqualTo(c.text2)
        assertThat(c.trustLabelColor(TrustResult.NotMeasured)).isEqualTo(c.text3)
        assertThat(c.trustIconColor(TrustResult.NotMeasured)).isEqualTo(c.text3)
    }
}
