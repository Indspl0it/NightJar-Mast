package dev.nightjar.mast.baseline.stats

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class RobustStatsTest {

    @Test
    fun `median of an odd and an even count`() {
        assertThat(RobustStats.median(doubleArrayOf(5.0, 1.0, 100.0))).isEqualTo(5.0)
        assertThat(RobustStats.median(doubleArrayOf(4.0, 1.0, 3.0, 2.0))).isEqualTo(2.5)
        assertThat(RobustStats.median(doubleArrayOf(7.0))).isEqualTo(7.0)
    }

    @Test
    fun `mad is the median of absolute deviations`() {
        // Deviations from 5: 0, 4, 95. Median 4.
        assertThat(RobustStats.mad(doubleArrayOf(5.0, 1.0, 100.0))).isEqualTo(4.0)
        // Deviations from 2.5: 1.5, 0.5, 0.5, 1.5. Median 1.0.
        assertThat(RobustStats.mad(doubleArrayOf(1.0, 2.0, 3.0, 4.0))).isEqualTo(1.0)
        assertThat(RobustStats.mad(doubleArrayOf(2.0, 4.0, 6.0))).isEqualTo(2.0)
        assertThat(RobustStats.mad(doubleArrayOf(3.0))).isEqualTo(0.0)
    }

    @Test
    fun `empty input gives NaN, never zero`() {
        assertThat(RobustStats.median(doubleArrayOf())).isNaN()
        assertThat(RobustStats.mad(doubleArrayOf())).isNaN()
    }

    @Test
    fun `values that are not finite are left out`() {
        val values = doubleArrayOf(Double.NaN, 1.0, Double.POSITIVE_INFINITY, 3.0, Double.NEGATIVE_INFINITY)
        assertThat(RobustStats.median(values)).isEqualTo(2.0)
        assertThat(RobustStats.mad(values)).isEqualTo(1.0)
        assertThat(RobustStats.median(doubleArrayOf(Double.NaN, Double.POSITIVE_INFINITY))).isNaN()
    }

    @Test
    fun `median of two huge values does not overflow`() {
        val big = Double.MAX_VALUE
        assertThat(RobustStats.median(doubleArrayOf(big, big))).isEqualTo(big)
    }
}
