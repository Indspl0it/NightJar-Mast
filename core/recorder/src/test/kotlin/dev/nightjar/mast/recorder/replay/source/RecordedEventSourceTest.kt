package dev.nightjar.mast.recorder.replay.source

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.recorder.events.EventRowMapper
import dev.nightjar.mast.recorder.events.RecordedEvent
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Test
import kotlin.test.assertFailsWith

/** Ordered replay reads across a reboot, with gap markers, SIM selection and paging. */
class RecordedEventSourceTest {

    // The fixture spans a reboot. Boot "boot-a" ran first: its elapsed clock is high. The wall
    // clock stepped back once during boot A (seq 3). Boot "boot-b" started after a reboot gap:
    // its elapsed clock starts again near 0.
    private val rows = listOf(
        row("boot-a", seq = 1, elapsedS = 5_000, wallS = 100, sim = 0),
        row("boot-a", seq = 2, elapsedS = 5_010, wallS = 110, sim = 1),
        row("boot-a", seq = 3, elapsedS = 5_020, wallS = 105, sim = 0), // Wall clock stepped back.
        row("boot-a", seq = 4, elapsedS = 5_030, wallS = 130, sim = -1),
        row("boot-b", seq = 1, elapsedS = 20, wallS = 300, sim = 0),
        row("boot-b", seq = 2, elapsedS = 30, wallS = 310, sim = 1),
        row("boot-b", seq = 3, elapsedS = 40, wallS = 320, sim = 0),
    )
    private val gaps = listOf(
        RecordedGap(startMs = ms(140), endMs = ms(290), cause = "reboot", sim = null),
        RecordedGap(startMs = ms(315), endMs = ms(316), cause = "bridge_down", sim = 1),
        RecordedGap(startMs = ms(400), endMs = null, cause = "app_killed", sim = null),
    )
    private val reader = FakeReader(rows, gaps)

    @Test
    fun `events follow boot order, then elapsed time and sequence, with gaps between`() = runTest {
        val items = RecordedEventSource(reader, pageSize = 2).replay(ReplayRange(0, ms(1_000))).toList()
        assertThat(items.map(::label)).containsExactly(
            "boot-a/1", "boot-a/2", "boot-a/3", "boot-a/4",
            "gap:reboot",
            "boot-b/1", "boot-b/2",
            "gap:bridge_down",
            "boot-b/3",
            "gap:app_killed",
        ).inOrder()
        assertThat(items.filterIsInstance<ReplayItem.Event>().map { it.bootIndex }).containsExactly(0, 0, 0, 0, 1, 1, 1).inOrder()
    }

    @Test
    fun `a SIM selection keeps that SIM, device-wide events and gaps of the whole phone`() = runTest {
        val items = RecordedEventSource(reader, pageSize = 2).replay(ReplayRange(0, ms(1_000), sims = setOf(0))).toList()
        assertThat(items.map(::label)).containsExactly(
            "boot-a/1", "boot-a/3", "boot-a/4", "gap:reboot", "boot-b/1", "boot-b/3", "gap:app_killed",
        ).inOrder()
    }

    @Test
    fun `the range limits events and gaps`() = runTest {
        val items = RecordedEventSource(reader, pageSize = 3).replay(ReplayRange(ms(300), ms(320))).toList()
        assertThat(items.map(::label)).containsExactly("boot-b/1", "boot-b/2", "gap:bridge_down").inOrder()
    }

    @Test
    fun `each page size gives the same stream`() = runTest {
        val expected = RecordedEventSource(reader, pageSize = 100).replay(ReplayRange(0, ms(1_000))).toList()
        for (size in 1..8) {
            assertThat(RecordedEventSource(reader, pageSize = size).replay(ReplayRange(0, ms(1_000))).toList()).isEqualTo(expected)
        }
    }

    @Test
    fun `a reader that repeats a full page does not loop`() = runTest {
        val stuck = object : RecordedEventReader by reader {
            override suspend fun events(
                bootId: String,
                fromMs: Long,
                toMs: Long,
                sims: Set<Int>,
                after: EventPosition?,
                limit: Int,
            ): List<RecordedEvent> = rows.filter { it.bootId == bootId }.take(limit)
        }
        val items = RecordedEventSource(stuck, pageSize = 2).replay(ReplayRange(0, ms(1_000))).toList()
        assertThat(items.filterIsInstance<ReplayItem.Event>().map { label(it) })
            .containsExactly("boot-a/1", "boot-a/2", "boot-b/1", "boot-b/2").inOrder()
    }

    @Test
    fun `an empty range gives only the gaps in it`() = runTest {
        val items = RecordedEventSource(FakeReader(emptyList(), gaps), pageSize = 2).replay(ReplayRange(0, ms(1_000))).toList()
        assertThat(items.map(::label)).containsExactly("gap:reboot", "gap:bridge_down", "gap:app_killed").inOrder()
    }

    @Test
    fun `a failed read ends the stream with the error`() = runTest {
        val failing = object : RecordedEventReader by reader {
            override suspend fun gaps(fromMs: Long, toMs: Long): List<RecordedGap> = error("read failed")
        }
        assertFailsWith<IllegalStateException> { RecordedEventSource(failing, pageSize = 2).replay(ReplayRange(0, 1)).toList() }
    }

