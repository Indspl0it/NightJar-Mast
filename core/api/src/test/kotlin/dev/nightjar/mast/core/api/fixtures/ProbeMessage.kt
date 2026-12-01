package dev.nightjar.mast.core.api.fixtures

import com.squareup.wire.FieldEncoding
import com.squareup.wire.Message
import com.squareup.wire.ProtoAdapter
import com.squareup.wire.ProtoReader
import com.squareup.wire.ProtoWriter
import com.squareup.wire.ReverseProtoWriter
import com.squareup.wire.Syntax
import com.squareup.wire.WireField
import okio.ByteString

/**
 * A test message with the shapes that the contract does not use yet: a double, a float, an
 * unsigned 64-bit map key and a message that holds itself. It has the same form as a class that
 * Wire generates, so ProtoJson reads it the same way.
 *
 * [equals] compares the floating point fields with [Double.equals] and [Float.equals], so NaN is
 * equal to NaN and -0.0 is not equal to 0.0. That lets a test compare a round trip in one step.
 */
internal class ProbeMessage(
    @field:WireField(
        tag = 1,
        adapter = "com.squareup.wire.ProtoAdapter#DOUBLE",
        label = WireField.Label.OMIT_IDENTITY,
        schemaIndex = 0,
    )
    val ratio: Double = 0.0,
    @field:WireField(
        tag = 2,
        adapter = "com.squareup.wire.ProtoAdapter#FLOAT",
        label = WireField.Label.OMIT_IDENTITY,
        schemaIndex = 1,
    )
    val level: Float = 0f,
    @field:WireField(
        tag = 3,
        adapter = "com.squareup.wire.ProtoAdapter#BYTES",
        label = WireField.Label.OMIT_IDENTITY,
        schemaIndex = 2,
    )
    val data: ByteString = ByteString.EMPTY,
    @field:WireField(
        tag = 4,
        adapter = "com.squareup.wire.ProtoAdapter#UINT64",
        label = WireField.Label.OMIT_IDENTITY,
        schemaIndex = 3,
    )
    val big: Long = 0L,
    @field:WireField(
        tag = 5,
        adapter = "com.squareup.wire.ProtoAdapter#INT64",
        label = WireField.Label.OMIT_IDENTITY,
        schemaIndex = 4,
    )
    val signed: Long = 0L,
    @field:WireField(
        tag = 6,
        adapter = "dev.nightjar.mast.core.api.fixtures.ProbeMessage#ADAPTER",
        schemaIndex = 5,
    )
    val child: ProbeMessage? = null,
    labels: Map<Long, String> = emptyMap(),
    unknownFields: ByteString = ByteString.EMPTY,
) : Message<ProbeMessage, Nothing>(ADAPTER, unknownFields) {
    @field:WireField(
        tag = 7,
        keyAdapter = "com.squareup.wire.ProtoAdapter#UINT64",
        adapter = "com.squareup.wire.ProtoAdapter#STRING",
        schemaIndex = 6,
    )
    val labels: Map<Long, String> = labels.toMap()

    @Deprecated(message = "Shouldn't be used in Kotlin", level = DeprecationLevel.HIDDEN)
    override fun newBuilder(): Nothing = throw AssertionError("The probe message has no builder.")

    override fun equals(other: Any?): Boolean {
        if (other === this) return true
        if (other !is ProbeMessage) return false
        return unknownFields == other.unknownFields &&
            ratio.equals(other.ratio) &&
            level.equals(other.level) &&
            data == other.data &&
            big == other.big &&
            signed == other.signed &&
            child == other.child &&
            labels == other.labels
    }

    override fun hashCode(): Int {
        var result = unknownFields.hashCode()
        result = result * 37 + ratio.hashCode()
        result = result * 37 + level.hashCode()
        result = result * 37 + data.hashCode()
        result = result * 37 + big.hashCode()
        result = result * 37 + signed.hashCode()
        result = result * 37 + (child?.hashCode() ?: 0)
        result = result * 37 + labels.hashCode()
        return result
    }

    override fun toString(): String =
        "ProbeMessage{ratio=$ratio, level=$level, data=${data.hex()}, big=$big, signed=$signed, " +
            "child=$child, labels=$labels}"

    companion object {
        @JvmField
        val ADAPTER: ProtoAdapter<ProbeMessage> = ProbeAdapter()
    }

    private class ProbeAdapter : ProtoAdapter<ProbeMessage>(
        FieldEncoding.LENGTH_DELIMITED,
        ProbeMessage::class,
        null,
        Syntax.PROTO_3,
        null,
        null,
    ) {
        private val labelsAdapter: ProtoAdapter<Map<Long, String>> by lazy {
            newMapAdapter(UINT64, STRING)
        }

        override fun encodedSize(value: ProbeMessage): Int {
            var size = value.unknownFields.size
            if (!value.ratio.equals(0.0)) size += DOUBLE.encodedSizeWithTag(1, value.ratio)
            if (!value.level.equals(0f)) size += FLOAT.encodedSizeWithTag(2, value.level)
            if (value.data.size > 0) size += BYTES.encodedSizeWithTag(3, value.data)
            if (value.big != 0L) size += UINT64.encodedSizeWithTag(4, value.big)
            if (value.signed != 0L) size += INT64.encodedSizeWithTag(5, value.signed)
            size += encodedSizeWithTag(6, value.child)
            size += labelsAdapter.encodedSizeWithTag(7, value.labels)
            return size
        }

        override fun encode(writer: ProtoWriter, value: ProbeMessage) {
            if (!value.ratio.equals(0.0)) DOUBLE.encodeWithTag(writer, 1, value.ratio)
            if (!value.level.equals(0f)) FLOAT.encodeWithTag(writer, 2, value.level)
            if (value.data.size > 0) BYTES.encodeWithTag(writer, 3, value.data)
            if (value.big != 0L) UINT64.encodeWithTag(writer, 4, value.big)
            if (value.signed != 0L) INT64.encodeWithTag(writer, 5, value.signed)
            encodeWithTag(writer, 6, value.child)
            labelsAdapter.encodeWithTag(writer, 7, value.labels)
            writer.writeBytes(value.unknownFields)
        }

        override fun encode(writer: ReverseProtoWriter, value: ProbeMessage) {
            writer.writeBytes(value.unknownFields)
            labelsAdapter.encodeWithTag(writer, 7, value.labels)
            encodeWithTag(writer, 6, value.child)
            if (value.signed != 0L) INT64.encodeWithTag(writer, 5, value.signed)
            if (value.big != 0L) UINT64.encodeWithTag(writer, 4, value.big)
            if (value.data.size > 0) BYTES.encodeWithTag(writer, 3, value.data)
            if (!value.level.equals(0f)) FLOAT.encodeWithTag(writer, 2, value.level)
            if (!value.ratio.equals(0.0)) DOUBLE.encodeWithTag(writer, 1, value.ratio)
        }

        override fun decode(reader: ProtoReader): ProbeMessage {
            var ratio = 0.0
            var level = 0f
            var data = ByteString.EMPTY
            var big = 0L
            var signed = 0L
            var child: ProbeMessage? = null
            val labels = mutableMapOf<Long, String>()
            val unknownFields = reader.forEachTag { tag ->
                when (tag) {
                    1 -> ratio = DOUBLE.decode(reader)
                    2 -> level = FLOAT.decode(reader)
                    3 -> data = BYTES.decode(reader)
                    4 -> big = UINT64.decode(reader)
                    5 -> signed = INT64.decode(reader)
                    6 -> child = decode(reader)
                    7 -> labels.putAll(labelsAdapter.decode(reader))
                    else -> reader.readUnknownField(tag)
                }
            }
            return ProbeMessage(ratio, level, data, big, signed, child, labels, unknownFields)
        }

        override fun redact(value: ProbeMessage): ProbeMessage = ProbeMessage(
            value.ratio,
            value.level,
            value.data,
            value.big,
            value.signed,
            value.child?.let { redact(it) },
            value.labels,
            ByteString.EMPTY,
        )
    }
}
