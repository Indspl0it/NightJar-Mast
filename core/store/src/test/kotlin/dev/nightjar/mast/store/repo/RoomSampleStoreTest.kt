package dev.nightjar.mast.store.repo

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.store.api.SibNeighbourListRow
import dev.nightjar.mast.store.api.NeighbourReportRow
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.core.api.store.NeighbourEvidence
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
import kotlin.test.assertNull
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
    fun changeSamplesKeepOnlyTheRowsWhereTheTypeTheCellOrTheNrStateChanged() = runTest {
        db.addSim(slot = 0)
        val a = CellKeys.global("lte", "001", "01", 7, 1L)
        val b = CellKeys.global("lte", "001", "01", 7, 2L)
        store.appendSamples(
            listOf(
                sample(10L).copy(cellKey = a),
                sample(20L, rsrp = -95.0).copy(cellKey = a),
                sample(30L, rsrp = -80.0).copy(cellKey = a),
                sample(40L).copy(cellKey = b),
                sample(50L, rsrp = -70.0).copy(cellKey = b),
                sample(60L, NetType.NET_TYPE_GSM).copy(cellKey = null),
                sample(70L, NetType.NET_TYPE_GSM, rsrp = -60.0).copy(cellKey = null),
                sample(80L).copy(cellKey = a),
                sample(90L, NetType.NET_TYPE_NR_NSA, nrState = "nsa").copy(cellKey = null),
                sample(100L, NetType.NET_TYPE_NR_SA, nrState = "sa").copy(cellKey = null),
            ),
        )

        val changes = store.changeSamples(SimSlot(0), 0L, 1_000L)

        assertEquals(listOf(10L, 40L, 60L, 80L, 90L, 100L), changes.map { it.tsMs })
        // The first row of a range is always in, whatever came before it.
        assertEquals(listOf(20L, 40L), store.changeSamples(SimSlot(0), 20L, 50L).map { it.tsMs })
        assertTrue(store.changeSamples(SimSlot(0), 50L, 20L).isEmpty())
        assertTrue(store.changeSamples(SimSlot(1), 0L, 1_000L).isEmpty())
        // The rows are whole samples, as samples gives them.
        assertEquals(store.samples(SimSlot(0), 40L, 40L), store.changeSamples(SimSlot(0), 40L, 40L))
    }

    @Test
    fun theLastSampleBeforeATimeIsOneRowInsideTheLookBack() = runTest {
        db.addSim(slot = 0)
        store.appendSamples(listOf(sample(100L), sample(200L, NetType.NET_TYPE_GSM), sample(300L, NetType.NET_TYPE_NR_SA, nrState = "sa")))

        // The newest sample strictly before the time.
        assertEquals(200L, store.lastSampleBefore(SimSlot(0), 300L, lookBackMs = 1_000L)?.tsMs)
        assertEquals(NetType.NET_TYPE_GSM, store.lastSampleBefore(SimSlot(0), 300L, lookBackMs = 1_000L)?.netType)
        assertEquals(300L, store.lastSampleBefore(SimSlot(0), 301L, lookBackMs = 1_000L)?.tsMs)
        // Not older than the look-back: the sample at 200 is 100 ms before 300, the one at 100 is 200 ms before.
        assertEquals(200L, store.lastSampleBefore(SimSlot(0), 300L, lookBackMs = 100L)?.tsMs)
        assertNull(store.lastSampleBefore(SimSlot(0), 1_000L, lookBackMs = 100L))
        assertNull(store.lastSampleBefore(SimSlot(0), 100L, lookBackMs = 1_000L))
        assertNull(store.lastSampleBefore(SimSlot(0), 0L, lookBackMs = 1_000L))
        assertNull(store.lastSampleBefore(SimSlot(1), 300L, lookBackMs = 1_000L))
        assertNull(store.lastSampleBefore(SimSlot.DEVICE, 300L, lookBackMs = 1_000L))
    }

    @Test
    fun purgeRemovesTheOldSamplesOfEverySimAndKeepsTheNewOnes() = runTest {
        db.addSim(slot = 0)
        db.addSim(slot = 1)
        store.appendSamples(
            listOf(
                sample(10L),
                sample(20L),
                sample(30L),
                sample(15L).copy(sim = SimSlot(1)),
                sample(25L).copy(sim = SimSlot(1)),
            ),
        )

        // Older than 20: 10 on SIM 0 and 15 on SIM 1.
        assertEquals(2, store.purgeBefore(20L))

        assertEquals(listOf(20L, 30L), store.samples(SimSlot(0), 0L, 100L).map { it.tsMs })
        assertEquals(listOf(25L), store.samples(SimSlot(1), 0L, 100L).map { it.tsMs })
        assertEquals(0, store.purgeBefore(20L))
    }

    @Test
    fun purgeWithNoSimRowsRemovesNothing() = runTest {
        assertEquals(0, store.purgeBefore(1_000L))
    }

    @Test
    fun purgeRemovesOldSamplesAndCountsThem() = runTest {
        db.addSim(slot = 0)
        store.appendSamples(listOf(sample(10L), sample(20L)))

        assertEquals(1, store.purgeBefore(20L))
        assertEquals(listOf(20L), store.samples(SimSlot(0), 0L, 100L).map { it.tsMs })
    }

    private fun reportBlob(count: Int): Blob {
        val bytes = ByteArray(3 + count * 2)
        bytes[0] = 1
        bytes[1] = (count shr 8).toByte()
        bytes[2] = count.toByte()
        return Blob.of(bytes)
    }

    private fun advertisedBlob(count: Int): Blob = Blob.of(byteArrayOf(1, 2, (count shr 8).toByte(), count.toByte(), 0, 0))

    @Test
    fun neighbourEvidenceReadsTheNewestAdvertisedListAndTheLargestReportOfTheCell() = runTest {
        val simId = db.addSim(slot = 0)
        val cell = "lte:001:01:1:100"
        val dao = db.sampleDao()
        dao.insertNeighbourReports(
            listOf(
                NeighbourReportRow(tsMs = 10L, simId = simId, servingCellKey = cell, neighbours = reportBlob(2)),
                NeighbourReportRow(tsMs = 20L, simId = simId, servingCellKey = cell, neighbours = reportBlob(5)),
                NeighbourReportRow(tsMs = 20L, simId = simId, servingCellKey = "lte:001:01:1:200", neighbours = reportBlob(9)),
                NeighbourReportRow(tsMs = 500L, simId = simId, servingCellKey = cell, neighbours = reportBlob(7)),
            ),
        )
        dao.insertSibLists(listOf(SibNeighbourListRow(tsMs = 15L, simId = simId, servingCellKey = cell, advertised = advertisedBlob(0))))

        val evidence = store.neighbourEvidence(SimSlot(0), cell, 0L, 100L)

        assertEquals(NeighbourEvidence(advertisedCount = 0, reportedCount = 5), evidence)
    }

    @Test
    fun neighbourEvidenceIsUnknownWithoutRowsAndForABadSimOrRange() = runTest {
        db.addSim(slot = 0)
        val cell = "lte:001:01:1:100"

        assertEquals(NeighbourEvidence.UNKNOWN, store.neighbourEvidence(SimSlot(0), cell, 0L, 100L))
        assertEquals(NeighbourEvidence.UNKNOWN, store.neighbourEvidence(SimSlot(1), cell, 0L, 100L))
        assertEquals(NeighbourEvidence.UNKNOWN, store.neighbourEvidence(SimSlot(0), cell, 100L, 0L))
    }

    @Test
    fun theBlobCountsFollowThePackedForms() {
        assertEquals(0, RoomSampleStore.advertisedCountOf(Blob.EMPTY))
        assertEquals(300, RoomSampleStore.advertisedCountOf(advertisedBlob(300)))
        assertEquals(null, RoomSampleStore.advertisedCountOf(Blob.of(byteArrayOf(2, 2, 0, 1, 0, 0))))
        assertEquals(null, RoomSampleStore.advertisedCountOf(Blob.of(byteArrayOf(1, 2))))
        assertEquals(3, RoomSampleStore.reportCountOf(reportBlob(3)))
        assertEquals(null, RoomSampleStore.reportCountOf(Blob.EMPTY))
        assertEquals(null, RoomSampleStore.reportCountOf(Blob.of(byteArrayOf(9, 0, 1))))
    }
}
