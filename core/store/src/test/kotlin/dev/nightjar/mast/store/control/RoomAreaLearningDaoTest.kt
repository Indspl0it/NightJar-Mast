package dev.nightjar.mast.store.control

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.AreaDayRef
import dev.nightjar.mast.store.api.AreaDayRow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomAreaLearningDaoTest {
    private lateinit var db: ControlTestDatabase
    private lateinit var dao: RoomAreaLearningDao

    @Before
    fun setUp() {
        db = ControlTestDatabase.create()
        dao = db.areaLearningDao()
    }

    @After
    fun tearDown() = db.close()

    private fun day(sim: String, area: String, day: Long) = AreaDayRow(sim, area, day)

    @Test
    fun insertsKeepAnExistingRowAndNeverDuplicate() = runTest {
        dao.apply(emptyList(), listOf(day("a", "gps:ezs42", 100), day("a", "gps:ezs42", 101)))
        dao.apply(emptyList(), listOf(day("a", "gps:ezs42", 100), day("a", "gps:ezs42", 102)))

        assertThat(dao.forSim("a").map { it.day }).containsExactly(100L, 101L, 102L).inOrder()
    }

    @Test
    fun forSimGivesOnlyThatSimOrderedByAreaAndDay() = runTest {
        dao.apply(
            emptyList(),
            listOf(
                day("a", "tower:001-01:5", 9),
                day("a", "gps:ezs42", 8),
                day("a", "gps:ezs42", 7),
                day("b", "gps:ezs42", 1),
            ),
        )

        assertThat(dao.forSim("a")).containsExactly(
            day("a", "gps:ezs42", 7),
            day("a", "gps:ezs42", 8),
            day("a", "tower:001-01:5", 9),
        ).inOrder()
        assertThat(dao.forSim("none")).isEmpty()
    }

    @Test
    fun applyDeletesTheAreasFirstThenInserts() = runTest {
        dao.apply(emptyList(), listOf(day("a", "gps:ezs42", 1), day("a", "gps:u4pru", 2)))

        dao.apply(listOf(AreaDayRef("a", "gps:ezs42")), listOf(day("a", "gps:ezs42", 50)))

        assertThat(dao.forSim("a")).containsExactly(day("a", "gps:u4pru", 2), day("a", "gps:ezs42", 50))
    }

    @Test
    fun applyWithAnAreaThatHasNoRowsIsNotAnError() = runTest {
        dao.apply(listOf(AreaDayRef("a", "gps:ezs42")), emptyList())

        assertThat(dao.forSim("a")).isEmpty()
    }

    @Test
    fun deleteSimRemovesOnlyThatSim() = runTest {
        dao.apply(emptyList(), listOf(day("a", "gps:ezs42", 1), day("a", "gps:ezs42", 2), day("b", "gps:ezs42", 1)))

        assertThat(dao.deleteSim("a")).isEqualTo(2)

        assertThat(dao.forSim("a")).isEmpty()
        assertThat(dao.forSim("b")).hasSize(1)
        assertThat(dao.deleteSim("a")).isEqualTo(0)
    }

    @Test
    fun purgeDeletesOldSimsThatAreNotKept() = runTest {
        dao.apply(
            emptyList(),
            listOf(
                day("kept-old", "gps:ezs42", 10),
                day("gone-old", "gps:ezs42", 10),
                day("gone-recent", "gps:ezs42", 10),
                day("gone-recent", "gps:ezs42", 95),
            ),
        )

        // gone-old: latest day 10 is before 90, not kept: deleted.
        // gone-recent: latest day 95 is not before 90: stays whole.
        // kept-old: kept SIM: stays.
        val deleted = dao.purge(setOf("kept-old"), beforeDay = 90)

        assertThat(deleted).isEqualTo(1)
        assertThat(dao.forSim("gone-old")).isEmpty()
        assertThat(dao.forSim("gone-recent")).hasSize(2)
        assertThat(dao.forSim("kept-old")).hasSize(1)
    }

    @Test
    fun purgeWithNoKeptSimDeletesEveryOldSim() = runTest {
        dao.apply(emptyList(), listOf(day("a", "gps:ezs42", 1), day("b", "gps:ezs42", 2)))

        assertThat(dao.purge(emptyList(), beforeDay = 100)).isEqualTo(2)

        assertThat(dao.forSim("a")).isEmpty()
        assertThat(dao.forSim("b")).isEmpty()
    }
}
