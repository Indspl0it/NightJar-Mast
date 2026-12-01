package dev.nightjar.mast.detection.baselines.validation

import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.detection.baselines.unit.BaselineSettings
import dev.nightjar.mast.detection.incident_correlator.unit.ConfigYaml
import dev.nightjar.mast.detection.incident_correlator.unit.maps
import org.junit.Test
import kotlin.math.ceil

/**
 * Validates the shipped baseline settings against the false-alarm part of the validation gate:
 * no above-baseline flag while a key learns, and at most one flag per week per SIM after it, when
 * the counts follow the learned baseline (no attack).
 */
class BaselinesValidationTest {
    private val settings = BaselineSettings.shipped()
    private val metricCount = ConfigYaml.read("baselines").maps("metrics").size

    @Test
    fun `while a key learns no rate signal is above information level`() {
        for (days in 0 until settings.learningDays) {
            for (raw in listOf("strong", "medium", "weak")) {
                assertWithMessage("$raw on day $days").that(settings.cappedClass(raw, days)).isEqualTo("info")
            }
        }
    }

    @Test
    fun `with no attack the expected flags per week per SIM stay at one or less`() {
        // For each baseline mean, the chance that one bin passes both tests is the Poisson tail at
        // the smallest count that passes them. A week has 7 x 24 bins for each metric.
        val binsPerWeek = 7 * 24
        var worst = 0.0
        for (mean in MEANS) {
            val first = firstFlaggedCount(mean) ?: continue
            val chance = BaselineSettings.poissonTail(first, mean) ?: continue
            assertWithMessage("bin chance at mean $mean").that(chance).isLessThan(settings.pThreshold)
            worst = maxOf(worst, chance)
        }
        val expectedPerWeek = worst * binsPerWeek * metricCount
        assertWithMessage("expected flags per week per SIM").that(expectedPerWeek).isAtMost(1.0)
    }

    @Test
    fun `the smallest flagged count is never below five times the baseline`() {
        for (mean in MEANS) {
            val first = firstFlaggedCount(mean) ?: continue
            assertWithMessage("mean $mean").that(first.toDouble()).isAtLeast(settings.minMultiplier * mean)
            assertWithMessage("mean $mean").that(settings.aboveBaseline(first - 1, mean)).isFalse()
        }
    }

    @Test
    fun `a baseline below one event per bin needs more than one event`() {
        for (mean in MEANS.filter { it < 1.0 }) {
            assertWithMessage("mean $mean").that(settings.aboveBaseline(1, mean)).isFalse()
        }
    }

    /** The smallest count that is above a baseline of [mean], or null when none is up to the search limit. */
    private fun firstFlaggedCount(mean: Double): Long? {
        var count = ceil(settings.minMultiplier * mean).toLong().coerceAtLeast(1)
        val limit = count + SEARCH
        while (count <= limit) {
            if (settings.aboveBaseline(count, mean)) return count
            count++
        }
        return null
    }

    private companion object {
        val MEANS = listOf(0.01, 0.05, 0.1, 0.3, 0.5, 1.0, 2.0, 4.0, 10.0, 30.0, 100.0, 300.0)
        const val SEARCH = 200L
    }
}
