package dev.nightjar.mast.detection.incident_correlator.validation

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.detection.incident_correlator.unit.CorrelationSettings
import dev.nightjar.mast.detection.incident_correlator.unit.Counts
import dev.nightjar.mast.detection.incident_correlator.unit.ModelSignal
import dev.nightjar.mast.detection.incident_correlator.unit.SignalStrength
import dev.nightjar.mast.detection.incident_correlator.unit.Verdict
import org.junit.Test

/**
 * Validates the shipped verdict rules as a whole, over every count combination up to [MAX]:
 *
 * - They give the same verdict as the corroboration formula, written out here on its own.
 * - Uncorroborated evidence (one medium or weak sign, or only weak signs) never asks for a
 *   notification, because combining weak evidence with OR raises the false-alarm rate.
 * - More evidence never lowers the verdict.
 * - Every rule is reachable: no earlier rule hides it.
 * - Gates lower by at most one step, never raise and never go below info.
 * - The false-alarm part of the validation gate (at most one worth-a-look per week per SIM) holds
 *   for a week of isolated medium and weak signs on one tower: they never reach worth-a-look on
 *   their own.
 */
class IncidentCorrelatorRulesValidationTest {
    private val settings = CorrelationSettings.shipped()

    private val allCounts: List<Counts> = buildList {
        for (s in 0..MAX) for (m in 0..MAX) for (w in 0..MAX) for (same in listOf(true, false)) add(Counts(s, m, w, same))
    }

    @Test
    fun `the rules give the corroboration formula for every count`() {
        for (counts in allCounts) {
            assertWithMessage("$counts").that(settings.verdictFor(counts)).isEqualTo(formula(counts))
        }
    }

    @Test
    fun `uncorroborated evidence never asks for a notification`() {
        val uncorroborated = allCounts.filter { c ->
            c.strong == 0 && (c.medium + c.weak <= 1 || c.medium == 0 || (c.medium == 1 && !c.sameTower))
        }
        assertThat(uncorroborated).isNotEmpty()
        for (counts in uncorroborated) {
            assertWithMessage("$counts").that(settings.verdictFor(counts)).isEqualTo(Verdict.INFO)
            assertWithMessage("$counts").that(settings.verdictFor(counts) >= settings.notifyMinVerdict).isFalse()
        }
    }

    @Test
    fun `more evidence never lowers the verdict`() {
        for (c in allCounts) {
            val verdict = settings.verdictFor(c)
            val more = listOfNotNull(
                c.copy(strong = c.strong + 1).takeIf { it.strong <= MAX },
                c.copy(medium = c.medium + 1).takeIf { it.medium <= MAX },
                c.copy(weak = c.weak + 1).takeIf { it.weak <= MAX },
                c.copy(sameTower = true),
            )
            for (bigger in more) {
                assertWithMessage("$c then $bigger").that(settings.verdictFor(bigger)).isAtLeast(verdict)
            }
        }
    }

    @Test
    fun `every rule is reachable`() {
        val used = allCounts.mapNotNull { settings.ruleFor(it) }.toSet()
        assertThat(used).containsExactlyElementsIn(settings.rules)
    }

    @Test
    fun `gates lower by at most one step, never raise and never go below info`() {
        assertThat(settings.gatesMayRaise).isFalse()
        for (verdict in Verdict.entries) {
            for (gates in 0..4) {
                val gated = settings.gated(verdict, gates)
                assertWithMessage("$verdict with $gates gates").that(gated).isAtMost(verdict)
                assertWithMessage("$verdict with $gates gates").that(verdict.ordinal - gated.ordinal).isAtMost(1)
                if (gates == 0) assertThat(gated).isEqualTo(verdict)
            }
        }
        assertThat(settings.gated(Verdict.INFO, 3)).isEqualTo(Verdict.INFO)
        assertThat(settings.gated(Verdict.LIKELY_ATTACK, 2)).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun `a week of isolated medium and weak signs on one tower gives no worth-a-look`() {
        // One medium sign every 30 minutes for 7 days, on one SIM and one tower: each sign is
        // further apart than the window from the next one.
        val week = 7 * 24 * 60
        val signals = buildList {
            var at = 0.0
            var n = 0
            while (at < week) {
                add(ModelSignal(1, CELL, "paging.burst.$n", SignalStrength.MEDIUM, at))
                n++
                at += 30.0
            }
        }
        val incidents = settings.correlate(signals)

        assertThat(incidents).hasSize(signals.size)
        assertThat(incidents.count { it.verdict >= Verdict.WORTH_A_LOOK }).isEqualTo(0)
    }

    /** The corroboration formula, written out on its own. */
    private fun formula(c: Counts): Verdict = when {
        c.strong >= 2 -> Verdict.LIKELY_ATTACK
        c.strong >= 1 && c.medium >= 1 -> Verdict.LIKELY_ATTACK
        c.strong >= 1 && c.weak >= 2 && c.sameTower -> Verdict.LIKELY_ATTACK
        c.strong == 1 -> Verdict.WORTH_A_LOOK
        c.medium >= 2 -> Verdict.WORTH_A_LOOK
        c.medium >= 1 && c.weak >= 1 && c.sameTower -> Verdict.WORTH_A_LOOK
        else -> Verdict.INFO
    }

    private companion object {
        const val MAX = 4
        const val CELL = "001-01:0101:101"
    }
}
