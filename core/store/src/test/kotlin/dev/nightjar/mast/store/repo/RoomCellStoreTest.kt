package dev.nightjar.mast.store.repo

import dev.nightjar.mast.core.api.model.entity.CellRole
import dev.nightjar.mast.core.api.model.entity.CellSighting
import dev.nightjar.mast.core.api.store.GeoBox
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.CellKey
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The contract of the core:api fake cell store, run against the Room store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomCellStoreTest {
    private lateinit var db: NightJarDatabase
    private lateinit var store: RoomCellStore

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        store = RoomCellStore(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private val keyA = CellKey.global("lte", "001", "01", 1, 100)
    private val keyB = CellKey.global("lte", "001", "01", 1, 200)

    private fun sighting(
        tsMs: Long,
        key: String = keyA,
        sim: SimSlot? = SimSlot(0),
        lat: Double? = null,
        lon: Double? = null,
        rsrp: Double? = -95.0,
    ) = CellSighting(tsMs = tsMs, sim = sim, cellKey = key, role = CellRole.SERVING, rsrp = rsrp, lat = lat, lon = lon)

    @Test
    fun aSightingWithTheSameKeyRoleSimAndTimeIsReplaced() = runTest {
        db.addSim(slot = 0)
        store.upsertSighting(sighting(10L))
        store.upsertSighting(sighting(10L, rsrp = -80.0))
        store.upsertSighting(sighting(10L, sim = null))

        val stored = store.get(keyA)
        assertEquals(2, stored.size)
        assertEquals(setOf(-80.0, -95.0), stored.map { it.rsrp }.toSet())
        assertEquals(setOf(SimSlot(0), null), stored.map { it.sim }.toSet())
    }

    @Test
    fun getIsNewestFirstAndLimited() = runTest {
        db.addSim(slot = 0)
        listOf(10L, 30L, 20L).forEach { store.upsertSighting(sighting(it)) }

        assertEquals(listOf(30L, 20L, 10L), store.get(keyA).map { it.tsMs })
        assertEquals(listOf(30L), store.get(keyA, limit = 1).map { it.tsMs })
        assertFailsWith<IllegalArgumentException> { store.get(keyA, limit = 0) }
    }

    @Test
    fun historyIsInclusiveAndNewestFirst() = runTest {
        db.addSim(slot = 0)
        listOf(10L, 20L, 30L, 40L).forEach { store.upsertSighting(sighting(it)) }

        assertEquals(listOf(30L, 20L), store.history(keyA, 20L, 30L).map { it.tsMs })
        assertTrue(store.history(keyA, 30L, 20L).isEmpty())
    }

    @Test
    fun queryBoxUsesTheNewestPositionedSightingOfEachCell() = runTest {
        db.addSim(slot = 0)
        store.upsertSighting(sighting(10L, keyA, lat = 10.0, lon = 20.0))
        store.upsertSighting(sighting(20L, keyA, lat = 50.0, lon = 20.0))
        store.upsertSighting(sighting(30L, keyA))
        store.upsertSighting(sighting(15L, keyB, lat = 10.5, lon = 20.5))
        val box = GeoBox(west = 19.0, south = 9.0, east = 21.0, north = 11.0)

        // Cell A moved out of the box with its newest fix; cell B is inside.
        assertEquals(listOf(keyB), store.queryBox(box, limit = 10).map { it.cellKey })
        assertFailsWith<IllegalArgumentException> { store.queryBox(box, limit = 0) }
    }

    @Test
    fun aSlotWithoutSimRowComesBackWithoutSim() = runTest {
        store.upsertSighting(sighting(10L, sim = SimSlot(1)))

        assertEquals(listOf(null), store.get(keyA).map { it.sim })
    }

    @Test
    fun firstSightingIsTheOldestOneAndNullForAnUnknownCell() = runTest {
        db.addSim(slot = 0)
        listOf(30L, 10L, 20L).forEach { store.upsertSighting(sighting(it)) }
        store.upsertSighting(sighting(5L, key = keyB))

        assertEquals(10L, store.firstSighting(keyA)?.tsMs)
        assertEquals(5L, store.firstSighting(keyB)?.tsMs)
        assertEquals(null, store.firstSighting(CellKey.global("lte", "001", "01", 1, 999)))
    }
}
