package dev.nightjar.mast.store.repo

import com.squareup.wire.FieldEncoding
import com.squareup.wire.ProtoReader
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.EventRow
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.File
import java.io.IOException

/**
 * Turns a normalized event into an `events` row and back, in the same form as the recorder: the
 * envelope goes into the row columns, the body bytes go into `payload` under their field number in
 * `type`, and the raw references go into `raw_refs` as packed unsigned varints.
 *
 * A body type that this app version does not know keeps its bytes and its field number, and comes
 * back in the unknown fields of the event. Decoding never throws.
 */
internal object EventRowCodec {
    /** The body field numbers. Lower numbers are envelope fields, 100 is the raw references. */
    val BODY_FIELDS: IntRange = 10..99

    /** The most raw references read from one row. */
    const val MAX_RAW_REFS: Int = 1_024

    private const val WIRE_LENGTH_DELIMITED = 2
    private const val VARINT_MASK = 0x7F
    private const val VARINT_MORE = 0x80
    private const val VARINT_SHIFT = 7
    private const val MAX_VARINT_BYTES = 10

    /**
     * The row of [event]. [simId] is the `sims` row of the event SIM, or null. [nowWallMs] is used
     * when the event has no wall-clock time.
     */
    fun toRow(event: NormalizedEvent, bootId: String, simId: Long?, nowWallMs: Long): EventRow {
        val (type, payload) = body(event)
        return EventRow(
            bootId = bootId,
            source = event.source.value,
            seq = event.seq,
            tsElapsedNs = event.ts_elapsed_ns,
            tsMs = if (event.ts_wall_ms > 0) event.ts_wall_ms else nowWallMs.coerceAtLeast(0L),
            simId = simId,
            confidence = event.confidence.value,
            backend = event.backend,
            type = type,
            schemaVersion = event.schema_minor,
            payload = Blob.of(payload.toByteArray()),
            rawRefs = packedVarints(event.raw_refs)?.let { Blob.of(it.toByteArray()) },
            qdbRef = null,
            cellKey = null,
        )
    }

    /**
     * The event of [row], with [sim] as its SIM slot index, or null when the row is broken: a body
     * type outside the body fields, or body bytes that do not decode.
     */
    fun decode(row: EventRow, sim: Int): NormalizedEvent? {
        if (row.type != 0 && row.type !in BODY_FIELDS) return null
        val envelope = NormalizedEvent(
            seq = row.seq,
            ts_elapsed_ns = row.tsElapsedNs,
            sim = sim,
            source = Source.fromValue(row.source) ?: Source.SOURCE_UNSPECIFIED,
            confidence = Confidence.fromValue(row.confidence) ?: Confidence.CONFIDENCE_UNSPECIFIED,
            backend = row.backend,
            ts_wall_ms = row.tsMs,
            schema_minor = row.schemaVersion,
            raw_refs = unpackVarints(row.rawRefs?.toByteArray()?.toByteString()),
        )
        if (row.type == 0) return envelope
        val payload = row.payload.toByteArray()
        val bytes = Buffer()
            .write(NormalizedEvent.ADAPTER.encode(envelope))
            .also { writeVarint(it, (row.type shl 3) or WIRE_LENGTH_DELIMITED) }
            .also { writeVarint(it, payload.size) }
            .write(payload)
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

    /** The field number and bytes of the body, or 0 and empty bytes when there is no body. */
    private fun body(event: NormalizedEvent): Pair<Int, ByteString> {
        val encoded = Buffer().write(NormalizedEvent.ADAPTER.encode(event))
        var type = 0
        var payload = ByteString.EMPTY
        val reader = ProtoReader(encoded)
        val token = reader.beginMessage()
        while (true) {
            val tag = reader.nextTag()
            if (tag == -1) break
            if (tag in BODY_FIELDS && reader.peekFieldEncoding() == FieldEncoding.LENGTH_DELIMITED) {
                type = tag
                payload = reader.readBytes()
            } else {
                reader.skip()
            }
        }
        reader.endMessageAndGetUnknownFields(token)
        return type to payload
    }

    /** [values] as a packed list of unsigned varints, or null when the list is empty. */
    fun packedVarints(values: List<Long>): ByteString? {
        if (values.isEmpty()) return null
        val out = Buffer()
        for (value in values) {
            var rest = value
            while (rest and VARINT_MASK.toLong().inv() != 0L) {
                out.writeByte(((rest and VARINT_MASK.toLong()) or VARINT_MORE.toLong()).toInt())
                rest = rest ushr VARINT_SHIFT
            }
            out.writeByte(rest.toInt())
        }
        return out.readByteString()
    }

    /**
     * The values of a packed list of unsigned varints. A broken list gives the values before the
     * break. At most [MAX_RAW_REFS] values are read.
     */
    fun unpackVarints(packed: ByteString?): List<Long> {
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

/**
 * The boot ID of the phone from the kernel file, the same value that the recorder writes into the
 * `boot_id` column, so an event written twice hits the unique key and is stored once.
 */
internal object KernelBootId {
    const val PATH: String = "/proc/sys/kernel/random/boot_id"

    /** The value for a boot ID that cannot be read. The recorder writes the same value. */
    const val UNKNOWN: String = "unknown"

    private const val MAX_BYTES = 64
    private val PATTERN = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    /** The boot ID in [file], or [UNKNOWN] when the file cannot be read or holds no boot ID. */
    fun read(file: File = File(PATH)): String {
        val bytes = try {
            file.inputStream().use { it.readNBytes(MAX_BYTES + 1) }
        } catch (_: IOException) {
            return UNKNOWN
        } catch (_: SecurityException) {
            return UNKNOWN
        }
        if (bytes.size > MAX_BYTES) return UNKNOWN
        return String(bytes, Charsets.US_ASCII).trim().lowercase().takeIf { PATTERN.matches(it) } ?: UNKNOWN
    }
}
