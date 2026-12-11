package dev.nightjar.mast.recorder.sampler.neighbour

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SystemInfoObserved
import org.junit.Test

/** Neighbour reports, the 2 s throttle, neighbour sightings and the SIB neighbour list per serving cell. */
@OptIn(ExperimentalCoroutinesApi::class)
class NeighbourSamplerTest {

    private val writer = FakeWriter()
    private val sampler = NeighbourSampler(FakeEventBus(), writer)

    // Reports and the throttle.

    @Test
    fun `neighbours within the window form one report row`() = runTest {
        sampler.onEvent(neighbour(atMs = 0, pci = 10, rsrp = -100))
        sampler.onEvent(neighbour(atMs = 100, pci = 11, rsrp = -105))
        sampler.flushDue(ms(300))
        val row = writer.reports.single()
        assertThat(row.tsMs).isEqualTo(WALL0)
        assertThat(row.sim).isEqualTo(SimSlot(0))
        val entries = NeighbourBlobs.unpackReport(row.neighbours)!!
        assertThat(entries.map { it.pci to it.rsrp }).containsExactly(10 to -100, 11 to -105).inOrder()
        assertThat(entries.first().cellKey).isEqualTo("lte:local:1300:10")
    }

    @Test
    fun `a report is not written before its window ends`() = runTest {
        sampler.onEvent(neighbour(atMs = 0, pci = 10))
        sampler.flushDue(ms(100))
        assertThat(writer.reports).isEmpty()
    }

    @Test
    fun `any later event closes an open report, no timer is needed`() = runTest {
        sampler.onEvent(neighbour(atMs = 0, pci = 10))
        assertThat(writer.reports).isEmpty()
        // A cell event of another SIM, 300 ms later, is outside the window: it closes the report.
        sampler.onEvent(neighbour(atMs = 300, pci = 11, sim = 1))
        assertThat(writer.reports.map { it.sim }).containsExactly(SimSlot(0))
    }

    @Test
    fun `a second report within 2 s of the first is not recorded, a later one is`() = runTest {
        sampler.onEvent(neighbour(atMs = 0, pci = 10))
        sampler.onEvent(neighbour(atMs = 1_500, pci = 11)) // Closes the first report, inside the throttle.
        sampler.onEvent(neighbour(atMs = 1_900, pci = 12))
        sampler.onEvent(neighbour(atMs = 2_100, pci = 13)) // Outside the throttle: a new report.
        sampler.flushDue(ms(3_000))
        val pcis = writer.reports.map { row -> NeighbourBlobs.unpackReport(row.neighbours)!!.map { it.pci } }
        assertThat(pcis).containsExactly(listOf(10), listOf(13)).inOrder()
    }

    @Test
    fun `the throttle is per SIM`() = runTest {
        sampler.onEvent(neighbour(atMs = 0, pci = 10, sim = 0))
        sampler.onEvent(neighbour(atMs = 500, pci = 20, sim = 1))
        sampler.flushDue(ms(1_000))
        assertThat(writer.reports.map { it.sim }).containsExactly(SimSlot(0), SimSlot(1))
    }

    @Test
    fun `a repeated neighbour in one report is kept once, with the latest values`() = runTest {
        sampler.onEvent(neighbour(atMs = 0, pci = 10, rsrp = -100))
        sampler.onEvent(neighbour(atMs = 50, pci = 10, rsrp = -90))
        sampler.flushDue(ms(500))
        val entries = NeighbourBlobs.unpackReport(writer.reports.single().neighbours)!!
        assertThat(entries.map { it.rsrp }).containsExactly(-90)
    }

    @Test
    fun `a serving observation ends the report and the next report carries the serving cell`() = runTest {
        sampler.onEvent(neighbour(atMs = 0, pci = 10))
        sampler.onEvent(serving(atMs = 50, cid = 7))
        assertThat(writer.reports.single().servingCellKey).isNull()
        sampler.onEvent(neighbour(atMs = 2_500, pci = 11))
        sampler.flushDue(ms(3_000))
        assertThat(writer.reports.last().servingCellKey).isEqualTo(servingKey(7))
    }

    @Test
    fun `a report never holds more than the neighbour limit`() = runTest {
        repeat(NeighbourBlobs.MAX_NEIGHBOURS + 10) { sampler.onEvent(neighbour(atMs = 0, pci = it)) }
        sampler.flushDue(ms(500))
        assertThat(NeighbourBlobs.unpackReport(writer.reports.single().neighbours)!!).hasSize(NeighbourBlobs.MAX_NEIGHBOURS)
    }