    @Test
    fun `a range that is not valid is refused`() {
        assertFailsWith<IllegalArgumentException> { ReplayRange(10, 5) }
        assertFailsWith<IllegalArgumentException> { ReplayRange(0, 5, sims = setOf(-1)) }
    }

    // The decoder.

    @Test
    fun `a stored row decodes to the event the recorder stored`() {
        val event = NormalizedEvent(
            seq = 42,
            ts_elapsed_ns = 7_000_000_000,
            sim = 1,
            source = Source.SOURCE_QMI,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = "qualcomm",
            ts_wall_ms = ms(500),
            schema_minor = 3,
            raw_refs = listOf(1L, 300L, Long.MAX_VALUE),
            cell_observed = CellObserved(
                cell = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 2),
                serving = true,
                rsrp = -95,
            ),
        )
        val row = EventRowMapper.map(event, bootId = "boot-a", cellKey = null, nowWallMs = 0)
        assertThat(RecordedEventDecoder.decode(row)).isEqualTo(event)
    }

    @Test
    fun `an event without a body decodes to its envelope`() {
        val event = NormalizedEvent(seq = 1, ts_elapsed_ns = 2, sim = -1, backend = "aosp", ts_wall_ms = 3)
        val row = EventRowMapper.map(event, bootId = null, cellKey = null, nowWallMs = 0)
        assertThat(RecordedEventDecoder.decode(row)).isEqualTo(event)
    }

    @Test
    fun `a broken body or a type outside the body fields gives null and the stream keeps going`() = runTest {
        val broken = row("boot-a", seq = 9, elapsedS = 5_040, wallS = 135, sim = 0).copy(payload = byteArrayOf(0x0A, 0x05).toByteString())
        val badType = broken.copy(seq = 10, type = 100, payload = ByteString.EMPTY)
        assertThat(RecordedEventDecoder.decode(broken)).isNull()
        assertThat(RecordedEventDecoder.decode(badType)).isNull()
        val items = RecordedEventSource(FakeReader(listOf(broken, badType), emptyList()), pageSize = 5)
            .replay(ReplayRange(0, ms(1_000))).toList()
        assertThat(items.map { (it as ReplayItem.Event).event }).containsExactly(null, null)
    }

    @Test
    fun `packed references stop at a broken value and at the limit`() {
        assertThat(RecordedEventDecoder.unpackVarints(byteArrayOf(0x01, 0xAC.toByte(), 0x02).toByteString())).containsExactly(1L, 300L).inOrder()
        assertThat(RecordedEventDecoder.unpackVarints(byteArrayOf(0x01, 0x80.toByte()).toByteString())).containsExactly(1L)
        val many = ByteArray(RecordedEventDecoder.MAX_RAW_REFS + 10) { 0x01 }.toByteString()
        assertThat(RecordedEventDecoder.unpackVarints(many)).hasSize(RecordedEventDecoder.MAX_RAW_REFS)
        assertThat(RecordedEventDecoder.unpackVarints(null)).isEmpty()
    }

    // Helpers.

    /** An in-memory reader that keeps the port contract: filtered, ordered pages after a position. */
    private class FakeReader(private val rows: List<RecordedEvent>, private val gaps: List<RecordedGap>) : RecordedEventReader {
        private fun RecordedEvent.matches(fromMs: Long, toMs: Long, sims: Set<Int>) =
            tsMs in fromMs until toMs && (sim < 0 || sims.isEmpty() || sim in sims)

        override suspend fun boots(fromMs: Long, toMs: Long, sims: Set<Int>): List<RecordedBoot> =
            rows.filter { it.matches(fromMs, toMs, sims) }.groupBy { it.bootId }
                .map { (boot, events) -> RecordedBoot(boot, events.minOf { it.tsMs }) }
                .reversed()

        override suspend fun events(
            bootId: String,
            fromMs: Long,
            toMs: Long,
            sims: Set<Int>,
            after: EventPosition?,
            limit: Int,
        ): List<RecordedEvent> = rows
            .filter { it.bootId == bootId && it.matches(fromMs, toMs, sims) }
            .filter { after == null || EventPosition.of(it) > after }
            .sortedBy { EventPosition.of(it) }
            .take(limit)

        override suspend fun gaps(fromMs: Long, toMs: Long): List<RecordedGap> =
            gaps.filter { it.startMs < toMs && (it.endMs == null || it.endMs >= fromMs) }.reversed()
    }

    private fun label(item: ReplayItem): String = when (item) {
        is ReplayItem.Event -> "${item.row.bootId}/${item.row.seq}"
        is ReplayItem.Gap -> "gap:${item.gap.cause}"
    }

    private fun row(bootId: String, seq: Long, elapsedS: Long, wallS: Long, sim: Int): RecordedEvent {
        val event = NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = elapsedS * 1_000_000_000L,
            sim = sim,
            source = Source.SOURCE_QMI,
            backend = "qualcomm",
            ts_wall_ms = ms(wallS),
            cell_observed = CellObserved(cell = CellKey(net_type = NetType.NET_TYPE_LTE, arfcn = 1300, pci = 7), serving = true),
        )
        return EventRowMapper.map(event, bootId, cellKey = null, nowWallMs = 0)
    }

    private fun ms(seconds: Long): Long = WALL0 + seconds * 1_000L

    private companion object {
        const val WALL0 = 1_790_000_000_000L
    }
}
