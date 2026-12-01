package dev.nightjar.mast.app.wiring.recorder

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.recorder.budget.RecorderRetention
import dev.nightjar.mast.recorder.budget.RecorderRetentionRule
import dev.nightjar.mast.recorder.events.RecordedEvent
import dev.nightjar.mast.recorder.health.GapCauseKey
import dev.nightjar.mast.recorder.health.GapRecord
import dev.nightjar.mast.recorder.health.ModemRate
import dev.nightjar.mast.recorder.health.ModemRestart
import dev.nightjar.mast.recorder.runtime.RowPriority
import dev.nightjar.mast.recorder.sampler.serving.ServingCellChange
import dev.nightjar.mast.recorder.sampler.serving.ServingSampleWriter
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.DroppedInterval
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.ModemRateRow
import dev.nightjar.mast.store.api.ModemRestartRow
import dev.nightjar.mast.store.api.MonitoringGapRow
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.api.SimRow
import dev.nightjar.mast.store.api.TowerRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType
import okio.ByteString.Companion.encodeUtf8
import org.junit.Test
import kotlin.time.Duration.Companion.days

@OptIn(ExperimentalCoroutinesApi::class)
class RecorderWriterAdaptersTest {

    private val lookup = RowSimIdLookup()
    private val sims = SimIdTable(lookup)
    private val writer = RecordingBatchingWriter()
    private val cellKey = CellKeys.global("lte", "001", "01", 1L, 1L)

    private fun simRow(id: Long, slot: Int?, firstSeenMs: Long) = SimRow(
        id = id,
        iccidHash = "hash$id",
        slot = slot,
        chipColor = "sim_a",
        firstSeenMs = firstSeenMs,
        lastSeenMs = firstSeenMs,
    )

    private fun event(sim: Int) = RecordedEvent(
        bootId = "boot-a",
        source = 2,
        seq = 41L,
        tsElapsedNs = 5_000_000L,
        tsMs = 1_700_000_000_000L,
        sim = sim,
        confidence = 3,
        backend = "qualcomm",
        type = 12,
        schemaVersion = 1,
        payload = "body".encodeUtf8(),
        rawRefs = "refs".encodeUtf8(),
        cellKey = cellKey,
    )

    private fun sample(netType: NetType = NetType.NET_TYPE_LTE, sim: Int = 0) = CellSample(
        tsMs = 1_700_000_000_000L,
        sim = SimSlot(sim),
        netType = netType,
        band = "B3",
        arfcn = 1300,
        pci = 7,
        cellKey = cellKey,
        tac = 1L,
        rsrp = -95.0,
        rsrq = -10.5,
        sinr = 12.0,
        ta = 3,
        nrState = "none",
        screenOn = true,
    )

    private fun change(tsMs: Long, rsrp: Double? = -90.0) = ServingCellChange(
        tsMs = tsMs,
        sim = SimSlot(0),
        cellKey = cellKey,
        netType = "lte",
        mcc = 1,
        mnc = 1,
        area = 1L,
        cid = 1L,
        pci = 7,
        arfcn = 1300,
        band = "B3",
        rsrp = rsrp,
    )

    @Test
    fun `every priority class maps to the same store class and back`() {
        for (priority in RowPriority.entries) {
            val store = RecorderPriorities.toStore(priority)
            assertThat(store.name).isEqualTo(priority.name)
            assertThat(RecorderPriorities.fromStore(store)).isEqualTo(priority)
        }
        assertThat(BatchingWriter.Priority.entries.map { it.name }).isEqualTo(RowPriority.entries.map { it.name })
    }

    @Test
    fun `the sim table keeps the newest row of each slot`() = runTest {
        sims.set(
            lookup,
            listOf(
                simRow(id = 1, slot = 0, firstSeenMs = 100L),
                simRow(id = 2, slot = 0, firstSeenMs = 200L),
                simRow(id = 3, slot = 1, firstSeenMs = 100L),
                simRow(id = 4, slot = null, firstSeenMs = 300L),
                simRow(id = 5, slot = 99, firstSeenMs = 300L),
            ),
        )

        assertThat(sims.simId(0)).isEqualTo(2L)
        assertThat(sims.simId(1)).isEqualTo(3L)
        assertThat(sims.simId(2)).isNull()
        assertThat(sims.simId(-1)).isNull()
        assertThat(sims.simId(99)).isNull()
    }

    @Test
    fun `a slot keeps its earlier id when the lookup fails`() = runTest {
        var fail = false
        val failing = SimIdTable { slot, atMs ->
            if (fail) throw IllegalStateException("The store is closed.")
            lookup.simIdForSlot(slot, atMs)
        }
        lookup.rows = listOf(simRow(id = 7, slot = 0, firstSeenMs = 1L))
        failing.update(lookup.rows, TestWallClock.wallMs())
        fail = true

        failing.update(lookup.rows + simRow(id = 9, slot = 1, firstSeenMs = 2L), TestWallClock.wallMs())

        assertThat(failing.simId(0)).isEqualTo(7L)
        assertThat(failing.simId(1)).isNull()
        assertThat(failing.allIds()).containsExactly(7L, 9L)
    }

