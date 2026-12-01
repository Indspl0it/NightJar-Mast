package dev.nightjar.mast.app.wiring.recorder3

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.recorder.raw.CopiedFrame
import dev.nightjar.mast.recorder.raw.EvidenceEvent
import dev.nightjar.mast.recorder.raw.PackedRawRefs
import dev.nightjar.mast.recorder.raw.RawFrameStore
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.RawFrameRow
import okio.ByteString.Companion.toByteString
import java.util.concurrent.atomic.AtomicLong

/**
 * The raw frame copier's store port over the events and raw_frames tables.
 *
 * Evidence lookup: an event sequence number is unique only per source and boot. So, like the
 * evidence links of the incident store, a number matches every events row with that number in
 * the evidence window: from [EVIDENCE_LOOKBACK_MS] before now to [EVIDENCE_LOOKAHEAD_MS] after
 * now, the same window as the incident store uses. The copier gets all of them; keeping one
 * frame too many is safe, losing evidence is not.
 *
 * The store has no query by sequence number, so the window is read in pages by time, at most
 * [MAX_SCAN_ROWS] rows per lookup. Each limit that cuts the lookup short is counted:
 * - [cutLookups]: a lookup that stopped at [MAX_SCAN_ROWS],
 * - [crowdedSkips]: more than [PAGE_SIZE] rows at one millisecond, so the rest of that millisecond
 *   was skipped,
 * - [badRawRefs]: events whose ring references do not decode; they give no references.
 *
 * @param eventsBetween The events from a time (inclusive) to a time (exclusive), in time order, at
 *   most a number of rows.
 * @param framesByRefs The raw_frames rows of one boot with the given ring references.
 * @param insertFrames Inserts raw_frames rows; a row whose boot and reference exist is ignored.
 * @param wallMs The wall clock.
 */
class StoreRawFrameStore(
    private val eventsBetween: suspend (fromMs: Long, toMs: Long, limit: Int) -> List<EventRow>,
    private val framesByRefs: suspend (bootId: String, rawRefs: Collection<Long>) -> List<RawFrameRow>,
    private val insertFrames: suspend (List<RawFrameRow>) -> Unit,
    private val wallMs: () -> Long,
) : RawFrameStore {
    private val cut = AtomicLong(0L)
    private val crowded = AtomicLong(0L)
    private val badRefs = AtomicLong(0L)

    /** Lookups that stopped at [MAX_SCAN_ROWS]. */
    val cutLookups: Long get() = cut.get()

    /** Times the rest of one crowded millisecond was skipped. */
    val crowdedSkips: Long get() = crowded.get()

    /** Events whose ring references did not decode. */
    val badRawRefs: Long get() = badRefs.get()

    override suspend fun evidence(eventSeqs: Collection<Long>): List<EvidenceEvent> {
        val wanted = eventSeqs.filterTo(HashSet()) { it >= 0 }
        if (wanted.isEmpty()) return emptyList()
        val now = wallMs()
        val fromMs = saturatingSubtract(now, EVIDENCE_LOOKBACK_MS)
        // The DAO end is exclusive; the evidence window end is inclusive.
        val toMs = saturatingAdd(saturatingAdd(now, EVIDENCE_LOOKAHEAD_MS), 1L)
        val out = ArrayList<EvidenceEvent>()
        var cursor = fromMs
        var seenAtCursor = HashSet<Long>()
        var scanned = 0
        while (cursor < toMs) {
            if (scanned >= MAX_SCAN_ROWS) {
                cut.incrementAndGet()
                NjLog.w(TAG, "An evidence lookup stopped after $MAX_SCAN_ROWS rows.")
                break
            }
            val page = eventsBetween(cursor, toMs, PAGE_SIZE)
            if (page.isEmpty()) break
            for (row in page) {
                if (row.id in seenAtCursor) continue
                scanned++
                if (row.seq in wanted && out.size < MAX_MATCHES) out += evidenceOf(row)
            }
            if (page.size < PAGE_SIZE) break
            val lastMs = page.last().tsMs
            if (lastMs <= cursor) {
                // The whole page is one millisecond: the time cursor cannot move inside it.
                crowded.incrementAndGet()
                if (cursor == Long.MAX_VALUE) break
                cursor += 1
                seenAtCursor = HashSet()
            } else {
                cursor = lastMs
                seenAtCursor = page.filter { it.tsMs == lastMs }.mapTo(HashSet()) { it.id }
            }
        }
        return out
    }

    override suspend fun existing(bootId: String, rawRefs: Collection<Long>): Set<Long> {
        if (bootId.isEmpty()) return emptySet()
        val refs = rawRefs.filter { it >= 0 }.distinct()
        if (refs.isEmpty()) return emptySet()
        val out = HashSet<Long>()
        for (chunk in refs.chunked(MAX_IN_LIST)) {
            for (row in framesByRefs(bootId, chunk)) out += row.rawRef
        }
        return out
    }

    override suspend fun write(frames: List<CopiedFrame>) {
        if (frames.isEmpty()) return
        // One row per boot and reference, also when the copier hands the same frame twice.
        val rows = frames.distinctBy { it.bootId to it.rawRef }.map { rowOf(it) }
        for (chunk in rows.chunked(MAX_IN_LIST)) insertFrames(chunk)
    }

    private fun evidenceOf(row: EventRow): EvidenceEvent {
        val packed = row.rawRefs?.toByteArray()?.toByteString()
        val refs = PackedRawRefs.decode(packed)
        if (refs == null) badRefs.incrementAndGet()
        return EvidenceEvent(
            seq = row.seq,
            bootId = row.bootId,
            tsMs = row.tsMs,
            type = row.type,
            rawRefs = refs.orEmpty(),
        )
    }

    companion object {
        private const val TAG: String = "NjRawFrames"

        /** How far before now an evidence event can be: the incident store's evidence window. */
        const val EVIDENCE_LOOKBACK_MS: Long = 24L * 60L * 60L * 1_000L

        /** How far after now an evidence event can be (a wall clock that moved back). */
        const val EVIDENCE_LOOKAHEAD_MS: Long = 60L * 1_000L

        /** The rows of one page of the window scan. */
        const val PAGE_SIZE: Int = 1_000

        /** The most rows that one lookup reads. */
        const val MAX_SCAN_ROWS: Int = 500_000

        /** The most matches that one lookup returns. */
        const val MAX_MATCHES: Int = 4_096

        /** The most values in one store call. */
        const val MAX_IN_LIST: Int = 500

        /** The store row of [frame]. */
        fun rowOf(frame: CopiedFrame): RawFrameRow = RawFrameRow(
            bootId = frame.bootId,
            rawRef = frame.rawRef,
            tsMs = frame.tsMs,
            codec = frame.codec,
            logCode = frame.logCode,
            identifierBearing = frame.identifierBearing,
            available = frame.available,
            bytes = frame.bytes?.let { Blob.of(it.toByteArray()) },
        )

        internal fun saturatingAdd(a: Long, b: Long): Long {
            val sum = a + b
            return if (((a xor sum) and (b xor sum)) < 0) (if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE) else sum
        }

        internal fun saturatingSubtract(a: Long, b: Long): Long {
            val diff = a - b
            return if (((a xor b) and (a xor diff)) < 0) (if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE) else diff
        }
    }
}
