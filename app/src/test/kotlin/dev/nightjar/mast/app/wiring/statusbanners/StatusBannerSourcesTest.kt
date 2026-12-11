package dev.nightjar.mast.app.wiring.statusbanners

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.area.AreaProgress
import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.status.state.learning.LearningRules
import dev.nightjar.mast.ui.status.state.learning.SimLearning
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StatusBannerSourcesTest {
    private val gps = checkNotNull(AreaKey.gps(42.605, -5.603))

    private fun area(seen: Int, learned: Boolean = seen >= 3) =
        AreaProgress(area = gps, daysSeen = minOf(seen, 3), learned = learned, daysNeeded = 3)

    private fun source(
        slots: MutableStateFlow<Map<Int, String>?> = MutableStateFlow(null),
        areas: MutableStateFlow<Map<String, AreaProgress>> = MutableStateFlow(emptyMap()),
    ) = BaselineLearningSource(slots, areas)

    @Test
    fun eachKnownSimHasItsLearningDayInSlotOrder() {
        val list = source().learningOf(
            mapOf(1 to "b", 0 to "a", 2 to "c", 3 to "unknown"),
            mapOf("a" to area(1), "b" to area(3), "c" to area(2)),
        )

        assertThat(list).containsExactly(
            SimLearning(SimSlot(0), day = 0, of = 3),
            SimLearning(SimSlot(1), day = 3, of = 3),
            SimLearning(SimSlot(2), day = 1, of = 3),
        ).inOrder()
        assertThat(list.map { it.learning }).containsExactly(true, false, true).inOrder()
    }

    @Test
    fun aLearnedAreaHidesTheBanner() {
        val list = source().learningOf(mapOf(0 to "a"), mapOf("a" to area(3)))

        assertThat(LearningRules.banner(list)).isNull()
    }

    @Test
    fun aNewAreaThatIsNotLearnedShowsTheBannerAgain() {
        val learned = source().learningOf(mapOf(0 to "a"), mapOf("a" to area(3)))
        val newArea = source().learningOf(mapOf(0 to "a"), mapOf("a" to area(1)))

        assertThat(LearningRules.banner(learned)).isNull()
        assertThat(LearningRules.banner(newArea)).isNotNull()
    }

    @Test
    fun theFirstDayInAnAreaReadsAsDayOne() {
        val list = source().learningOf(mapOf(0 to "a"), mapOf("a" to area(1)))

        assertThat(list.single().day).isEqualTo(0)
        assertThat(list.single().learning).isTrue()
    }

    @Test
    fun aSimWithNoKnownAreaHasNoRowSoUnknownNeverShowsAsLearning() {
        val list = source().learningOf(mapOf(0 to "a", 1 to "b"), mapOf("b" to area(2)))

        assertThat(list.map { it.sim }).containsExactly(SimSlot(1))
    }

    @Test
    fun theDeviceSlotAndAnUnreadSimTableGiveNothing() {
        assertThat(source().learningOf(null, mapOf("a" to area(1)))).isEmpty()
        assertThat(source().learningOf(mapOf(-1 to "a"), mapOf("a" to area(1)))).isEmpty()
    }

    @Test
    fun theFlowFollowsTheAreaStateAndNeverATimer() = runTest {
        val slots = MutableStateFlow<Map<Int, String>?>(mapOf(0 to "a"))
        val areas = MutableStateFlow(mapOf("a" to area(1)))
        val src = source(slots, areas)
        val seen = mutableListOf<List<SimLearning>>()
        val job = backgroundScope.launch { src.learning().collect { seen += it } }
        runCurrent()
        advanceTimeBy(24L * 3_600_000L)
        runCurrent()
        assertThat(seen).hasSize(1)
        assertThat(seen.last().single().day).isEqualTo(0)

        areas.value = mapOf("a" to area(2))
        runCurrent()
        assertThat(seen.last().single().day).isEqualTo(1)

        areas.value = mapOf("a" to area(3))
        runCurrent()
        assertThat(seen.last().single().learning).isFalse()
        job.cancel()
    }

    @Test
    fun theFlowEmitsOnlyWhenTheListChanges() = runTest {
        val slots = MutableStateFlow<Map<Int, String>?>(mapOf(0 to "a"))
        val areas = MutableStateFlow(mapOf("a" to area(1)))
        val src = source(slots, areas)
        val seen = mutableListOf<List<SimLearning>>()
        val job = backgroundScope.launch { src.learning().collect { seen += it } }
        runCurrent()

        // A new map with the same content gives the same list.
        areas.value = mapOf("a" to area(1))
        runCurrent()

        assertThat(seen).hasSize(1)
        job.cancel()
    }

    @Test
    fun theFirstValueIsTheCurrentList() = runTest {
        val slots = MutableStateFlow<Map<Int, String>?>(mapOf(0 to "a"))
        val areas = MutableStateFlow(mapOf("a" to area(2)))

        assertThat(source(slots, areas).learning().first())
            .containsExactly(SimLearning(SimSlot(0), day = 1, of = 3))
    }
}