    @Test
    fun `device-wide events are ignored and a neighbour without a key gets no sighting`() = runTest {
        sampler.onEvent(neighbour(atMs = 0, pci = 10, sim = -1))
        sampler.onEvent(
            event(0, sim = 0, cell = CellObserved(cell = CellKey(net_type = NetType.NET_TYPE_LTE), serving = false, rsrp = -99)),
        )
        sampler.flushDue(ms(500))
        val entry = NeighbourBlobs.unpackReport(writer.reports.single().neighbours)!!.single()
        assertThat(entry.cellKey).isNull()
        assertThat(entry.netType).isEqualTo("lte")
        assertThat(entry.arfcn).isNull()
        assertThat(writer.sightings).isEmpty()
    }

    @Test
    fun `dropped rows are counted`() = runTest {
        writer.accept = false
        sampler.onEvent(neighbour(atMs = 0, pci = 10))
        sampler.flushDue(ms(500))
        assertThat(sampler.dropped).isEqualTo(2) // The report and the sighting.
    }

    // Sightings.

    @Test
    fun `each reported neighbour with a key gets a sighting`() = runTest {
        sampler.onEvent(neighbour(atMs = 0, pci = 10, rsrp = -100))
        sampler.flushDue(ms(500))
        assertThat(writer.sightings.single()).isEqualTo(
            NeighbourSighting(WALL0, SimSlot(0), "lte:local:1300:10", "lte", pci = 10, arfcn = 1300, rsrp = -100.0),
        )
    }

    // SIB neighbour lists.

    @Test
    fun `a new serving cell gets exactly one SIB neighbour list row`() = runTest {
        sampler.onEvent(serving(atMs = 0, cid = 7))
        sampler.onEvent(sib(atMs = 10, cid = 7, name = "SIB5", count = 3, tacs = listOf(100, 101)))
        sampler.onEvent(sib(atMs = 20, cid = 7, name = "SIB5", count = 4))
        val row = writer.lists.single()
        assertThat(row.servingCellKey).isEqualTo(servingKey(7))
        assertThat(NeighbourBlobs.unpackAdvertised(row.advertised))
            .isEqualTo(AdvertisedNeighbours("lte", 3, listOf(100L, 101L)))
    }

    @Test
    fun `a SIB of another cell, a block without neighbours or no serving change gives no row`() = runTest {
        sampler.onEvent(sib(atMs = 0, cid = 7, name = "SIB5", count = 3)) // No serving cell yet.
        sampler.onEvent(serving(atMs = 10, cid = 7))
        sampler.onEvent(sib(atMs = 20, cid = 8, name = "SIB5", count = 3)) // Another cell.
        sampler.onEvent(sib(atMs = 30, cid = 7, name = "SIB1", count = 0)) // No neighbour list.
        assertThat(writer.lists).isEmpty()
    }

    @Test
    fun `an empty neighbour block is a list with no neighbours, and a SIB without a cell uses the serving cell`() =
        runTest {
            sampler.onEvent(serving(atMs = 0, cid = 7))
            sampler.onEvent(event(10, sim = 0, sib = SystemInfoObserved(sib = "sib4")))
            assertThat(NeighbourBlobs.unpackAdvertised(writer.lists.single().advertised))
                .isEqualTo(AdvertisedNeighbours("lte", 0, emptyList()))
        }

    @Test
    fun `each change of serving cell gives its own row, also back to an earlier cell`() = runTest {
        sampler.onEvent(serving(atMs = 0, cid = 7))
        sampler.onEvent(sib(atMs = 10, cid = 7, name = "SIB5", count = 1))
        sampler.onEvent(serving(atMs = 20, cid = 8))
        sampler.onEvent(sib(atMs = 30, cid = 8, name = "SIB5", count = 2))
        sampler.onEvent(serving(atMs = 40, cid = 7))
        sampler.onEvent(sib(atMs = 50, cid = 7, name = "SIB5", count = 1))
        sampler.onEvent(serving(atMs = 60, cid = 7)) // Same cell: no new row.
        sampler.onEvent(sib(atMs = 70, cid = 7, name = "SIB5", count = 1))
        assertThat(writer.lists.map { it.servingCellKey }).containsExactly(servingKey(7), servingKey(8), servingKey(7)).inOrder()
    }

    // The component.

