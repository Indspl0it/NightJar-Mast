package dev.nightjar.mast.recorder.replay.source

import dev.nightjar.mast.recorder.events.RecordedEvent
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import okio.Buffer
import okio.ByteString
import java.io.IOException

/**
 * Turns an events-table row back into the normalized event that the recorder stored. It is the
 * reverse of the recorder's row mapper: the envelope comes from the row columns, and the body is
 * the stored body bytes under their field number. A body type that this app version does not know
 * stays in the unknown fields of the event.
 */
object RecordedEventDecoder {
    /** The body field numbers. Lower numbers are envelope fields, 100 is the raw references. */
    private val BODY_FIELDS = 10..99

    /** The most raw references read from one row. */
    const val MAX_RAW_REFS: Int = 1_024

    private const val WIRE_LENGTH_DELIMITED = 2
    private const val VARINT_MASK = 0x7F
    private const val VARINT_MORE = 0x80
    private const val VARINT_SHIFT = 7
    private const val MAX_VARINT_BYTES = 10

    /**
     * The normalized event of [row], or null when the row is broken: a body type outside the body
     * fields, or body bytes that do not decode.
     */
    fun decode(row: RecordedEvent): NormalizedEvent? {
        if (row.type != 0 && row.type !in BODY_FIELDS) return null
        val envelope = NormalizedEvent(
            seq = row.seq,
            ts_elapsed_ns = row.tsElapsedNs,
            sim = row.sim,
            source = Source.fromValue(row.source) ?: Source.SOURCE_UNSPECIFIED,
            confidence = Confidence.fromValue(row.confidence) ?: Confidence.CONFIDENCE_UNSPECIFIED,
            backend = row.backend,
            ts_wall_ms = row.tsMs,
            schema_minor = row.schemaVersion,
            raw_refs = unpackVarints(row.rawRefs),
        )
        if (row.type == 0) return envelope
        val bytes = Buffer()
            .write(NormalizedEvent.ADAPTER.encode(envelope))
            .also { writeVarint(it, (row.type shl 3) or WIRE_LENGTH_DELIMITED) }
            .also { writeVarint(it, row.payload.size) }
            .write(row.payload)
        return try {
            NormalizedEvent.ADAPTER.decode(bytes)
        } catch (_: IOException) {
            null
        } catch (_: IllegalStateException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * The values of a packed list of unsigned varints. A broken list gives the values before the
     * break. At most [MAX_RAW_REFS] values are read.
     */
    internal fun unpackVarints(packed: ByteString?): List<Long> {
        if (packed == null || packed.size == 0) return emptyList()
        val out = ArrayList<Long>()
        var index = 0
        while (index < packed.size && out.size < MAX_RAW_REFS) {
            var value = 0L
            var shift = 0
            var done = false
            var used = 0
            while (index < packed.size && used < MAX_VARINT_BYTES) {
                val byte = packed[index].toInt() and 0xFF
                index++
                used++
                value = value or ((byte and VARINT_MASK).toLong() shl shift)
                shift += VARINT_SHIFT
                if (byte and VARINT_MORE == 0) {
                    done = true
                    break
                }
            }
            if (!done) break
            out += value
        }
        return out
    }

    private fun writeVarint(out: Buffer, value: Int) {
        var rest = value
        while (rest and VARINT_MASK.inv() != 0) {
            out.writeByte((rest and VARINT_MASK) or VARINT_MORE)
            rest = rest ushr VARINT_SHIFT
        }
        out.writeByte(rest)
    }
}
