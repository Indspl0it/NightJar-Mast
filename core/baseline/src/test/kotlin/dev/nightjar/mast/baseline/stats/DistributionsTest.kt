package dev.nightjar.mast.baseline.stats

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Reference values are hand-computed sums of the probability mass functions. */
class DistributionsTest {

    private fun assertClose(actual: Double, expected: Double, relative: Double = 1e-9) {
        assertThat(actual).isWithin(expected * relative + 1e-300).of(expected)
    }

    @Test
    fun `poisson upper tail matches hand computed sums`() {
        // 1 - e^-1 (1 + 1 + 1/2)
        assertClose(Distributions.poissonUpperTail(3, 1.0), 0.08030139707139416)
        // 1 - e^-2
        assertClose(Distributions.poissonUpperTail(1, 2.0), 0.8646647167633873)
        assertClose(Distributions.poissonUpperTail(10, 2.0), 4.649807501726388e-05)
        assertClose(Distributions.poissonUpperTail(20, 4.0), 1.0200522105968354e-08)
        assertClose(Distributions.poissonUpperTail(5, 0.5), 0.00017211562995584059)
        assertClose(Distributions.poissonUpperTail(50, 40.0), 0.07033506665939503)
        assertClose(Distributions.poissonUpperTail(25, 5.0), 1.5995863984870037e-10)
        assertClose(Distributions.poissonUpperTail(10, 4.0), 0.00813224279693387)
    }

    @Test
    fun `poisson edge cases`() {
        assertThat(Distributions.poissonUpperTail(0, 3.0)).isEqualTo(1.0)
        assertThat(Distributions.poissonUpperTail(-5, 3.0)).isEqualTo(1.0)
        assertThat(Distributions.poissonUpperTail(1, 0.0)).isEqualTo(0.0)
        assertThat(Distributions.poissonUpperTail(1, -1.0)).isNaN()
        assertThat(Distributions.poissonUpperTail(1, Double.NaN)).isNaN()
        assertThat(Distributions.poissonUpperTail(1, Double.POSITIVE_INFINITY)).isNaN()
        // A huge count against a small mean is a probability of about 0, never NaN.
        assertThat(Distributions.poissonUpperTail(Long.MAX_VALUE, 3.0)).isWithin(1e-300).of(0.0)
    }

    @Test
    fun `poisson with a large mean uses the normal approximation and stays sane`() {
        val lambda = 1.0e6
        val atMean = Distributions.poissonUpperTail(lambda.toLong(), lambda)
        assertThat(atMean).isWithin(0.01).of(0.5)
        assertThat(Distributions.poissonUpperTail(lambda.toLong() + 10_000, lambda)).isLessThan(1e-20)
        // Just below the limit the exact series still converges.
        val exact = Distributions.poissonUpperTail(99_000, 99_000.0)
        assertThat(exact).isWithin(0.01).of(0.5)
    }

    @Test
    fun `poisson tail falls as the count rises`() {
        var last = 1.0
        for (k in 0L..40L) {
            val p = Distributions.poissonUpperTail(k, 7.5)
            assertThat(p).isAtMost(last)
            last = p
        }
    }

    @Test
    fun `binomial upper tail matches hand computed sums`() {
        // (45 + 10 + 1) / 1024
        assertClose(Distributions.binomialUpperTail(8, 10, 0.5), 0.0546875)
        // 1 - 0.8^3
        assertClose(Distributions.binomialUpperTail(1, 3, 0.2), 0.488)
        assertClose(Distributions.binomialUpperTail(3, 3, 0.2), 0.008)
        assertClose(Distributions.binomialUpperTail(30, 100, 0.1), 2.445112239390974e-08)
        assertClose(Distributions.binomialUpperTail(6, 20, 0.1), 0.01125313416450901)
        assertClose(Distributions.binomialUpperTail(8, 10, 0.2), 7.792640000000005e-05)
    }

    @Test
    fun `binomial edge cases`() {
        assertThat(Distributions.binomialUpperTail(0, 10, 0.3)).isEqualTo(1.0)
        assertThat(Distributions.binomialUpperTail(11, 10, 0.3)).isEqualTo(0.0)
        assertThat(Distributions.binomialUpperTail(1, 10, 0.0)).isEqualTo(0.0)
        assertThat(Distributions.binomialUpperTail(10, 10, 1.0)).isEqualTo(1.0)
        assertThat(Distributions.binomialUpperTail(1, -1, 0.5)).isNaN()
        assertThat(Distributions.binomialUpperTail(1, 10, 1.5)).isNaN()
        assertThat(Distributions.binomialUpperTail(1, 10, Double.NaN)).isNaN()
        val big = Distributions.binomialUpperTail(500_000, 1_000_000, 0.5)
        assertThat(big).isWithin(0.01).of(0.5)
    }

    @Test
    fun `normal upper tail matches reference values`() {
        assertThat(Distributions.normalUpperTail(0.0)).isWithin(1e-7).of(0.5)
        assertClose(Distributions.normalUpperTail(1.959963984540054), 0.025, 1e-6)
        assertClose(Distributions.normalUpperTail(3.0), 0.0013498980316300959, 1e-6)
        assertClose(Distributions.normalUpperTail(-1.0), 0.8413447460685428, 1e-6)
        assertThat(Distributions.normalUpperTail(Double.POSITIVE_INFINITY)).isEqualTo(0.0)
        assertThat(Distributions.normalUpperTail(Double.NEGATIVE_INFINITY)).isEqualTo(1.0)
        assertThat(Distributions.normalUpperTail(Double.NaN)).isNaN()
    }

    @Test
    fun `log gamma matches reference values`() {
        assertClose(Distributions.logGamma(0.5), 0.5723649429247004, 1e-12)
        assertClose(Distributions.logGamma(10.0), 12.801827480081467, 1e-12)
        assertClose(Distributions.logGamma(100.5), 361.4355404677776, 1e-12)
        assertThat(Distributions.logGamma(1.0)).isWithin(1e-13).of(0.0)
        assertThat(Distributions.logGamma(0.0)).isNaN()
        assertThat(Distributions.logGamma(-2.0)).isNaN()
    }

    @Test
    fun `count at least rounds up and rejects bad values`() {
        assertThat(Distributions.countAtLeast(2.0)).isEqualTo(2L)
        assertThat(Distributions.countAtLeast(2.1)).isEqualTo(3L)
        assertThat(Distributions.countAtLeast(0.0)).isEqualTo(0L)
        assertThat(Distributions.countAtLeast(1e30)).isEqualTo(Long.MAX_VALUE)
        assertThat(Distributions.countAtLeast(-0.5)).isNull()
        assertThat(Distributions.countAtLeast(Double.NaN)).isNull()
        assertThat(Distributions.countAtLeast(Double.POSITIVE_INFINITY)).isNull()
    }
}
