package dev.nightjar.mast.store.repo

import dev.nightjar.mast.core.api.store.TowerKey
import dev.nightjar.mast.core.api.model.entity.TowerRecord
import dev.nightjar.mast.core.api.store.GeoBox
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The contract of the core:api fake tower store, run against the Room store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomTowerStoreTest {
    private lateinit var db: NightJarDatabase
    private lateinit var store: RoomTowerStore

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        store = RoomTowerStore(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun tower(cid: Long, lat: Double? = 10.0, lon: Double? = 20.0, radio: NetType = NetType.NET_TYPE_LTE) =
        TowerRecord(
            radio = radio,
            mcc = 1,
            mnc = 1,
            area = 7L,
            cid = cid,
            lat = lat,
            lon = lon,
            rangeM = 500,
            samples = 3,
            firstSeenMs = 1_000L,
            lastSeenMs = 2_000L,
            trust = """{"stage":"seen"}""",
        )

    @Test
    fun upsertAllGivesIdsFromOneAndKeepsTheIdOnReplace() = runTest {
        store.upsertAll(listOf(tower(1L), tower(2L)))
        store.upsertAll(listOf(tower(1L).copy(samples = 9)))

        assertEquals(tower(1L).copy(id = 1L, samples = 9), store.get(NetType.NET_TYPE_LTE, 1, 1, 7L, 1L))
        assertEquals(2L, store.get(NetType.NET_TYPE_LTE, 1, 1, 7L, 2L)?.id)
        assertEquals(2L, store.count())
    }

    @Test
    fun getOfAnUnknownTowerOrNetworkTypeGivesNull() = runTest {
        store.upsertAll(listOf(tower(1L)))

        assertNull(store.get(NetType.NET_TYPE_LTE, 1, 1, 7L, 99L))
        assertNull(store.get(NetType.NET_TYPE_IWLAN, 1, 1, 7L, 1L))
    }

    @Test
    fun bothFiveGTypesAreStoredAsOneType() = runTest {
        store.upsertAll(listOf(tower(5L, radio = NetType.NET_TYPE_NR_NSA)))

        assertEquals(NetType.NET_TYPE_NR_SA, store.get(NetType.NET_TYPE_NR_NSA, 1, 1, 7L, 5L)?.radio)
        assertEquals(1L, store.count())
    }

    @Test
    fun anUnsupportedNetworkTypeIsRefusedAndNothingChanges() = runTest {
        assertFailsWith<IllegalArgumentException> {
            store.upsertAll(listOf(tower(1L), tower(2L, radio = NetType.NET_TYPE_NTN_NR)))
        }

        assertEquals(0L, store.count())
    }

    @Test
    fun queryBoxListsPositionedTowersByIdWithLimit() = runTest {
        store.upsertAll(
            listOf(tower(1L, 10.0, 20.0), tower(2L, null, null), tower(3L, 10.5, 20.5), tower(4L, 50.0, 20.0)),
        )
        val box = GeoBox(west = 19.0, south = 9.0, east = 21.0, north = 11.0)

        assertEquals(listOf(1L, 3L), store.queryBox(box, limit = 10).map { it.cid })
        assertEquals(listOf(1L), store.queryBox(box, limit = 1).map { it.cid })
        assertFailsWith<IllegalArgumentException> { store.queryBox(box, limit = 0) }
    }

    @Test
    fun queryBoxAcrossTheAntimeridian() = runTest {
        store.upsertAll(listOf(tower(1L, 0.0, 179.5), tower(2L, 0.0, -179.5), tower(3L, 0.0, 0.0)))
        val box = GeoBox(west = 179.0, south = -1.0, east = -179.0, north = 1.0)

        assertEquals(listOf(1L, 2L), store.queryBox(box, limit = 10).map { it.cid })
    }

    private fun addPackRow(cid: Long, lat: Double?, lon: Double?, radio: String = "lte", source: String = "pack") {
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO towers(source, radio, mcc, mnc, area, cid, lat, lon, range_m) VALUES(?, ?, 1, 1, 7, ?, ?, ?, 700)",
            arrayOf<Any?>(source, radio, cid, lat, lon),
        )
    }

    @Test
    fun getAllGivesOneRecordForEachKnownKeyAndLeavesOutTheRest() = runTest {
        store.upsertAll(listOf(tower(1L), tower(2L), tower(5L, radio = NetType.NET_TYPE_NR_SA)))
        val lte1 = TowerKey(NetType.NET_TYPE_LTE, 1, 1, 7L, 1L)
        val lte2 = TowerKey(NetType.NET_TYPE_LTE, 1, 1, 7L, 2L)
        val nrNsa = TowerKey(NetType.NET_TYPE_NR_NSA, 1, 1, 7L, 5L)
        val unknown = TowerKey(NetType.NET_TYPE_LTE, 1, 1, 7L, 99L)
        val unsupported = TowerKey(NetType.NET_TYPE_IWLAN, 1, 1, 7L, 1L)

        val all = store.getAll(listOf(lte1, lte2, nrNsa, unknown, unsupported))

        assertEquals(setOf(lte1, lte2, nrNsa), all.keys)
        assertEquals(1L, all[lte1]?.cid)
        assertEquals(5L, all[nrNsa]?.cid)
        assertEquals(emptyMap(), store.getAll(emptyList()))
    }

    @Test
    fun getAllPrefersTheOwnRowAndSplitsALongListIntoChunks() = runTest {
        store.upsertAll(listOf(tower(1L, lat = 1.0, lon = 2.0)))
        addPackRow(1L, 3.0, 4.0)
        val many = (1L..250L).map { TowerKey(NetType.NET_TYPE_LTE, 1, 1, 7L, it) }

        val all = store.getAll(many)

        assertEquals(1.0, all[many.first()]?.lat)
        assertEquals(1, all.size)
    }

    @Test
    fun databasePositionsAnswerOnlyFromPackRowsWithAPosition() = runTest {
        store.upsertAll(listOf(tower(1L, lat = 1.0, lon = 2.0), tower(2L)))
        addPackRow(1L, 3.0, 4.0)
        addPackRow(3L, null, null)
        addPackRow(4L, 5.0, 6.0, radio = "nr")
        val keys = listOf(
            TowerKey(NetType.NET_TYPE_LTE, 1, 1, 7L, 1L),
            TowerKey(NetType.NET_TYPE_LTE, 1, 1, 7L, 2L),
            TowerKey(NetType.NET_TYPE_LTE, 1, 1, 7L, 3L),
            TowerKey(NetType.NET_TYPE_NR_NSA, 1, 1, 7L, 4L),
        )

        val positions = store.databasePositions(keys)

        assertEquals(3.0, positions[keys[0]]?.lat)
        assertEquals(5.0, positions[keys[3]]?.lat)
        assertEquals(setOf(keys[0], keys[3]), positions.keys)
        assertEquals(3.0, store.databasePosition(NetType.NET_TYPE_LTE, 1, 1, 7L, 1L)?.lat)
    }
}
