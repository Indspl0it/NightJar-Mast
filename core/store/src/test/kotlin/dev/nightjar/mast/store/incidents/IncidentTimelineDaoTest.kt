package dev.nightjar.mast.store.incidents

import app.cash.turbine.test
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IncidentTimelineDaoTest {
    private lateinit var db: IncidentTestDatabase

    @Before
    fun setUp() {
        db = IncidentTestDatabase.create()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun overlappingIncidentsComeInOpeningOrder() = runTest {
        val incidents = db.incidentDao()
        val spansStart = incidents.insertIncident(incident(openedMs = 500, lastMs = 1_000))
        val inside = incidents.insertIncident(incident(openedMs = 1_200, lastMs = 1_300))
        val spansEnd = incidents.insertIncident(incident(openedMs = 1_900, lastMs = 5_000))
        incidents.insertIncident(incident(openedMs = 2_000, lastMs = 2_500)) // opens at the exclusive end
        incidents.insertIncident(incident(openedMs = 100, lastMs = 999)) // ends before the range

        assertEquals(
            listOf(spansStart, inside, spansEnd),
            db.timelineDao().incidentsOverlapping(1_000, 2_000).map { it.id },
        )
    }

    @Test
    fun timelineAgreesWithIncidentsBetween() = runTest {
        val incidents = db.incidentDao()
        listOf(0L to 10L, 5L to 50L, 40L to 60L, 70L to 80L).forEach { (opened, last) ->
            incidents.insertIncident(incident(openedMs = opened, lastMs = last))
        }

        assertEquals(incidents.incidentsBetween(20, 70), db.timelineDao().incidentsOverlapping(20, 70))
    }

    @Test
    fun observedLaneUpdatesWhenAnIncidentGrows() = runTest {
        val incidents = db.incidentDao()
        val id = incidents.insertIncident(incident(openedMs = 100, lastMs = 200))

        db.timelineDao().observeIncidentsOverlapping(1_000, 2_000).test {
            assertEquals(emptyList(), awaitItem())
            incidents.updateIncident(incidents.incident(id)!!.copy(lastMs = 1_500, foldCount = 2))
            assertEquals(listOf(id), awaitItem().map { it.id })
            cancelAndIgnoreRemainingEvents()
        }
    }
}
