package dev.nightjar.mast.ui.health.state.lsposed

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class LsposedGuideTest {

    @Test
    fun aReportingPluginMarksEveryStepDone() {
        assertThat(guideStates(LsposedRowState.ACTIVE).values).containsExactly(
            GuideStepState.DONE,
            GuideStepState.DONE,
            GuideStepState.DONE,
            GuideStepState.DONE,
        )
    }

    @Test
    fun aStartingPluginWaitsOnlyForTheRestart() {
        val states = guideStates(LsposedRowState.STARTING)

        assertThat(states.getValue(GuideStep.INSTALL)).isEqualTo(GuideStepState.DONE)
        assertThat(states.getValue(GuideStep.ENABLE)).isEqualTo(GuideStepState.DONE)
        assertThat(states.getValue(GuideStep.SCOPE)).isEqualTo(GuideStepState.DONE)
        assertThat(states.getValue(GuideStep.RESTART)).isEqualTo(GuideStepState.WAITING)
    }

    @Test
    fun aPartlyActivePluginPointsAtTheScope() {
        val states = guideStates(LsposedRowState.DEGRADED)

        assertThat(states.getValue(GuideStep.SCOPE)).isEqualTo(GuideStepState.PARTLY)
        assertThat(states.getValue(GuideStep.INSTALL)).isEqualTo(GuideStepState.DONE)
    }

    @Test
    fun aSilentPluginProvesNothingSoNoStepReadsAsFailed() {
        assertThat(guideStates(LsposedRowState.NOT_ACTIVE).values).containsExactly(
            GuideStepState.NOT_SEEN,
            GuideStepState.NOT_SEEN,
            GuideStepState.NOT_SEEN,
            GuideStepState.NOT_SEEN,
        )
    }

    @Test
    fun everyRowStateGivesAStateForEveryStep() {
        LsposedRowState.entries.forEach { row ->
            assertThat(guideStates(row).keys).containsExactlyElementsIn(GuideStep.entries)
        }
    }
}
