package dev.nightjar.mast.app.wiring.statusbanners

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.readers.TestTableChanges
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.status.state.learning.SimLearning
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

class StatusBannerSourcesTest {

    @Test
    fun eachKnownSimHasItsLearningDay() {
        val progress = mapOf(
            "a" to SimBaselineProgress(days = 3, learning = true),
            "b" to SimBaselineProgress(days = 9, learning = false),
            "c" to SimBaselineProgress(days = 12, learning = true),
        )
        val source = BaselineLearningSource(flowOf(null), { progress[it] }, learningDays = { 7 }, changes = TestTableChanges())
        val list = source.learningOf(mapOf(1 to "b", 0 to "a", 2 to "c", 3 to "unknown"))
        assertThat(list).containsExactly(
            SimLearning(SimSlot(0), day = 3, of = 7),
            SimLearning(SimSlot(1), day = 7, of = 7),
            SimLearning(SimSlot(2), day = 6, of = 7),
        ).inOrder()
        assertThat(list.map { it.learning }).containsExactly(true, false, true).inOrder()
        assertThat(source.learningOf(null)).isEmpty()
    }

    @Test
    fun theFlowEmitsForTheCurrentSims() = runTest {
        val slots = MutableStateFlow<Map<Int, String>?>(mapOf(0 to "a"))
        val source = BaselineLearningSource(
            slots = slots,
            progressOf = { SimBaselineProgress(days = 1, learning = true) },
            learningDays = { 7 },
            io = StandardTestDispatcher(testScheduler),
            changes = TestTableChanges(),
        )
        assertThat(source.learning().first()).containsExactly(SimLearning(SimSlot(0), day = 1, of = 7))
    }

    @Test
    fun theListIsReadAgainWhenTheBaselinesChangeAndNeverOnATimer() = runTest {
        var days = 1
        val tables = TestTableChanges()
        val source = BaselineLearningSource(
            slots = flowOf(mapOf(0 to "a")),
            progressOf = { SimBaselineProgress(days = days, learning = true) },
            learningDays = { 7 },
            io = StandardTestDispatcher(testScheduler),
            changes = tables,
        )
        val seen = mutableListOf<Int>()
        val job = backgroundScope.launch { source.learning().collect { list -> seen += list.single().day } }
        runCurrent()
        advanceTimeBy(24L * 3_600_000L)
        runCurrent()
        assertThat(seen).containsExactly(1)

        days = 2
        tables.changed("baselines")
        runCurrent()
        assertThat(seen).containsExactly(1, 2).inOrder()
        job.cancel()
    }
}