    @Test
    fun `an event maps every field and keeps the event class`() = runTest {
        sims.set(lookup, listOf(simRow(id = 7, slot = 0, firstSeenMs = 1L)))
        val adapter = StoreEventWriter(writer, sims)

        assertThat(adapter.offer(event(sim = 0))).isTrue()

        val queued = writer.rows.single() as QueuedRow.Event
        assertThat(queued.priority).isEqualTo(RecorderPriorities.toStore(event(sim = 0).priority))
        assertThat(queued.priority).isEqualTo(BatchingWriter.Priority.EVENT)
        assertThat(queued.row).isEqualTo(
            EventRow(
                bootId = "boot-a",
                source = 2,
                seq = 41L,
                tsElapsedNs = 5_000_000L,
                tsMs = 1_700_000_000_000L,
                simId = 7L,
                confidence = 3,
                backend = "qualcomm",
                type = 12,
                schemaVersion = 1,
                payload = Blob.of("body".toByteArray()),
                rawRefs = Blob.of("refs".toByteArray()),
                qdbRef = null,
                cellKey = cellKey,
            ),
        )
    }

    @Test
    fun `an event without a sims row or of the device has no sim id`() {
        val adapter = StoreEventWriter(writer, sims)

        adapter.offer(event(sim = 1))
        adapter.offer(event(sim = -1).copy(rawRefs = null))

        val rows = writer.rows.map { (it as QueuedRow.Event).row }
        assertThat(rows.map { it.simId }).containsExactly(null, null)
        assertThat(rows.last().rawRefs).isNull()
        assertThat(adapter.withoutSimRow).isEqualTo(1L)
    }

    @Test
    fun `a refused event is reported and counted`() {
        writer.accept = false
        val adapter = StoreEventWriter(writer, sims)

        assertThat(adapter.offer(event(sim = 0))).isFalse()
        assertThat(adapter.droppedCount).isEqualTo(1L)
    }

    @Test
    fun `a sample maps every field and keeps the sample class`() = runTest {
        sims.set(lookup, listOf(simRow(id = 7, slot = 0, firstSeenMs = 1L)))
        val adapter = StoreServingSampleWriter(writer, MemoryCellDao(), MemoryTowerDao(), sims, MemoryModemHealthDao())

        assertThat(adapter.offer(sample())).isTrue()

        val queued = writer.rows.single() as QueuedRow.Sample
        assertThat(queued.priority).isEqualTo(RecorderPriorities.toStore(ServingSampleWriter.SAMPLE_PRIORITY))
        assertThat(queued.row).isEqualTo(
            CellSampleRow(
                tsMs = 1_700_000_000_000L,
                simId = 7L,
                netType = "lte",
                band = "B3",
                arfcn = 1300,
                pci = 7,
                cellKey = cellKey,
                tac = 1L,
                rsrp = -95.0,
                rsrq = -10.5,
                sinr = 12.0,
                ta = 3,
                nrState = "none",
                screenOn = true,
            ),
        )
    }

    @Test
    fun `a sample that cannot be written is reported and counted`() = runTest {
        val adapter = StoreServingSampleWriter(writer, MemoryCellDao(), MemoryTowerDao(), sims, MemoryModemHealthDao())

        // No sims row for slot 0.
        assertThat(adapter.offer(sample())).isFalse()
        sims.set(lookup, listOf(simRow(id = 7, slot = 0, firstSeenMs = 1L)))
        // A network type without a key.
        assertThat(adapter.offer(sample(netType = NetType.NET_TYPE_UNSPECIFIED))).isFalse()
        writer.accept = false
        assertThat(adapter.offer(sample())).isFalse()

        assertThat(adapter.withoutSimRow).isEqualTo(1L)
        assertThat(adapter.unknownNetType).isEqualTo(1L)
        assertThat(adapter.droppedCount).isEqualTo(1L)
        assertThat(writer.rows).isEmpty()
    }

    @Test
    fun `a cell change writes the aggregate a sighting and the own tower`() = runTest {
        sims.set(lookup, listOf(simRow(id = 7, slot = 0, firstSeenMs = 1L)))
        val cells = MemoryCellDao()
        val towers = MemoryTowerDao()
        val adapter = StoreServingSampleWriter(writer, cells, towers, sims, MemoryModemHealthDao())

        adapter.cellChanged(change(tsMs = 1_000L))
        cells.cells[cellKey] = cells.cells.getValue(cellKey).copy(approxLat = 1.5, approxLon = 2.5, approxAccM = 40.0)
        towers.updateTrust(1L, "{}")
        adapter.cellChanged(change(tsMs = 2_000L, rsrp = null))

        val cell = cells.cells.getValue(cellKey)
        assertThat(cell.servingCount).isEqualTo(2)
        assertThat(cell.firstSeenMs).isEqualTo(1_000L)
        assertThat(cell.lastSeenMs).isEqualTo(2_000L)
        // A change without RSRP keeps the last known value.
        assertThat(cell.lastRsrp).isEqualTo(-90.0)
        assertThat(cell.tacLac).isEqualTo(1L)
        assertThat(cells.sightings.map { it.role }).containsExactly("serving", "serving")
        assertThat(cells.sightings.map { it.simId }).containsExactly(7L, 7L)
        val tower = towers.towers.single()
        assertThat(tower.source).isEqualTo(TowerRow.SOURCE_OWN)
        assertThat(tower.radio).isEqualTo("lte")
        assertThat(tower.firstSeenMs).isEqualTo(1_000L)
        assertThat(tower.lastSeenMs).isEqualTo(2_000L)
        assertThat(tower.lat).isEqualTo(1.5)
        assertThat(tower.lon).isEqualTo(2.5)
        assertThat(tower.rangeM).isEqualTo(40)
        // The trust stages that a detector wrote stay.
        assertThat(tower.trust).isEqualTo("{}")
    }

