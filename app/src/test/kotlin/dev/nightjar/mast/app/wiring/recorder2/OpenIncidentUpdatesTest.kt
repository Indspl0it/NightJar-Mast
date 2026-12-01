package dev.nightjar.mast.app.wiring.recorder2

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test

class OpenIncidentUpdatesTest {

    private fun incident(id: Long, verdict: Verdict = Verdict.WORTH_A_LOOK, open: Boolean = true, folds: Int = 1) = Incident(
        id = IncidentId(id),
        type = IncidentType.FORCED_2G,
        verdict = verdict,
        verdictBeforeGates = verdict,
        sims = setOf(SimSlot(0)),
        cells = emptyList(),
        startNs = 1_000,
        endNs = 2_000,
        startEpochMs = 1_700_000_000_000,
        endEpochMs = 1_700_000_001_000,
        open = open,
        foldCount = folds,
        signals = emptyList(),
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    @Test
    fun theFirstListIsNotReplayed() = runTest {
        val updates = OpenIncidentUpdates.from(flowOf(listOf(incident(1), incident(2)))).toList()

        assertThat(updates).isEmpty()
    }

    @Test
    fun aNewIncidentIsOpenedAndAChangedOneIsUpdated() = runTest {
        val lists = flowOf(
            listOf(incident(1)),
            listOf(incident(1), incident(2)),
            listOf(incident(1, Verdict.LIKELY_ATTACK), incident(2)),
        )

        val updates = OpenIncidentUpdates.from(lists).toList()

        assertThat(updates.map { it.incident.id.value to it.change }).containsExactly(
            2L to IncidentChange.OPENED,
            1L to IncidentChange.UPDATED,
        ).inOrder()
        assertThat(updates.last().previousVerdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(updates.first().previousVerdict).isNull()
    }

    @Test
    fun anIncidentThatLeftTheListGivesNoChange() = runTest {
        val lists = flowOf(listOf(incident(1), incident(2)), listOf(incident(2)), listOf(incident(2)))

        assertThat(OpenIncidentUpdates.from(lists).toList()).isEmpty()
    }

    @Test
    fun anIncidentThatIsNotOpenIsSkipped() = runTest {
        val lists = flowOf(emptyList(), listOf(incident(3, open = false)), listOf(incident(3)))

        val updates = OpenIncidentUpdates.from(lists).toList()

        assertThat(updates.map { it.incident.id.value to it.change }).containsExactly(3L to IncidentChange.OPENED)
    }

    @Test
    fun aNewFoldWithTheSameVerdictIsAnUpdate() = runTest {
        val lists = flowOf(listOf(incident(1)), listOf(incident(1, folds = 2)))

        val updates = OpenIncidentUpdates.from(lists).toList()

        assertThat(updates.map { it.change }).containsExactly(IncidentChange.UPDATED)
    }
}
