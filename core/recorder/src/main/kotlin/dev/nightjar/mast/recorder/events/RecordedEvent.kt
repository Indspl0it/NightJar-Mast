package dev.nightjar.mast.recorder.events

import com.squareup.wire.FieldEncoding
import com.squareup.wire.ProtoReader
import dev.nightjar.mast.recorder.runtime.RowPriority
import nightjar.contract.v1.NormalizedEvent
import okio.Buffer
import okio.ByteString

/**
 * One row of the events table, as the recorder makes it. The fields follow the table columns.
 * The app maps it to the store row (the store also turns [sim] into its SIM row ID).
 *
 * @property bootId the boot ID of the phone when the event happened, or [UNKNOWN_BOOT_ID].
 * @property source the source code from the event contract.
 * @property seq the sequence number of the producer.
 * @property tsElapsedNs the elapsed-realtime time of the event, on the clock of [bootId].
 * @property tsMs the wall-clock time of the event: the producer's time, or the time of recording
 *   when the producer gave none.
 * @property sim the SIM slot index, or -1 for a device-wide event.
 * @property confidence the confidence code from the event contract.
 * @property backend the backend name of the producer.
 * @property type the field number of the event body in the event message, or 0 when the event
 *   has no body.
 * @property schemaVersion the schema minor version of the producer.
 * @property payload the serialized body message, exactly as the producer encoded it. Empty when
 *   the event has no body.
 * @property rawRefs the bridge ring references as a packed varint list, or null when there are
 *   none.
 * @property cellKey the serving cell key of [sim] when the event was recorded, or null.
 */
data class RecordedEvent(
    val bootId: String,
    val source: Int,
    val seq: Long,
    val tsElapsedNs: Long,
    val tsMs: Long,
    val sim: Int,
    val confidence: Int,
    val backend: String,
    val type: Int,
    val schemaVersion: Int,
    val payload: ByteString,
    val rawRefs: ByteString?,
    val cellKey: String?,
) {
    /** The queue priority of the row: events are the last rows that an overflow drops. */
    val priority: RowPriority get() = RowPriority.EVENT

    companion object {
        /** The boot ID of an event recorded when the boot ID could not be read. */
        const val UNKNOWN_BOOT_ID: String = "unknown"
    }
}

/**
 * Where the event sink puts its rows. The app binds it to the store's batching writer with the
 * event priority, so events are the last rows that an overflow drops.
 */
fun interface RecordedEventWriter {
    /** Queues [event] without suspending. Returns false when the writer dropped it. */
    fun offer(event: RecordedEvent): Boolean
}

/** Turns a normalized event into an events-table row. */
object EventRowMapper {
    /** The first field number of the event body. Lower numbers are envelope fields. */
    private const val FIRST_BODY_FIELD = 10

    /** The field number of the raw references, after every body field. */
    private const val RAW_REFS_FIELD = 100

    /**
     * The row of [event]. The body bytes come from the encoded event, so a body type that this
     * app version does not know keeps its bytes and its field number.
     *
     * @param nowWallMs the time of recording, used when the event has no wall-clock time.
     */
    fun map(event: NormalizedEvent, bootId: String?, cellKey: String?, nowWallMs: Long): RecordedEvent {
        val (type, payload) = body(event)
        return RecordedEvent(
            bootId = bootId ?: RecordedEvent.UNKNOWN_BOOT_ID,
            source = event.source.value,
            seq = event.seq,
            tsElapsedNs = event.ts_elapsed_ns,
            tsMs = if (event.ts_wall_ms > 0) event.ts_wall_ms else nowWallMs.coerceAtLeast(0L),
            sim = event.sim,
            confidence = event.confidence.value,
            backend = event.backend,
            type = type,
            schemaVersion = event.schema_minor,
            payload = payload,
            rawRefs = packedVarints(event.raw_refs),
            cellKey = cellKey,
        )
    }

    /** The field number and bytes of the body, or 0 and empty bytes when there is no body. */
    internal fun body(event: NormalizedEvent): Pair<Int, ByteString> {
        val encoded = Buffer().write(NormalizedEvent.ADAPTER.encode(event))
        var type = 0
        var payload = ByteString.EMPTY
        val reader = ProtoReader(encoded)
        val token = reader.beginMessage()
        while (true) {
            val tag = reader.nextTag()
            if (tag == -1) break
            val isBody = tag in FIRST_BODY_FIELD until RAW_REFS_FIELD
            if (isBody && reader.peekFieldEncoding() == FieldEncoding.LENGTH_DELIMITED) {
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
    internal fun packedVarints(values: List<Long>): ByteString? {
        if (values.isEmpty()) return null
        val out = Buffer()
        for (value in values) {
            var rest = value
            while (rest and VARINT_MASK.inv() != 0L) {
                out.writeByte(((rest and VARINT_MASK) or VARINT_MORE).toInt())
                rest = rest ushr VARINT_SHIFT
            }
            out.writeByte(rest.toInt())
        }
        return out.readByteString()
    }

    private const val VARINT_MASK = 0x7FL
    private const val VARINT_MORE = 0x80L
    private const val VARINT_SHIFT = 7
}
