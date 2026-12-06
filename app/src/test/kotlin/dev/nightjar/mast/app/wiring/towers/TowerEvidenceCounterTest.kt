package dev.nightjar.mast.app.wiring.towers

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.tower.TowerEvidence
import org.junit.Test

class TowerEvidenceCounterTest {
    private val towerA = "lte:001-01:10:1"
    private val towerB = "lte:001-01:10:2"

    @Test
    fun eachSignalCountsForTheTowerOfItsOwnCellKey() {
        val incident = testIncident(
            Verdict.LIKELY_ATTACK,
            cells = listOf(towerA, towerB),
            signals = listOf(
                testFinding(SignalClass.STRONG, "k1", towerA),
                testFinding(SignalClass.MEDIUM, "k2", towerA),
                testFinding(SignalClass.WEAK, "k3", towerB),
            ),
        )

        val counts = TowerEvidenceCounter.count(listOf(incident))

        assertThat(counts[towerA]).isEqualTo(TowerEvidence(strong = 1, medium = 1))
        assertThat(counts[towerB]).isEqualTo(TowerEvidence(weak = 1))
    }

    @Test
    fun aSignalKeyCountsOnceForATowerWithItsStrongestClassWhateverTheNumberOfIncidents() {
        val first = testIncident(Verdict.WORTH_A_LOOK, listOf(towerA), listOf(testFinding(SignalClass.MEDIUM, "same", towerA)))
        val second = testIncident(Verdict.WORTH_A_LOOK, listOf(towerA), listOf(testFinding(SignalClass.STRONG, "same", towerA)), id = 2L)
        val third = testIncident(Verdict.WORTH_A_LOOK, listOf(towerA), listOf(testFinding(SignalClass.MEDIUM, "same", towerA)), id = 3L)

        val counts = TowerEvidenceCounter.count(listOf(first, second, third))

        assertThat(counts[towerA]).isEqualTo(TowerEvidence(strong = 1))
    }

    @Test
    fun anInfoIncidentNeverRaisesATower() {
        val info = testIncident(Verdict.INFO, listOf(towerA), listOf(testFinding(SignalClass.STRONG, "k1", towerA)))

        assertThat(TowerEvidenceCounter.count(listOf(info))).isEmpty()
    }

    @Test
    fun corroborationSignalsDoNotCount() {
        val incident = testIncident(
            Verdict.WORTH_A_LOOK,
            listOf(towerA),
            listOf(testFinding(SignalClass.STRONG, "k1", towerA), testFinding(SignalClass.CORROBORATION, "k2", towerA)),
        )

        assertThat(TowerEvidenceCounter.count(listOf(incident))[towerA]).isEqualTo(TowerEvidence(strong = 1))
    }

    @Test
    fun anIncidentWithoutCellKeysOnItsSignalsCountsForItsListedCellsByItsVerdict() {
        val threat = testIncident(Verdict.LIKELY_ATTACK, listOf(towerA), listOf(testFinding(SignalClass.STRONG, "k1", null)))
        val suspicious = testIncident(Verdict.WORTH_A_LOOK, listOf(towerB), listOf(testFinding(SignalClass.MEDIUM, "k2", null)), id = 2L)

        val counts = TowerEvidenceCounter.count(listOf(threat, suspicious))

        assertThat(counts[towerA]).isEqualTo(TowerEvidence(strong = 2))
        assertThat(counts[towerB]).isEqualTo(TowerEvidence(strong = 1))
    }

    @Test
    fun aSignalOnAnotherCellKeepsTheListedCellOutOfTheVerdictFloor() {
        // The signal names towerB. The incident lists towerA too, but its signals say which tower they are about.
        val incident = testIncident(
            Verdict.LIKELY_ATTACK,
            listOf(towerA, towerB),
            listOf(testFinding(SignalClass.STRONG, "k1", towerB)),
        )

        val counts = TowerEvidenceCounter.count(listOf(incident))

        assertThat(counts.keys).containsExactly(towerB)
    }

    @Test
    fun noIncidentsGiveNoEvidence() {
        assertThat(TowerEvidenceCounter.count(emptyList())).isEmpty()
    }
}
