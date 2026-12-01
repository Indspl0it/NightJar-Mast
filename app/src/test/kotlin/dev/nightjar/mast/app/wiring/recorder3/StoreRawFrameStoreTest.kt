package dev.nightjar.mast.app.wiring.recorder3

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.recorder.raw.CopiedFrame
import dev.nightjar.mast.recorder.raw.PackedRawRefs
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.RawCodec
import dev.nightjar.mast.store.api.RawFrameRow
import kotlinx.coroutines.test.runTest
import okio.ByteString.Companion.toByteString
import org.junit.Test

class StoreRawFrameStoreTest {
    private val now = 1_800_000_000_000L
    private val boot = "boot-a"

    private fun event(id: Long, seq: Long, tsMs: Long, source: Int = 1, refs: List<Long> = listOf(id * 10)) = EventRow(
        id = id,
        bootId = boot,
        source = source,
        seq = seq,
        tsElapsedNs = 0L,
        tsMs = tsMs,
        confidence = 2,
        backend = "test",
        type = 12,
        schemaVersion = 1,
        payload = Blob.EMPTY,
        rawRefs = PackedRawRefs.encode(refs)?.let { Blob.of(it.toByteArray()) },
    )

    private class Tables(val events: List<EventRow>) {
        val frames = mutableListOf<RawFrameRow>()
        var pages = 0

        suspend fun between(fromMs: Long, toMs: Long, limit: Int): List<EventRow> {
            pages++
            return events.filter { it.tsMs >= fromMs && it.tsMs < toMs }
                .sortedWith(compareBy({ it.tsMs }, { it.id }))
                .take(limit)
        }

        suspend fun byRefs(bootId: String, refs: Collection<Long>): List<RawFrameRow> =
            frames.filter { it.bootId == bootId && it.rawRef in refs }

        suspend fun insert(rows: List<RawFrameRow>) {
            for (row in rows) if (frames.none { it.bootId == row.bootId && it.rawRef == row.rawRef }) frames += row
        }
    }

    private fun store(tables: Tables) =
        StoreRawFrameStore(tables::between, tables::byRefs, tables::insert) { now }

    @Test
    fun `a sequence number matches every source in the evidence window, and none outside it`() = runTest {
        val tables = Tables(
            listOf(
                event(1, seq = 7, tsMs = now - 1_000L, source = 1),
                event(2, seq = 7, tsMs = now - 2_000L, source = 2),
                event(3, seq = 8, tsMs = now - 3_000L),
                // Older than the window, and later than the look-ahead.
                event(4, seq = 7, tsMs = now - StoreRawFrameStore.EVIDENCE_LOOKBACK_MS - 1L),
                event(5, seq = 7, tsMs = now + StoreRawFrameStore.EVIDENCE_LOOKAHEAD_MS + 1L),
                // The window ends are included.
                event(6, seq = 9, tsMs = now - StoreRawFrameStore.EVIDENCE_LOOKBACK_MS),
                event(7, seq = 9, tsMs = now + StoreRawFrameStore.EVIDENCE_LOOKAHEAD_MS),
            ),
        )
        val found = store(tables).evidence(listOf(7L, 9L, -1L))
        assertThat(found.map { it.seq to it.rawRefs }).containsExactly(
            9L to listOf(60L),
            7L to listOf(20L),
            7L to listOf(10L),
            9L to listOf(70L),
        )
        assertThat(found.first().bootId).isEqualTo(boot)
        assertThat(found.first().type).isEqualTo(12)
    }

