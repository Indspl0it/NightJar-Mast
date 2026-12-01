package dev.nightjar.mast.correlation.learning

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.correlation.signal.SIM_0
import dev.nightjar.mast.correlation.signal.SIM_1
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith

class LearningTrackerTest {

    @Test
    fun `a rate metric is learning until 7 days of data`() {
        val tracker = trackerWithRate()
        tracker.update(listOf(snapshot(SIM_0, days = 6)))
        assertThat(tracker.stateOf(SIM_0).metrics[RATE]).isEqualTo(MetricLearning(true, 6, 7))
        tracker.update(listOf(snapshot(SIM_0, days = 7)))
        assertThat(tracker.stateOf(SIM_0).metrics[RATE]).isEqualTo(MetricLearning(false, 7, 7))
    }

    @Test
    fun `a SIM with no data shows an always-shown metric as learning from day zero`() {
        val tracker = trackerWithRate()
        tracker.onSimIdentity(SIM_1, "hash-a", START_MS)
        assertThat(tracker.states.value.getValue(SIM_1).metrics).containsExactly(RATE, MetricLearning(true, 0, 7))
        assertThat(tracker.stateOf(SIM_0).anyLearning).isTrue()
    }

    @Test
    fun `the state flow gives each metric per SIM`() = runTest {
        val tracker = trackerWithRate()
        tracker.states.test {
            assertThat(awaitItem()).isEmpty()
            tracker.update(listOf(snapshot(SIM_0, days = 3), snapshot(SIM_0, metric = IDENTITY, days = 9)))
            val state = awaitItem().getValue(SIM_0)
            assertThat(state.metrics).containsExactly(
                IDENTITY,
                MetricLearning(false, 9, 7),
                RATE,
                MetricLearning(true, 3, 7),
            ).inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a ready text with too few days, or an unknown state text, is learning`() {
        val tracker = trackerWithRate()
        tracker.update(listOf(snapshot(SIM_0, days = 5, state = "ready")))
        assertThat(tracker.learningOf(SIM_0, RATE, HOME_PLMN).learning).isTrue()
        tracker.update(listOf(snapshot(SIM_0, days = 10, state = "warming")))
        assertThat(tracker.learningOf(SIM_0, RATE, HOME_PLMN).learning).isTrue()
        tracker.update(listOf(snapshot(SIM_0, days = 11, state = "READY")))
        assertThat(tracker.learningOf(SIM_0, RATE, HOME_PLMN).learning).isFalse()
    }

    @Test
    fun `a network with no baseline is learning, and an unknown network is learning while any network is`() {
        val tracker = trackerWithRate()
        tracker.update(listOf(snapshot(SIM_0, days = 10)))
        assertThat(tracker.learningOf(SIM_0, RATE, HOME_PLMN).learning).isFalse()
        assertThat(tracker.learningOf(SIM_0, RATE, OTHER_PLMN)).isEqualTo(MetricLearning(true, 0, 7))
        assertThat(tracker.learningOf(SIM_0, RATE, null).learning).isFalse()
        tracker.update(listOf(snapshot(SIM_0, days = 2, plmn = OTHER_PLMN)))
        assertThat(tracker.learningOf(SIM_0, RATE, null).learning).isTrue()
        // The status shows the network with the most days.
        assertThat(tracker.stateOf(SIM_0).metrics[RATE]).isEqualTo(MetricLearning(false, 10, 7))
    }

    @Test
    fun `a SIM change restarts learning for that SIM only`() {
        val tracker = trackerWithRate()
        tracker.onSimIdentity(SIM_0, "hash-a", START_MS)
        tracker.onSimIdentity(SIM_1, "hash-b", START_MS)
        tracker.update(listOf(snapshot(SIM_0, days = 10), snapshot(SIM_1, days = 10)))
        val changeMs = START_MS + 20 * DAY_MS
        tracker.onSimIdentity(SIM_0, "hash-c", changeMs)

        assertThat(tracker.stateOf(SIM_0).metrics[RATE]).isEqualTo(MetricLearning(true, 0, 7))
        assertThat(tracker.stateOf(SIM_1).metrics[RATE]).isEqualTo(MetricLearning(false, 10, 7))
        // A late snapshot of the old SIM is ignored; a new one counts.
        tracker.update(listOf(snapshot(SIM_0, days = 10, updatedMs = changeMs - 1)))
        assertThat(tracker.stateOf(SIM_0).metrics[RATE]?.learning).isTrue()
        tracker.update(listOf(snapshot(SIM_0, days = 1, updatedMs = changeMs + DAY_MS)))
        assertThat(tracker.stateOf(SIM_0).metrics[RATE]).isEqualTo(MetricLearning(true, 1, 7))
    }

    @Test
    fun `the same SIM identity again changes nothing`() {
        val tracker = trackerWithRate()
        tracker.onSimIdentity(SIM_0, "hash-a", START_MS)
        tracker.update(listOf(snapshot(SIM_0, days = 10)))
        tracker.onSimIdentity(SIM_0, "hash-a", START_MS + DAY_MS)
        assertThat(tracker.stateOf(SIM_0).metrics[RATE]?.learning).isFalse()
    }

    @Test
    fun `an older snapshot never replaces a newer one`() {
        val tracker = trackerWithRate()
        tracker.update(listOf(snapshot(SIM_0, days = 10)))
        tracker.update(listOf(snapshot(SIM_0, days = 3)))
        assertThat(tracker.stateOf(SIM_0).metrics[RATE]?.daysCollected).isEqualTo(10)
    }

    @Test
    fun `the key limit drops the key updated longest ago`() {
        val tracker = LearningTracker(LearningConfig(maxKeys = 1, alwaysShown = setOf(RATE)))
        tracker.update(listOf(snapshot(SIM_0, days = 10, updatedMs = START_MS)))
        tracker.update(listOf(snapshot(SIM_0, days = 2, plmn = OTHER_PLMN, updatedMs = START_MS + 1)))
        assertThat(tracker.learningOf(SIM_0, RATE, HOME_PLMN)).isEqualTo(MetricLearning(true, 0, 7))
        assertThat(tracker.droppedKeys).isEqualTo(1L)
    }

    @Test
    fun `per-metric days come from the config`() {
        val tracker = LearningTracker(LearningConfig(daysRequired = mapOf(IDENTITY to 3), alwaysShown = setOf(RATE)))
        tracker.update(listOf(snapshot(SIM_0, metric = IDENTITY, days = 3, state = "ready")))
        assertThat(tracker.learningOf(SIM_0, IDENTITY, HOME_PLMN)).isEqualTo(MetricLearning(false, 3, 3))
    }

    @Test
    fun `by default no metric is shown before data arrives`() {
        val tracker = LearningTracker()
        tracker.onSimIdentity(SIM_1, "hash-a", START_MS)
        assertThat(tracker.states.value.getValue(SIM_1).metrics).isEmpty()
        assertThat(LearningConfig().alwaysShown).isEmpty()
    }

    @Test
    fun `bad settings and a blank SIM identity are refused`() {
        assertFailsWith<IllegalArgumentException> { LearningConfig(defaultDaysRequired = 0) }
        assertFailsWith<IllegalArgumentException> { LearningConfig(daysRequired = mapOf(RATE to 0)) }
        assertFailsWith<IllegalArgumentException> { LearningConfig(maxKeys = 0) }
        assertFailsWith<IllegalArgumentException> { trackerWithRate().onSimIdentity(SIM_0, " ", START_MS) }
    }
}
