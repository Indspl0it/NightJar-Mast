package dev.nightjar.mast.correlation.incident

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import org.junit.Test

/** The status rule on stored incidents. */
class StatusCalculatorTest {
    private val now = at(0) + StatusCalculator.WINDOW_MS

    private fun incident(
        id: Long,
        verdict: Verdict,
        startMs: Long,
        open: Boolean = false,
        reviewed: Boolean = false,
    ) = Incident(
        id = IncidentId(id),
        type = IncidentType.ENCRYPTION_OFF,
        verdict = verdict,
        verdictBeforeGates = verdict,
        sims = setOf(SIM_0),
        cells = emptyList(),
        startNs = 0L,
        endNs = 0L,
        startEpochMs = startMs,
        endEpochMs = startMs,
        open = open,
        foldCount = 1,
        signals = emptyList(),
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = reviewed,
    )

    @Test
    fun noIncidentIsAllClear() {
        assertThat(StatusCalculator.compute(emptyList(), now).verdict).isEqualTo(StatusVerdict.ALL_CLEAR)
        assertThat(StatusCalculator.compute(emptyList(), now).lead).isNull()
    }

    @Test
    fun theWorstCountingIncidentLeads() {
        val result = StatusCalculator.compute(
            listOf(
                incident(1, Verdict.WORTH_A_LOOK, now - 1_000L),
                incident(2, Verdict.LIKELY_ATTACK, now - 2_000L),
                incident(3, Verdict.INFO, now, open = true),
            ),
            now,
        )
        assertThat(result.verdict).isEqualTo(StatusVerdict.LIKELY_ATTACK)
        assertThat(result.lead).isEqualTo(IncidentId(2))
    }

    @Test
    fun theWindowEdgeIsInclusive() {
        val atEdge = incident(1, Verdict.WORTH_A_LOOK, now - StatusCalculator.WINDOW_MS)
        val pastEdge = incident(2, Verdict.WORTH_A_LOOK, now - StatusCalculator.WINDOW_MS - 1L)
        assertThat(StatusCalculator.counts(atEdge, now)).isTrue()
        assertThat(StatusCalculator.counts(pastEdge, now)).isFalse()
    }

    @Test
    fun reviewedClosedIncidentsDoNotCountButOpenOnesDo() {
        assertThat(StatusCalculator.counts(incident(1, Verdict.LIKELY_ATTACK, now, reviewed = true), now)).isFalse()
        val longAgo = now - 3 * StatusCalculator.WINDOW_MS
        val open = incident(2, Verdict.LIKELY_ATTACK, longAgo, open = true, reviewed = true)
        assertThat(StatusCalculator.counts(open, now)).isTrue()
    }

    @Test
    fun aFutureStartCountsAsNew() {
        assertThat(StatusCalculator.counts(incident(1, Verdict.WORTH_A_LOOK, now + 60_000L), now)).isTrue()
    }
}