    @Test
    fun `the window is read in pages and a page edge at one millisecond loses no row`() = runTest {
        val ts = now - 10_000L
        val rows = (1L..(StoreRawFrameStore.PAGE_SIZE + 5).toLong()).map { id ->
            // Half the rows share one millisecond at the first page edge.
            event(id, seq = id, tsMs = if (id > StoreRawFrameStore.PAGE_SIZE / 2) ts + 1 else ts)
        }
        val tables = Tables(rows)
        val wanted = listOf(1L, StoreRawFrameStore.PAGE_SIZE.toLong(), StoreRawFrameStore.PAGE_SIZE + 5L)
        val sut = store(tables)
        assertThat(sut.evidence(wanted).map { it.seq }).containsExactlyElementsIn(wanted)
        assertThat(tables.pages).isAtLeast(2)
        assertThat(sut.crowdedSkips).isEqualTo(0)
    }

    @Test
    fun `a crowded millisecond is skipped and counted, and the scan still ends`() = runTest {
        val ts = now - 10_000L
        val crowded = (1L..(StoreRawFrameStore.PAGE_SIZE + 3).toLong()).map { event(it, seq = 100_000L + it, tsMs = ts) }
        val later = event(9_999L, seq = 77L, tsMs = ts + 5)
        val sut = store(Tables(crowded + later))
        val found = sut.evidence(listOf(77L))
        assertThat(found.map { it.seq }).containsExactly(77L)
        assertThat(sut.crowdedSkips).isEqualTo(1)
    }

    @Test
    fun `references that do not decode give no references and are counted`() = runTest {
        val bad = event(1, seq = 5, tsMs = now - 1L).copy(rawRefs = Blob.of(byteArrayOf(0x80.toByte())))
        val none = event(2, seq = 6, tsMs = now - 1L).copy(rawRefs = null)
        val sut = store(Tables(listOf(bad, none)))
        val found = sut.evidence(listOf(5L, 6L))
        assertThat(found.map { it.rawRefs }).containsExactly(emptyList<Long>(), emptyList<Long>())
        assertThat(sut.badRawRefs).isEqualTo(1)
    }

    @Test
    fun `an empty request reads nothing`() = runTest {
        val tables = Tables(listOf(event(1, seq = 1, tsMs = now)))
        assertThat(store(tables).evidence(emptyList())).isEmpty()
        assertThat(store(tables).evidence(listOf(-3L))).isEmpty()
        assertThat(tables.pages).isEqualTo(0)
    }

    @Test
    fun `existing and write keep one row per boot and reference`() = runTest {
        val tables = Tables(emptyList())
        val sut = store(tables)
        val bytes = byteArrayOf(1, 2).toByteString()
        val frame = CopiedFrame(boot, 10L, now, RawCodec.DIAG_HDLC, 0xB0C0, false, true, bytes)
        val gone = CopiedFrame(boot, 11L, now, RawCodec.QMI, null, false, false, null)
        sut.write(listOf(frame, frame, gone))
        assertThat(tables.frames.map { it.rawRef }).containsExactly(10L, 11L)
        assertThat(tables.frames.first().bytes?.toByteArray()).isEqualTo(byteArrayOf(1, 2))
        assertThat(tables.frames.last().available).isFalse()
        assertThat(tables.frames.last().bytes).isNull()
        assertThat(sut.existing(boot, listOf(10L, 11L, 12L, -1L))).containsExactly(10L, 11L)
        assertThat(sut.existing("", listOf(10L))).isEmpty()
        assertThat(sut.existing("boot-b", listOf(10L))).isEmpty()
        sut.write(emptyList())
        assertThat(tables.frames).hasSize(2)
    }

    @Test
    fun `saturating window ends never wrap`() {
        assertThat(StoreRawFrameStore.saturatingAdd(Long.MAX_VALUE, 1L)).isEqualTo(Long.MAX_VALUE)
        assertThat(StoreRawFrameStore.saturatingSubtract(Long.MIN_VALUE, 1L)).isEqualTo(Long.MIN_VALUE)
        assertThat(StoreRawFrameStore.saturatingAdd(1L, 2L)).isEqualTo(3L)
        assertThat(StoreRawFrameStore.saturatingSubtract(5L, 2L)).isEqualTo(3L)
    }
}
