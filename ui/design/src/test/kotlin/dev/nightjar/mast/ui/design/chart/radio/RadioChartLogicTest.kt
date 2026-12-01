package dev.nightjar.mast.ui.design.chart.radio

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Locale

/** Shared helpers of the radio charts: signed numbers and the order of network types. */
class RadioChartLogicTest {

    @Test
    fun signedNumberUsesTheUnicodeMinusAndNoMinusZero() {
        assertThat(signedNumber(-92.0, 0, Locale.US)).isEqualTo("−92")
        assertThat(signedNumber(13.0, 0, Locale.US)).isEqualTo("13")
        assertThat(signedNumber(-0.2, 0, Locale.US)).isEqualTo("0")
        assertThat(signedNumber(2.5, 1, Locale.US)).isEqualTo("2.5")
        assertThat(signedNumber(-1234.0, 0, Locale.US)).isEqualTo("−1,234")
    }

    @Test
    fun signedNumberRejectsNonFiniteValues() {
        assertThrows(IllegalArgumentException::class.java) { signedNumber(Double.NaN, 0, Locale.US) }
        assertThrows(IllegalArgumentException::class.java) { signedNumber(1.0, -1, Locale.US) }
    }

    @Test
    fun rankOrdersNetworkTypesByGeneration() {
        assertThat(ChartNetworkType.entries.map { it.rank }).containsExactly(4, 3, 2, 1).inOrder()
    }
}