    @Test
    fun `the component writes reports from the bus and keeps an open report when it stops`() = runTest {
        val bus = FakeEventBus()
        val component = NeighbourSampler(bus, writer)
        val job = launch { component.run() }
        runCurrent()
        bus.publish(listOf(neighbour(atMs = 0, pci = 10)))
        runCurrent()
        job.cancel()
        advanceUntilIdle()
        assertThat(writer.reports).hasSize(1)
    }

    // The packed forms.

    @Test
    fun `report blobs round-trip and reject broken input`() {
        val entries = listOf(
            NeighbourEntry("nr", 632_628, 501, -98, -11, "nr:local:632628:501"),
            NeighbourEntry(null, null, null, null, null, null),
        )
        val bytes = NeighbourBlobs.packReport(entries)
        assertThat(NeighbourBlobs.unpackReport(bytes)).isEqualTo(entries)
        assertThat(NeighbourBlobs.unpackReport(bytes.copyOf(bytes.size - 1))).isNull()
        assertThat(NeighbourBlobs.unpackReport(bytes + byteArrayOf(0))).isNull()
        assertThat(NeighbourBlobs.unpackReport(byteArrayOf(2, 0, 0))).isNull()
        assertThat(NeighbourBlobs.unpackReport(ByteArray(0))).isNull()
    }

    @Test
    fun `out-of-range signal values and long keys are stored as not known`() {
        val entry = NeighbourEntry("lte", 1, 2, 40_000, Short.MIN_VALUE.toInt(), "x".repeat(NeighbourBlobs.MAX_KEY_BYTES + 1))
        val back = NeighbourBlobs.unpackReport(NeighbourBlobs.packReport(listOf(entry)))!!.single()
        assertThat(back).isEqualTo(NeighbourEntry("lte", 1, 2, null, null, null))
    }

    @Test
    fun `advertised blobs round-trip, cap their codes and reject broken input`() {
        val list = AdvertisedNeighbours("gsm", 70_000, (0L until 100L).toList() + -1L)
        val back = NeighbourBlobs.unpackAdvertised(NeighbourBlobs.packAdvertised(list))!!
        assertThat(back.count).isEqualTo(0xFFFF)
        assertThat(back.areaCodes).hasSize(NeighbourBlobs.MAX_AREA_CODES)
        assertThat(back.netType).isEqualTo("gsm")
        assertThat(NeighbourBlobs.unpackAdvertised(byteArrayOf(1, 0))).isNull()
    }

    // Helpers.

    private class FakeWriter : NeighbourSampleWriter {
        var accept = true
        val reports = mutableListOf<NeighbourReport>()
        val lists = mutableListOf<SibNeighbourList>()
        val sightings = mutableListOf<NeighbourSighting>()

        override fun offer(report: NeighbourReport): Boolean = accept.also { if (it) reports += report }

        override fun offer(list: SibNeighbourList): Boolean = accept.also { if (it) lists += list }

        override fun offer(sighting: NeighbourSighting): Boolean = accept.also { if (it) sightings += sighting }
    }

    private fun ms(value: Long): Long = value * MS_NS

    private fun neighbour(atMs: Long, pci: Int, rsrp: Int = -100, sim: Int = 0) = event(
        atMs,
        sim,
        cell = CellObserved(
            cell = CellKey(net_type = NetType.NET_TYPE_LTE, arfcn = 1300, pci = pci),
            serving = false,
            rsrp = rsrp,
            rsrq = -10,
        ),
    )

    private fun serving(atMs: Long, cid: Long) = event(
        atMs,
        sim = 0,
        cell = CellObserved(cell = servingProto(cid), serving = true, registered = true, rsrp = -90),
    )

    private fun sib(atMs: Long, cid: Long, name: String, count: Int, tacs: List<Int> = emptyList()) = event(
        atMs,
        sim = 0,
        sib = SystemInfoObserved(sib = name, cell = servingProto(cid), neighbour_count = count, neighbour_tacs = tacs),
    )

    private fun servingProto(cid: Long) =
        CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = cid)

    private fun servingKey(cid: Long) = "lte:001-01:1:$cid"

    private fun event(atMs: Long, sim: Int, cell: CellObserved? = null, sib: SystemInfoObserved? = null) = NormalizedEvent(
        seq = atMs + 1,
        ts_elapsed_ns = atMs * MS_NS,
        ts_wall_ms = WALL0 + atMs,
        sim = sim,
        cell_observed = cell,
        system_info_observed = sib,
    )

    private companion object {
        const val MS_NS = 1_000_000L
        const val WALL0 = 1_790_000_000_000L
    }
}