    @Test
    fun `a local cell gets no tower row`() = runTest {
        val cells = MemoryCellDao()
        val towers = MemoryTowerDao()
        val adapter = StoreServingSampleWriter(writer, cells, towers, sims, MemoryModemHealthDao())
        val localKey = CellKeys.local("nr", 620000, 11)

        adapter.cellChanged(change(tsMs = 1_000L).copy(cellKey = localKey, netType = "nr", mcc = null, cid = null))

        assertThat(cells.cells.keys).containsExactly(localKey)
        assertThat(cells.sightings.single().simId).isNull()
        assertThat(towers.towers).isEmpty()
    }

    @Test
    fun `modem health rows map every field`() = runTest {
        val dao = MemoryModemHealthDao()
        val adapter = StoreModemHealthWriter(dao)

        adapter.writeRates(
            listOf(
                ModemRate(tsMs = 10L, sim = -1, msgClass = "rrc", count = 5, bytes = 500L),
                ModemRate(tsMs = 10L, sim = 1, msgClass = "nas", count = 2, bytes = 80L),
            ),
        )
        adapter.writeRates(emptyList())
        adapter.writeRestart(ModemRestart(tsMs = 20L, reason = "ssr", cellKey = cellKey, crashMarkerRef = 9L))
        adapter.writeGap(GapRecord(startMs = 40L, endMs = 30L, cause = GapCauseKey.WRITER_OVERFLOW, startKnown = false))

        assertThat(dao.rates).containsExactly(
            ModemRateRow(tsMs = 10L, simId = ModemRateRow.MODEM_WIDE, msgClass = "rrc", count = 5, bytes = 500L),
            ModemRateRow(tsMs = 10L, simId = 1L, msgClass = "nas", count = 2, bytes = 80L),
        ).inOrder()
        assertThat(dao.restarts.single()).isEqualTo(
            ModemRestartRow(tsMs = 20L, reason = "ssr", cellKey = cellKey, crashMarkerRef = 9L),
        )
        assertThat(dao.gaps.single()).isEqualTo(
            MonitoringGapRow(startMs = 30L, endMs = 40L, cause = "writer_overflow", simId = null),
        )
    }

    @Test
    fun `a dropped row of any class is reported as a writer overflow`() = runTest {
        val reported = mutableListOf<Pair<Long, Long>>()
        backgroundScope.launch { RecorderWiring.forwardDrops(writer.dropFlow) { from, to -> reported += from to to } }
        runCurrent()

        for ((index, priority) in BatchingWriter.Priority.entries.withIndex()) {
            writer.dropFlow.emit(DroppedInterval(priority, fromMs = index * 10L, toMs = index * 10L + 5, count = 1))
        }
        runCurrent()

        assertThat(reported).containsExactly(0L to 5L, 10L to 15L, 20L to 25L, 30L to 35L).inOrder()
    }

    @Test
    fun `every recorder retention rule becomes the same store rule`() {
        val recorder = RecorderRetention.rules(rawDays = 14, rollupDays = 180)

        val store = RecorderRetentionRules.toStore(recorder)

        assertThat(store).hasSize(recorder.size)
        for ((rule, mapped) in recorder.zip(store.toList())) {
            assertThat(mapped.table).isEqualTo(rule.table)
            assertThat(mapped.timeColumn).isEqualTo(rule.timeColumn)
            assertThat(mapped.window).isEqualTo(rule.window)
            assertThat(mapped.pinAware).isEqualTo(rule.pinAware)
            assertThat(mapped.capBytes).isEqualTo(rule.capBytes)
        }
        assertThat(store.first { it.table == "cell_samples" }.window).isEqualTo(14.days)
    }

    @Test
    fun `a rule that the store refuses is left out`() {
        val bad = RecorderRetentionRule("Bad Table", "ts_ms", 7.days, pinAware = true, capBytes = null)
        val good = RecorderRetentionRule("cell_samples", "ts_ms", 7.days, pinAware = true, capBytes = 1L)

        assertThat(RecorderRetentionRules.toStore(listOf(bad, good)).map { it.table }).containsExactly("cell_samples")
    }
}
