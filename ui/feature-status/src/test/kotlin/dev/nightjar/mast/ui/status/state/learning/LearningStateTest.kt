package dev.nightjar.mast.ui.status.state.learning

import app.cash.turbine.test
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest

class LearningStateTest {

    private val sim1 = SimSlot(0)
    private val sim2 = SimSlot(1)

    @Test
    fun anAreaIsLearnedAfterThreeCalendarDays() {
        assertEquals(3, SimLearning.LEARNING_DAYS)
        assertEquals(true, SimLearning(sim1, 2).learning)
        assertEquals(false, SimLearning(sim1, 3).learning)
    }

    @Test
    fun aNewSimShowsForThatSimOnly() {
        val banner = LearningRules.banner(listOf(SimLearning(sim1, 9), SimLearning(sim2, 1)))
        assertEquals(LearningBanner.OneSim(simNumber = 2, day = 1, of = 3), banner)
    }

    @Test
    fun aNewInstallShowsAllSimsWithTheLowestDay() {
        val banner = LearningRules.banner(listOf(SimLearning(sim1, 2), SimLearning(sim2, 1)))
        assertEquals(LearningBanner.AllSims(day = 1, of = 3), banner)
    }

    @Test
    fun noBannerWhenEverySimHasLearned() {
        assertNull(LearningRules.banner(listOf(SimLearning(sim1, 3), SimLearning(sim2, 12))))
        assertNull(LearningRules.banner(emptyList()))
    }

    @Test
    fun visibleFollowsTheSource() = runTest {
        val source = TestLearningSource()
        val provider = LearningBannerProvider(source)
        provider.visible.test {
            assertEquals(false, awaitItem())
            source.state.value = listOf(SimLearning(sim1, 1))
            assertEquals(true, awaitItem())
            source.state.value = listOf(SimLearning(sim1, 3))
            assertEquals(false, awaitItem())
        }
    }

    @Test
    fun theBannerHidesInALearnedAreaAndShowsAgainInAnAreaThatIsNotLearned() = runTest {
        val source = TestLearningSource()
        val provider = LearningBannerProvider(source)
        provider.visible.test {
            assertEquals(false, awaitItem())
            // First area, not learned.
            source.state.value = listOf(SimLearning(sim1, 1))
            assertEquals(true, awaitItem())
            // The area is learned.
            source.state.value = listOf(SimLearning(sim1, 3))
            assertEquals(false, awaitItem())
            // The phone moves to a new area. Its progress starts again.
            source.state.value = listOf(SimLearning(sim1, 0))
            assertEquals(true, awaitItem())
            // The phone returns to the learned area.
            source.state.value = listOf(SimLearning(sim1, 3))
            assertEquals(false, awaitItem())
        }
    }

    @Test
    fun noSourceOrAFailingSourceHidesTheBanner() = runTest {
        LearningBannerProvider(null).visible.test {
            assertEquals(false, awaitItem())
            awaitComplete()
        }
        val failing = object : LearningSource {
            override fun learning(): Flow<List<SimLearning>> = flow { error("baseline store down") }
        }
        LearningBannerProvider(failing).visible.test {
            assertEquals(false, awaitItem())
            awaitComplete()
        }
    }

    private class TestLearningSource : LearningSource {
        val state = MutableStateFlow<List<SimLearning>>(emptyList())
        override fun learning(): Flow<List<SimLearning>> = state
    }

    @Test
    fun theBannerDayCountsFromOneOnTheFirstDayInTheArea() {
        assertEquals(1, currentDay(daysLearned = 0, of = 3))
        assertEquals(2, currentDay(daysLearned = 1, of = 3))
        assertEquals(3, currentDay(daysLearned = 2, of = 3))
        assertEquals(3, currentDay(daysLearned = 9, of = 3))
    }
}
