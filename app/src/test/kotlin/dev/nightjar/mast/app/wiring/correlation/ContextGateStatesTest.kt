package dev.nightjar.mast.app.wiring.correlation

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.context.gates.ContextGateProvider
import dev.nightjar.mast.context.gates.WitnessLog
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.correlation.group.ElapsedClock
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.replay.pipeline.correlation.ContextGateStates
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** Later gate states only fire a gate; they never take back a result recorded at the finding. */
@OptIn(ExperimentalCoroutinesApi::class)
class ContextGateStatesTest {
    private val sim0 = SimSlot(0)
    private val records = ContextRecords(listOf(sim0))
    private val now = 3_600_000_000_000L
    private val states = ContextGateStates(ContextGateProvider(records, WitnessLog()), ElapsedClock { now })

    @Test
    fun aGateThatDoesNotFireNowIsLeftOutSoTheRecordedResultStays() {
        // The phone is now where 2G is not learned. An old 2G finding from a place where 2G is
        // normal must not rise: the state must not say "2G gate not fired".
        records.setTwoGPresence(sim0, TwoGPresence.NOT_LEARNED, now)
        assertThat(states.states(setOf(sim0))).doesNotContainKey(GateId.TWO_G_NORMAL_HERE)
    }

    @Test
    fun aGateThatFiresNowIsReportedAsFired() {
        records.setTwoGPresence(sim0, TwoGPresence.TWO_G_NORMAL_HERE, now)
        assertThat(states.states(setOf(sim0))).containsEntry(GateId.TWO_G_NORMAL_HERE, true)
    }

    @Test
    fun aCoverageHoleWithAnOldLossIsLeftOut() {
        // One SIM: the coverage hole gate does not fire ("one_sim"), a known answer. Before the
        // fix it replaced a recorded "fired" with false and raised the verdict.
        assertThat(states.states(setOf(sim0))).doesNotContainKey(GateId.COVERAGE_HOLE)
    }

    @Test
    fun theWitnessGateIsNotAStateAndTheDeviceSlotGivesNothing() {
        assertThat(ContextGateStates.LATER_KNOWLEDGE_GATES).doesNotContain(GateId.SECOND_SIM_WITNESS)
        assertThat(states.states(setOf(SimSlot.DEVICE))).isEmpty()
        assertThat(states.states(emptySet())).isEmpty()
    }

    @Test
    fun aChangeOfTheGateStateIsAnEventAndNothingElseIs() = runTest(UnconfinedTestDispatcher()) {
        var events = 0
        backgroundScope.launch { states.changes().collect { events += 1 } }
        val atStart = events

        records.setTwoGPresence(sim0, TwoGPresence.TWO_G_NORMAL_HERE, now)
        val afterChange = events
        records.setTwoGPresence(sim0, TwoGPresence.TWO_G_NORMAL_HERE, now)

        assertThat(afterChange).isEqualTo(atStart + 1)
        assertThat(events).isEqualTo(afterChange)
    }
}
