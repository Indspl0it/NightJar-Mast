package dev.nightjar.mast.recorder.events

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.recorder.runtime.RowPriority
import dev.nightjar.mast.recorder.sampler.serving.ServingSampleWriter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.Source
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EventSinkTest {
    private val bootA = "0f1e2d3c-4b5a-6978-8796-a5b4c3d2e1f0"
    private val wallBase = 1_700_000_000_000L

    private class TestClock(private val scope: TestScope, private val wallBase: Long) : Clock {
        override fun elapsedNs(): Long = scope.testScheduler.currentTime * 1_000_000L
        override fun wallMs(): Long = wallBase + scope.testScheduler.currentTime
    }

    private class ListWriter(private val accept: Boolean = true) : RecordedEventWriter {
        val rows = mutableListOf<RecordedEvent>()
        override fun offer(event: RecordedEvent): Boolean {
            if (accept) rows += event
            return accept
        }
    }

    private fun envelope(seq: Long, sim: Int = 0, wallMs: Long = 0L) = NormalizedEvent(
        seq = seq,
        ts_elapsed_ns = seq * 1_000_000L,
        sim = sim,
        source = Source.SOURCE_QMI,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "qualcomm",
        ts_wall_ms = wallMs,
        schema_minor = 2,
    )

    private fun cell(seq: Long, sim: Int, cellId: Long, serving: Boolean = true) = envelope(seq, sim).copy(
        cell_observed = CellObserved(
            cell = CellKey(
                net_type = NetType.NET_TYPE_LTE,
                mcc = "001",
                mnc = "01",
                tac_or_lac = 4660,
                cell_id = cellId,
            ),
            serving = serving,
            rsrp = -95,
        ),
    )

    private fun registration(seq: Long, sim: Int = 0) = envelope(seq, sim).copy(
        registration_state = RegistrationState(state = RegistrationState.State.STATE_REGISTERED_HOME),
    )

    @Test
    fun theRowCarriesEveryColumnAndTheBodyBytes() {
        val event = cell(7, sim = 1, cellId = 256L).copy(raw_refs = listOf(1L, 300L), ts_wall_ms = 5L)

        val row = EventRowMapper.map(event, bootA, cellKey = "key", nowWallMs = 9L)

        assertThat(row.bootId).isEqualTo(bootA)
        assertThat(row.source).isEqualTo(Source.SOURCE_QMI.value)
        assertThat(row.seq).isEqualTo(7L)
        assertThat(row.tsElapsedNs).isEqualTo(7_000_000L)
        assertThat(row.tsMs).isEqualTo(5L)
        assertThat(row.sim).isEqualTo(1)
        assertThat(row.confidence).isEqualTo(Confidence.CONFIDENCE_HIGH.value)
        assertThat(row.backend).isEqualTo("qualcomm")
        assertThat(row.type).isEqualTo(CELL_OBSERVED_FIELD)
        assertThat(row.schemaVersion).isEqualTo(2)
        assertThat(row.payload).isEqualTo(CellObserved.ADAPTER.encode(event.cell_observed!!).toByteString())
        assertThat(row.rawRefs).isEqualTo(byteArrayOf(0x01, 0xAC.toByte(), 0x02).toByteString())
        assertThat(row.cellKey).isEqualTo("key")
        assertThat(row.priority).isEqualTo(RowPriority.EVENT)
        assertThat(ServingSampleWriter.SAMPLE_PRIORITY).isLessThan(RowPriority.EVENT)
    }

    @Test
    fun missingValuesAreMarkedAndNeverInvented() {
        val row = EventRowMapper.map(envelope(1), bootId = null, cellKey = null, nowWallMs = 42L)

        assertThat(row.bootId).isEqualTo(RecordedEvent.UNKNOWN_BOOT_ID)
        assertThat(row.tsMs).isEqualTo(42L)
        assertThat(row.type).isEqualTo(0)
        assertThat(row.payload).isEqualTo(ByteString.EMPTY)
        assertThat(row.rawRefs).isNull()
    }

    @Test
    fun anEmptyBodyKeepsItsType() {
        val row = EventRowMapper.map(envelope(1).copy(cell_observed = CellObserved()), bootA, null, 0L)

        assertThat(row.type).isEqualTo(CELL_OBSERVED_FIELD)
        assertThat(row.payload).isEqualTo(ByteString.EMPTY)
    }

    @Test
    fun eventsAreStampedWithTheServingCellOfTheirSim() = runTest {
        val bus = FakeEventBus()
        val writer = ListWriter()
        val sink = EventSink(bus, writer, { bootA }, TestClock(this, wallBase))
        backgroundScope.launch { sink.run() }
        runCurrent()

        bus.publish(listOf(registration(1, sim = 0)))
        bus.publish(listOf(cell(2, sim = 0, cellId = 256L)))
        bus.publish(listOf(registration(3, sim = 0)))
        bus.publish(listOf(cell(4, sim = 0, cellId = 512L, serving = false)))
        bus.publish(listOf(registration(5, sim = 1)))
        bus.publish(listOf(registration(6, sim = -1)))
        runCurrent()

        val keys = writer.rows.map { it.cellKey }
        assertThat(keys[0]).isNull()
        assertThat(keys[1]).isNotNull()
        assertThat(keys[2]).isEqualTo(keys[1])
        assertThat(keys[3]).isEqualTo(keys[1])
        assertThat(keys[4]).isNull()
        assertThat(keys[5]).isNull()
        assertThat(writer.rows.map { it.tsMs }.toSet()).containsExactly(wallBase)
        assertThat(writer.rows.all { it.bootId == bootA }).isTrue()
    }

    @Test
    fun noEventIsLostAtOneThousandPerSecondForOneMinute() = runTest {
        val bus = FakeEventBus()
        val writer = ListWriter()
        val sink = EventSink(bus, writer, { bootA }, TestClock(this, wallBase))
        backgroundScope.launch { sink.run() }
        runCurrent()

        val total = 60_000
        for (i in 1..total) {
            bus.publish(listOf(registration(i.toLong(), sim = i % 2)))
            delay(1L)
        }
        runCurrent()

        assertThat(writer.rows).hasSize(total)
        assertThat(sink.recorded).isEqualTo(total.toLong())
        assertThat(sink.dropped).isEqualTo(0L)
        assertThat(writer.rows.map { it.seq }).isInStrictOrder()
    }

    @Test
    fun rowsTheWriterDropsAreCounted() = runTest {
        val bus = FakeEventBus()
        val sink = EventSink(bus, ListWriter(accept = false), { null }, TestClock(this, wallBase))
        backgroundScope.launch { sink.run() }
        runCurrent()

        bus.publish(listOf(registration(1), registration(2)))
        runCurrent()

        assertThat(sink.dropped).isEqualTo(2L)
        assertThat(sink.recorded).isEqualTo(0L)
    }

    @Test
    fun theServingCellMapIsBounded() {
        val cells = ServingCells()
        for (sim in 0 until ServingCells.MAX_SIMS + 4) cells.update(cell(sim.toLong(), sim, 256L))

        assertThat(cells.keyOf(0)).isNull()
        assertThat(cells.keyOf(ServingCells.MAX_SIMS + 3)).isNotNull()
    }

    private companion object {
        const val CELL_OBSERVED_FIELD = 10
    }
}
