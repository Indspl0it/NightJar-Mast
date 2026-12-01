package dev.nightjar.mast.recorder.raw

import nightjar.contract.v1.RawFrameRead
import nightjar.contract.v1.RawFrameReadResult
import okio.Buffer
import okio.ByteString

/**
 * The bridge port of the raw frame copier. The app joins it to the bridge client, which sends the
 * request over the bridge socket and returns the answer with the same request ID.
 */
fun interface RawFrameBridge {
    /**
     * Sends [request] to the bridge and returns its answer. Throws when the bridge cannot be
     * reached or does not answer in time. The copier tries again later.
     */
    suspend fun read(request: RawFrameRead): RawFrameReadResult
}

/**
 * One evidence event, as the store has recorded it.
 *
 * @property seq the sequence number of the event (the number that findings use as evidence).
 * @property bootId the boot ID of the events row.
 * @property tsMs the wall-clock time of the event.
 * @property type the field number of the event body, or 0 when the event has no body.
 * @property rawRefs the bridge ring references of the event, decoded with [PackedRawRefs].
 */
data class EvidenceEvent(
    val seq: Long,
    val bootId: String,
    val tsMs: Long,
    val type: Int,
    val rawRefs: List<Long>,
)

/**
 * One raw_frames row, as the copier makes it. The app maps it to the store row.
 *
 * @property bootId the boot that the ring reference belongs to.
 * @property rawRef the ring reference.
 * @property tsMs the wall-clock time of the evidence event that references the frame.
 * @property codec the codec key: [RawFrameClassifier.CODEC_DIAG_HDLC] or [RawFrameClassifier.CODEC_QMI].
 * @property logCode the DIAG log code or the F3 subsystem ID, or null.
 * @property identifierBearing true when the frame can hold SIM card content or another identifier.
 *   Export always drops such frames.
 * @property available false when the ring overwrote the frame before the copy. Then [bytes] is null.
 * @property bytes the frame bytes, or null when the frame is not available.
 */
data class CopiedFrame(
    val bootId: String,
    val rawRef: Long,
    val tsMs: Long,
    val codec: String,
    val logCode: Int?,
    val identifierBearing: Boolean,
    val available: Boolean,
    val bytes: ByteString?,
) {
    init {
        require(bootId.isNotEmpty()) { "A raw frame needs a boot ID." }
        require(rawRef >= 0) { "A ring reference cannot be negative: $rawRef" }
        require(available == (bytes != null)) { "Only an available frame has bytes." }
    }
}

/**
 * The store port of the raw frame copier. The app joins it to the events and raw_frames tables.
 */
interface RawFrameStore {
    /**
     * The recorded events with the sequence numbers [eventSeqs]. A number that the store does
     * not hold (yet) is absent from the result. Several events can share one number when they
     * come from different sources; all of them are returned.
     */
    suspend fun evidence(eventSeqs: Collection<Long>): List<EvidenceEvent>

    /** The references of [rawRefs] that already have a raw_frames row for [bootId]. */
    suspend fun existing(bootId: String, rawRefs: Collection<Long>): Set<Long>

    /** Writes [frames]. A frame whose boot ID and reference already have a row is skipped. */
    suspend fun write(frames: List<CopiedFrame>)
}

/** Reads and writes the packed varint list of the events.raw_refs column. */
object PackedRawRefs {
    /** The most references that one event can carry. */
    const val MAX_REFS: Int = 4_096

    private const val VARINT_MASK = 0x7FL
    private const val VARINT_MORE = 0x80
    private const val VARINT_SHIFT = 7
    private const val MAX_VARINT_BYTES = 10
    private const val LAST_BYTE_MAX = 1

    /**
     * The references in [packed]. Null or empty input gives an empty list. Returns null when the
     * list is malformed: a varint that does not end, a value above the largest Long, or more than
     * [MAX_REFS] values.
     */
    fun decode(packed: ByteString?): List<Long>? {
        if (packed == null || packed.size == 0) return emptyList()
        val out = ArrayList<Long>()
        var value = 0L
        var shift = 0
        var count = 0
        for (i in 0 until packed.size) {
            val b = packed[i].toInt() and BYTE_MASK
            // The 10th byte may only add the top bit of 64; a ring reference never uses it.
            if (count == MAX_VARINT_BYTES - 1 && b > LAST_BYTE_MAX) return null
            value = value or ((b.toLong() and VARINT_MASK) shl shift)
            count++
            if (b and VARINT_MORE == 0) {
                if (value < 0) return null
                if (out.size >= MAX_REFS) return null
                out += value
                value = 0L
                shift = 0
                count = 0
            } else {
                shift += VARINT_SHIFT
                if (count >= MAX_VARINT_BYTES) return null
            }
        }
        return if (count == 0) out else null
    }

    /** [refs] as a packed varint list, or null when [refs] is empty. Negative values are refused. */
    fun encode(refs: List<Long>): ByteString? {
        if (refs.isEmpty()) return null
        val out = Buffer()
        for (ref in refs) {
            require(ref >= 0) { "A ring reference cannot be negative: $ref" }
            var rest = ref
            while (rest and VARINT_MASK.inv() != 0L) {
                out.writeByte(((rest and VARINT_MASK).toInt()) or VARINT_MORE)
                rest = rest ushr VARINT_SHIFT
            }
            out.writeByte(rest.toInt())
        }
        return out.readByteString()
    }

    private const val BYTE_MASK = 0xFF
}
