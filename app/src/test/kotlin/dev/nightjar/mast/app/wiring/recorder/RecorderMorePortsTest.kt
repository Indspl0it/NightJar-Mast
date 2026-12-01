package dev.nightjar.mast.app.wiring.recorder

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.recorder.health.ModemRate
import dev.nightjar.mast.recorder.location.LocationFix
import dev.nightjar.mast.recorder.location.LocationFixWriter
import dev.nightjar.mast.recorder.nettypespan.OpenSpansClosed
import dev.nightjar.mast.recorder.nettypespan.SpanClosed
import dev.nightjar.mast.recorder.nettypespan.SpanOpened
import dev.nightjar.mast.recorder.rollup.CellMinuteRollup
import dev.nightjar.mast.recorder.rollup.MinuteStats
import dev.nightjar.mast.recorder.rollup.RateMinuteRollup
import dev.nightjar.mast.recorder.rollup.RollupSample
import dev.nightjar.mast.recorder.sampler.neighbour.NeighbourReport
import dev.nightjar.mast.recorder.sampler.neighbour.NeighbourSampleWriter
import dev.nightjar.mast.recorder.sampler.neighbour.NeighbourSighting
import dev.nightjar.mast.recorder.sampler.neighbour.SibNeighbourList
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.CellSampleRollupRow
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.ModemRateRollupRow
import dev.nightjar.mast.store.api.ModemRateRow
import dev.nightjar.mast.store.api.NeighbourReportRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.api.SibNeighbourListRow
import dev.nightjar.mast.store.api.SimRow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecorderMorePortsTest {

    private val lookup = RowSimIdLookup()
    private val sims = SimIdTable(lookup)
    private val writer = RecordingBatchingWriter()
    private val dropTimes = mutableListOf<Long>()
    private val cellKey = CellKeys.global("lte", "001", "01", 1L, 1L)
    private val neighbourKey = CellKeys.global("lte", "001", "01", 1L, 2L)

    private fun simRow(id: Long, slot: Int?, firstSeenMs: Long = 1L) = SimRow(
        id = id,
        iccidHash = "hash$id",
        slot = slot,
        chipColor = "sim_a",
        firstSeenMs = firstSeenMs,
        lastSeenMs = firstSeenMs,
    )

    private fun TestScope.queue(capacity: Int = 16) =
        SequentialStoreQueue(backgroundScope, capacity) { dropTimes += it }

    @Test
    fun `neighbour reports and lists keep every field and the neighbour class`() = runTest {
        sims.set(lookup, listOf(simRow(id = 7, slot = 0)))
        val adapter = StoreNeighbourSampleWriter(writer, queue(), MemoryCellDao(), sims)

        assertThat(adapter.offer(NeighbourReport(10L, SimSlot(0), cellKey, byteArrayOf(1, 2)))).isTrue()
        assertThat(adapter.offer(SibNeighbourList(11L, SimSlot(0), cellKey, byteArrayOf(3)))).isTrue()

        val report = writer.rows[0] as QueuedRow.Neighbours
        val list = writer.rows[1] as QueuedRow.SibNeighbours
        val expectedClass = RecorderPriorities.toStore(NeighbourSampleWriter.PRIORITY)
        assertThat(report.priority).isEqualTo(expectedClass)
        assertThat(list.priority).isEqualTo(expectedClass)
        assertThat(report.row).isEqualTo(NeighbourReportRow(0, 10L, 7L, cellKey, Blob.of(byteArrayOf(1, 2))))
        assertThat(list.row).isEqualTo(SibNeighbourListRow(0, 11L, 7L, cellKey, Blob.of(byteArrayOf(3))))
    }

    @Test
    fun `neighbour rows of a SIM without a sims row are not written`() = runTest {
        val adapter = StoreNeighbourSampleWriter(writer, queue(), MemoryCellDao(), sims)

        assertThat(adapter.offer(NeighbourReport(10L, SimSlot(1), null, byteArrayOf()))).isFalse()
        assertThat(adapter.offer(SibNeighbourList(10L, SimSlot(1), cellKey, byteArrayOf()))).isFalse()

        assertThat(adapter.withoutSimRow).isEqualTo(2L)
        assertThat(writer.rows).isEmpty()
    }

    @Test
    fun `a neighbour sighting writes a sighting row and updates the aggregate`() = runTest {
        sims.set(lookup, listOf(simRow(id = 7, slot = 0)))
        val cells = MemoryCellDao()
        cells.cells[cellKey] =
            CellRow(cellKey = cellKey, netType = "lte", pci = 5, firstSeenMs = 100L, lastSeenMs = 100L)
        val adapter = StoreNeighbourSampleWriter(writer, queue(), cells, sims)

        adapter.offer(NeighbourSighting(200L, SimSlot(0), cellKey, "lte", pci = 9, arfcn = 1300, rsrp = -100.0))
        adapter.offer(NeighbourSighting(50L, SimSlot(0), neighbourKey, null, pci = 3, arfcn = 1300, rsrp = null))
        runCurrent()

        val known = cells.cells.getValue(cellKey)
        assertThat(known.neighbourCount).isEqualTo(1)
        assertThat(known.pci).isEqualTo(5)
        assertThat(known.arfcn).isEqualTo(1300)
        assertThat(known.firstSeenMs).isEqualTo(100L)
        assertThat(known.lastSeenMs).isEqualTo(200L)
        assertThat(known.lastRsrp).isEqualTo(-100.0)
        val added = cells.cells.getValue(neighbourKey)
        assertThat(added.netType).isEqualTo("lte")
        assertThat(added.neighbourCount).isEqualTo(1)
        assertThat(cells.sightings.map { it.role }).containsExactly("neighbour", "neighbour")
        assertThat(cells.sightings.map { it.simId }).containsExactly(7L, 7L)
    }

    @Test
    fun `a location fix keeps every field and the location class`() {
        val adapter = StoreLocationFixWriter(writer)

        assertThat(adapter.offer(LocationFix(10L, 1.5, 2.5, 8.0, 1.2, "gps", moving = true))).isTrue()

        val fix = writer.rows.single() as QueuedRow.Location
        assertThat(fix.priority).isEqualTo(RecorderPriorities.toStore(LocationFixWriter.PRIORITY))
        assertThat(fix.row).isEqualTo(LocationFixRow(0, 10L, 1.5, 2.5, 8.0, 1.2, "gps", true))
        writer.accept = false
        assertThat(adapter.offer(LocationFix(11L, 1.5, 2.5, null, null, "passive", moving = false))).isFalse()
        assertThat(adapter.droppedCount).isEqualTo(1L)
    }

    @Test
    fun `span changes apply in order and an end never comes before the start`() = runTest {
        sims.set(lookup, listOf(simRow(id = 7, slot = 0), simRow(id = 8, slot = 1)))
        val dao = MemorySampleDao()
        val adapter = StoreNetTypeSpanWriter(queue(), dao, sims)

        adapter.offer(SpanOpened(SimSlot(0), 100L, "lte", "none", "on", cellKey))
        adapter.offer(SpanClosed(SimSlot(0), 50L))
        adapter.offer(SpanOpened(SimSlot(0), 200L, "nr", "sa", "unknown", null))
        adapter.offer(SpanOpened(SimSlot(1), 210L, "gsm", "none", "off", null))
        adapter.offer(SpanClosed(SimSlot(2), 300L))
        adapter.offer(OpenSpansClosed(400L))
        runCurrent()

        assertThat(dao.spans.map { Triple(it.simId, it.startMs, it.endMs) }).containsExactly(
            Triple(7L, 100L, 100L),
            Triple(7L, 200L, 400L),
            Triple(8L, 210L, 400L),
        ).inOrder()
        assertThat(dao.spans.first().cipher).isEqualTo("on")
        assertThat(dao.spans.first().cellKey).isEqualTo(cellKey)
        assertThat(adapter.withoutSimRow).isEqualTo(1L)
    }

    @Test
    fun `close all waits for the first read of the sims rows`() = runTest {
        val dao = MemorySampleDao()
        dao.insertSpan(NetTypeSpanRow(simId = 7L, startMs = 10L, netType = "lte"))
        val adapter = StoreNetTypeSpanWriter(queue(), dao, sims)

        adapter.offer(OpenSpansClosed(500L))
        runCurrent()
        assertThat(dao.spans.single().endMs).isNull()
        sims.set(lookup, listOf(simRow(id = 7, slot = null)))
        runCurrent()

        assertThat(dao.spans.single().endMs).isEqualTo(500L)
    }

    @Test
    fun `a full queue drops the write and reports it as an overflow`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val queue = queue(capacity = 1)
        queue.offer(1L) { gate.await() }
        runCurrent()
        assertThat(queue.offer(2L) {}).isTrue()

        assertThat(queue.offer(3L) {}).isFalse()
        queue.offer(4L) { error("A failed write") }.let { assertThat(it).isFalse() }
        gate.complete(Unit)
        runCurrent()

        assertThat(dropTimes).containsExactly(3L, 4L).inOrder()
        assertThat(queue.drops).isEqualTo(2L)
        assertThat(queue.completed).isEqualTo(2L)
    }

    @Test
    fun `a write that throws is counted and the next one runs`() = runTest {
        val queue = queue()
        var ran = false
        queue.offer(1L) { error("A failed write") }
        queue.offer(2L) { ran = true }
        runCurrent()

        assertThat(queue.failures).isEqualTo(1L)
        assertThat(ran).isTrue()
    }

    @Test
    fun `the rollup store reads and writes by slot and keeps a cursor`() = runTest {
        sims.set(lookup, listOf(simRow(id = 7, slot = 0), simRow(id = 8, slot = null)))
        val samples = MemorySampleDao()
        val health = MemoryModemHealthDao()
        val meta = MemoryEventDao()
        samples.samples += CellSampleRow(
            tsMs = 60_000L,
            simId = 7L,
            netType = "lte",
            cellKey = cellKey,
            rsrp = -90.0,
            ta = 2,
            screenOn = true,
        )
        samples.samples += CellSampleRow(tsMs = 60_500L, simId = 8L, netType = "nr", screenOn = false)
        samples.samples += CellSampleRow(tsMs = 120_000L, simId = 7L, netType = "lte", screenOn = true)
        health.rates += ModemRateRow(60_100L, ModemRateRow.MODEM_WIDE, msgClass = "rrc", count = 3, bytes = 90L)
        val store = StoreRollupStore(samples, health, meta, sims, TestWallClock)

        assertThat(store.samples(60_000L, 120_000L)).containsExactly(
            RollupSample(tsMs = 60_000L, sim = 0, netType = "lte", cellKey = cellKey, rsrp = -90.0, ta = 2),
        )
        assertThat(store.samples(120_000L, 60_000L)).isEmpty()
        // The newest sample before the window holds into it.
        assertThat(store.samples(90_000L, 120_000L)).containsExactly(
            RollupSample(tsMs = 60_000L, sim = 0, netType = "lte", cellKey = cellKey, rsrp = -90.0, ta = 2),
        )
        assertThat(store.rates(60_000L, 120_000L))
            .containsExactly(ModemRate(tsMs = 60_100L, sim = -1, msgClass = "rrc", count = 3, bytes = 90L))

        val rollup = CellMinuteRollup(
            sim = 0,
            minuteMs = 60_000L,
            cellKey = cellKey,
            netType = "lte",
            netTypeSeconds = mapOf("nr" to 18, "lte" to 42),
            rsrp = MinuteStats(-95.0, -90.0, -85.0),
            rsrq = null,
            sinr = MinuteStats(1.0, 2.0, 3.0),
            taMin = 1,
            taMax = 2,
            sampleCount = 60,
        )
        store.upsertCellRollups(listOf(rollup, rollup.copy(sim = 1)))
        store.upsertRateRollups(listOf(RateMinuteRollup(60_000L, sim = -1, msgClass = "rrc", count = 3, bytes = 90L)))

        assertThat(samples.rollups.single()).isEqualTo(
            CellSampleRollupRow(
                simId = 7L,
                minuteMs = 60_000L,
                cellKey = cellKey,
                netType = "lte",
                netTypeSeconds = "{\"lte\":42,\"nr\":18}",
                rsrpMin = -95.0,
                rsrpMean = -90.0,
                rsrpMax = -85.0,
                sinrMin = 1.0,
                sinrMean = 2.0,
                sinrMax = 3.0,
                taMin = 1,
                taMax = 2,
                sampleCount = 60,
            ),
        )
        assertThat(store.withoutSimRow).isEqualTo(1L)
        assertThat(health.rateRollups).containsExactly(
            ModemRateRollupRow(60_000L, ModemRateRow.MODEM_WIDE, msgClass = "rrc", count = 3, bytes = 90L),
        )

        assertThat(store.cursor()).isNull()
        store.saveCursor(120_000L)
        assertThat(store.cursor()).isEqualTo(120_000L)
    }

    @Test
    fun `the rollup store reads the sims rows itself when nobody follows them`() = runTest {
        val samples = MemorySampleDao()
        val meta = MemoryEventDao()
        meta.sims.value = listOf(simRow(id = 7, slot = 0))
        // The slot lookup reads the same table, but the store must load its rows itself.
        lookup.rows = meta.sims.value
        samples.samples += CellSampleRow(tsMs = 10L, simId = 7L, netType = "lte", screenOn = true)
        val store = StoreRollupStore(samples, MemoryModemHealthDao(), meta, sims, TestWallClock)

        assertThat(store.samples(0L, 100L).map { it.sim }).containsExactly(0)
    }
}
