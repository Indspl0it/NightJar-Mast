package dev.nightjar.mast.store.repo

import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.store.SampleRollup
import dev.nightjar.mast.dal.api.plugin.SimSlot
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
import kotlin.test.assertTrue

/** The contract of the core:api fake sample store, run against the Room store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomSampleStoreTest {
    private lateinit var db: NightJarDatabase
    private lateinit var store: RoomSampleStore

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        store = RoomSampleStore(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun sample(
        tsMs: Long,
        netType: NetType = NetType.NET_TYPE_LTE,
        rsrp: Double? = -90.0,
        nrState: String? = null,
    ) = CellSample(tsMs = tsMs, sim = SimSlot(0), netType = netType, rsrp = rsrp, nrState = nrState, screenOn = true)

    @Test
    fun samplesRoundTripOldestFirstAndInclusive() = runTest {
        db.addSim(slot = 0)
        store.appendSamples(listOf(sample(30L), sample(10L), sample(20L, NetType.NET_TYPE_NR_NSA, nrState = "nsa")))

        assertEquals(
            listOf(sample(10L), sample(20L, NetType.NET_TYPE_NR_NSA, nrState = "nsa"), sample(30L)),
            store.samples(SimSlot(0), 10L, 30L),
        )
        assertTrue(store.samples(SimSlot(0), 30L, 10L).isEmpty())
        assertTrue(store.samples(SimSlot(1), 0L, 100L).isEmpty())
    }

    @Test
    fun aSlotWithoutSimRowOrANetworkTypeWithoutKeyIsSkipped() = runTest {
        db.addSim(slot = 0)
        store.appendSamples(
            listOf(
                sample(10L).copy(sim = SimSlot(1)),
                sample(11L, NetType.NET_TYPE_IWLAN),
                sample(12L),
            ),
        )

        assertEquals(listOf(12L), store.samples(SimSlot(0), 0L, 100L).map { it.tsMs })
        assertEquals(2L, store.skippedCount)
    }

    @Test
    fun rollupsFollowTheFakeRules() = runTest {
        db.addSim(slot = 0)
        store.appendSamples(
            listOf(
                sample(0L, rsrp = -100.0),
                sample(40L, NetType.NET_TYPE_GSM, rsrp = -80.0),
                sample(120L, rsrp = null),
            ),
        )

        val rollups = store.rollups(SimSlot(0), 0L, 200L, bucketMs = 100L)

        assertEquals(
            listOf(
                SampleRollup(SimSlot(0), 0L, 2, mapOf("lte" to 40L, "gsm" to 60L), -90.0),
                SampleRollup(SimSlot(0), 100L, 1, mapOf("lte" to 0L), null),
            ),
            rollups,
        )
        assertFailsWith<IllegalArgumentException> { store.rollups(SimSlot(0), 0L, 200L, bucketMs = 0L) }
    }

    @Test
    fun purgeRemovesOldSamplesAndCountsThem() = runTest {
        db.addSim(slot = 0)
        store.appendSamples(listOf(sample(10L), sample(20L)))

        assertEquals(1, store.purgeBefore(20L))
        assertEquals(listOf(20L), store.samples(SimSlot(0), 0L, 100L).map { it.tsMs })
    }
}
