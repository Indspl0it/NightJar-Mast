package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * A request on the wire. The message is protobuf (proto3 wire format), with these fields:
 *
 * ```
 * message RootBinderRequest {
 *   uint64 id = 1;      // > 0, echoed in the response
 *   uint32 op = 2;      // 1 get allowed types, 2 set allowed types, 3 get setting, 4 set setting,
 *                       // 5 get radio power, 6 unused, 7 radio power on,
 *                       // 8 erase forwarding, 9 carrier privilege of a package,
 *                       // 10 get GNSS lock, 11 set GNSS lock
 *   uint32 slot = 3;    // SIM slot, when the call needs one
 *   uint32 reason = 4;  // allowed network types reason
 *   uint64 mask = 5;    // allowed network types mask; for op 11 the GNSS lock value (0 to 3)
 *   uint32 toggle = 6;  // RootToggle code
 *   bool enabled = 7;   // the new value of a setting
 *   uint64 duration_ms = 8;  // reserved: no call uses it, a request that sets it is invalid
 *   string package_name = 9; // an Android package name, only for op 9
 * }
 * ```
 *
 * A field that the call does not use must be absent.
 */
internal data class WireRequest(
    val id: Long,
    val op: Int,
    val slot: Int? = null,
    val reason: Int? = null,
    val mask: Long? = null,
    val toggle: Int? = null,
    val enabled: Boolean? = null,
    val durationMs: Long? = null,
    val packageName: String? = null,
    val payload: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean = this === other || (
        other is WireRequest && id == other.id && op == other.op && slot == other.slot && reason == other.reason &&
            mask == other.mask && toggle == other.toggle && enabled == other.enabled &&
            durationMs == other.durationMs && packageName == other.packageName &&
            payload.contentEquals(other.payload)
        )

    override fun hashCode(): Int = listOf(id, op, slot, reason, mask, toggle, enabled, durationMs, packageName)
        .hashCode() * HASH_PRIME + (payload?.contentHashCode() ?: 0)

    private companion object {
        const val HASH_PRIME: Int = 31
    }
}

/**
 * A response on the wire:
 *
 * ```
 * message RootBinderResponse {
 *   uint64 id = 1;          // the id of the request
 *   uint32 status = 2;      // RootBinderWire.STATUS_*
 *   uint64 long_value = 3;  // a returned number
 *   bool bool_value = 4;    // a returned true or false; for op 10 false when the key is absent
 *   string detail = 5;      // the class name of an exception, letters, digits, '_', '.' and '$'
 * }
 * ```
 */
internal data class WireResponse(
    val id: Long,
    val status: Int,
    val longValue: Long? = null,
    val boolValue: Boolean? = null,
    val detail: String? = null,
    val payload: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean = this === other || (
        other is WireResponse && id == other.id && status == other.status && longValue == other.longValue &&
            boolValue == other.boolValue && detail == other.detail && payload.contentEquals(other.payload)
        )

    override fun hashCode(): Int = listOf(id, status, longValue, boolValue, detail).hashCode() * HASH_PRIME +
        (payload?.contentHashCode() ?: 0)

    private companion object {
        const val HASH_PRIME: Int = 31
    }
}

/**
 * The protobuf codec and the framing of the helper protocol. Each message travels as one frame:
 * its length as a varint, then the message bytes. Both sides read strictly: an unknown field, a
 * wrong wire type, a repeated field, a negative number or a frame longer than [MAX_FRAME] makes
 * the message invalid. The helper then stops, and the app starts a new helper for the next call.
 */
internal object RootBinderWire {
    const val OP_GET_ALLOWED: Int = 1
    const val OP_SET_ALLOWED: Int = 2
    const val OP_GET_TOGGLE: Int = 3
    const val OP_SET_TOGGLE: Int = 4
    const val OP_GET_RADIO: Int = 5
    const val OP_RADIO_ON: Int = 7
    const val OP_ERASE_FORWARDING: Int = 8
    const val OP_CARRIER_PRIVILEGE: Int = 9
    const val OP_GET_GPS_LOCK: Int = 10
    const val OP_SET_GPS_LOCK: Int = 11
    const val OP_GET_SELECTION: Int = 12
    const val OP_SET_SELECTION: Int = 13
    const val OP_GET_EMERGENCY_CALL: Int = 14
    const val OP_GET_ICCID: Int = 15

    /** The longest package name in characters. */
    const val MAX_PACKAGE: Int = 128

    /** A valid Android package name: two or more parts of letters, digits and '_'. */
    val PACKAGE: Regex = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    private const val FIELD_PACKAGE: Int = 9
    private const val FIELD_REQUEST_PAYLOAD: Int = 10
    private const val FIELD_DETAIL: Int = 5
    private const val FIELD_RESPONSE_PAYLOAD: Int = 6

    const val STATUS_OK: Int = 1
    const val STATUS_API_THROWS: Int = 2
    const val STATUS_API_MISSING: Int = 3
    const val STATUS_NO_SUBSCRIPTION: Int = 4
    const val STATUS_NOT_ROOT: Int = 5
    const val STATUS_INVALID: Int = 6

    /**
     * The detail of [STATUS_API_THROWS] when the system service is not registered now: its
     * process is starting again, for example after the phone process restarted. Nothing ran.
     */
    const val DETAIL_SERVICE_NOT_READY: String = "ServiceNotReady"

    /**
     * The detail of [STATUS_API_THROWS] when the phone gives an allowed network types mask that is
     * not the one in the subscription database: it has not loaded the SIM's saved value yet.
     */
    const val DETAIL_NOT_LOADED: String = "AllowedTypesNotLoaded"

    /** The exception class of a binder call to a process that died during or before the call. */
    const val DEAD_OBJECT: String = "android.os.DeadObjectException"

    /** The longest message in bytes. A real message is far shorter. */
    const val MAX_FRAME: Int = 256

    /** The longest detail text in characters. */
    const val MAX_DETAIL: Int = 64

    private val DETAIL: Regex = Regex("[A-Za-z0-9_.$]{1,64}")

    private const val WIRE_VARINT: Int = 0
    private const val WIRE_LENGTH: Int = 2
    private const val TAG_SHIFT: Int = 3
    private const val WIRE_MASK: Int = 0x07
    private const val SEVEN_BITS: Int = 0x7F
    private const val MORE: Int = 0x80
    private const val VARINT_SHIFT: Int = 7
    private const val MAX_VARINT_BYTES: Int = 10
    private const val MAX_FIELD: Int = 10

    // ---------------------------------------------------------------------------------------------
    // Messages

    fun encodeRequest(request: WireRequest): ByteArray {
        val out = ByteArrayOutputStream()
        out.varintField(1, request.id)
        out.varintField(2, request.op.toLong())
        request.slot?.let { out.varintField(3, it.toLong()) }
        request.reason?.let { out.varintField(4, it.toLong()) }
        request.mask?.let { out.varintField(5, it) }
        request.toggle?.let { out.varintField(6, it.toLong()) }
        request.enabled?.let { out.varintField(7, if (it) 1L else 0L) }
        request.durationMs?.let { out.varintField(8, it) }
        request.packageName?.let { name ->
            require(name.length <= MAX_PACKAGE && PACKAGE.matches(name)) { "Not a valid package name." }
            val bytes = name.toByteArray(Charsets.US_ASCII)
            out.varint(((FIELD_PACKAGE shl TAG_SHIFT) or WIRE_LENGTH).toLong())
            out.varint(bytes.size.toLong())
            out.write(bytes)
        }
        request.payload?.let { out.lengthField(FIELD_REQUEST_PAYLOAD, it, SelectionSpec.MAX_PAYLOAD) }
        return out.toByteArray()
    }

    fun decodeRequest(bytes: ByteArray): WireRequest? {
        val fields = readFields(
            bytes,
            lengthLimits = mapOf(FIELD_PACKAGE to MAX_PACKAGE, FIELD_REQUEST_PAYLOAD to SelectionSpec.MAX_PAYLOAD),
        ) ?: return null
        val id = fields.varints[1]?.takeIf { it > 0L } ?: return null
        val op = fields.varints[2]?.let(::smallInt) ?: return null
        val packageName = fields.lengths[FIELD_PACKAGE]?.let { raw ->
            if (raw.any { it < 0 }) return null
            val text = String(raw, Charsets.US_ASCII)
            if (text.length > MAX_PACKAGE || !PACKAGE.matches(text)) return null
            text
        }
        return WireRequest(
            id = id,
            op = op,
            slot = fields.varints[3]?.let { smallInt(it) ?: return null },
            reason = fields.varints[4]?.let { smallInt(it) ?: return null },
            mask = fields.varints[5],
            toggle = fields.varints[6]?.let { smallInt(it) ?: return null },
            enabled = fields.varints[7]?.let { boolOf(it) ?: return null },
            durationMs = fields.varints[8],
            packageName = packageName,
            payload = fields.lengths[FIELD_REQUEST_PAYLOAD],
        )
    }

    fun encodeResponse(response: WireResponse): ByteArray {
        val out = ByteArrayOutputStream()
        out.varintField(1, response.id)
        out.varintField(2, response.status.toLong())
        response.longValue?.let { out.varintField(3, it) }
        response.boolValue?.let { out.varintField(4, if (it) 1L else 0L) }
        response.detail?.let { detail ->
            val bytes = detail.toByteArray(Charsets.US_ASCII)
            out.varint(((5 shl TAG_SHIFT) or WIRE_LENGTH).toLong())
            out.varint(bytes.size.toLong())
            out.write(bytes)
        }
        response.payload?.let { out.lengthField(FIELD_RESPONSE_PAYLOAD, it, SelectionSpec.MAX_PAYLOAD) }
        return out.toByteArray()
    }

    fun decodeResponse(bytes: ByteArray): WireResponse? {
        val fields = readFields(
            bytes,
            lengthLimits = mapOf(FIELD_DETAIL to MAX_DETAIL, FIELD_RESPONSE_PAYLOAD to SelectionSpec.MAX_PAYLOAD),
        ) ?: return null
        val id = fields.varints[1]?.takeIf { it > 0L } ?: return null
        val status = fields.varints[2]?.let(::smallInt) ?: return null
        val detail = fields.lengths[5]?.let { raw ->
            val text = String(raw, Charsets.US_ASCII)
            if (!DETAIL.matches(text)) return null
            text
        }
        return WireResponse(
            id = id,
            status = status,
            longValue = fields.varints[3],
            boolValue = fields.varints[4]?.let { boolOf(it) ?: return null },
            detail = detail,
            payload = fields.lengths[FIELD_RESPONSE_PAYLOAD],
        )
    }

    /** Returns [text] cut to a valid detail: only the allowed characters, at most [MAX_DETAIL]. */
    fun detailOf(text: String?): String? {
        val kept = text.orEmpty().filter { (it.isLetterOrDigit() && it.code < MORE) || it in "_.$" }
        return kept.take(MAX_DETAIL).ifEmpty { null }
    }

    // ---------------------------------------------------------------------------------------------
    // Frames

    /** Writes [message] as one frame and flushes. */
    fun writeFrame(output: OutputStream, message: ByteArray) {
        require(message.size in 1..MAX_FRAME) { "A message must be 1 to $MAX_FRAME bytes." }
        val out = ByteArrayOutputStream(message.size + 2)
        out.varint(message.size.toLong())
        out.write(message)
        output.write(out.toByteArray())
        output.flush()
    }

    /**
     * Reads one frame. Returns null at a clean end of the stream (no byte of a new frame).
     *
     * @throws IOException for a broken or too long frame, or an end of stream inside a frame.
     */
    fun readFrame(input: InputStream): ByteArray? {
        var length = 0L
        var shift = 0
        var count = 0
        while (true) {
            val byte = input.read()
            if (byte < 0) {
                if (count == 0) return null
                throw EOFException("The stream ended inside a frame length.")
            }
            count++
            length = length or ((byte and SEVEN_BITS).toLong() shl shift)
            if (byte and MORE == 0) break
            shift += VARINT_SHIFT
            if (count >= 2) throw IOException("The frame length is too long.")
        }
        if (length < 1L || length > MAX_FRAME) throw IOException("The frame length is not valid: $length")
        val message = ByteArray(length.toInt())
        var read = 0
        while (read < message.size) {
            val n = input.read(message, read, message.size - read)
            if (n < 0) throw EOFException("The stream ended inside a frame.")
            read += n
        }
        return message
    }

    // ---------------------------------------------------------------------------------------------
    // Low level

    private class Fields(val varints: Map<Int, Long>, val lengths: Map<Int, ByteArray>)

    /**
     * Reads every field once. [lengthLimits] maps each length-delimited field to its longest length.
     * Every other field is a varint.
     */
    private fun readFields(bytes: ByteArray, lengthLimits: Map<Int, Int>): Fields? {
        val varints = HashMap<Int, Long>()
        val lengths = HashMap<Int, ByteArray>()
        val reader = Reader(bytes)
        while (!reader.atEnd()) {
            val tag = reader.varint() ?: return null
            val field = (tag ushr TAG_SHIFT).toInt()
            val wire = (tag and WIRE_MASK.toLong()).toInt()
            if (tag > Int.MAX_VALUE || field !in 1..MAX_FIELD || field in varints || field in lengths) return null
            when {
                wire == WIRE_VARINT && field !in lengthLimits -> varints[field] = reader.varint() ?: return null
                wire == WIRE_LENGTH && field in lengthLimits -> {
                    val size = reader.varint() ?: return null
                    if (size > (lengthLimits[field] ?: 0)) return null
                    lengths[field] = reader.bytes(size.toInt()) ?: return null
                }
                else -> return null
            }
        }
        return Fields(varints, lengths)
    }

    private class Reader(private val bytes: ByteArray) {
        private var position = 0

        fun atEnd(): Boolean = position >= bytes.size

        /** A varint of at most 63 bits, or null when it is broken or negative. */
        fun varint(): Long? {
            var value = 0L
            var shift = 0
            repeat(MAX_VARINT_BYTES) {
                val byte = bytes.getOrNull(position)?.toInt()?.and(0xFF) ?: return null
                position++
                value = value or ((byte and SEVEN_BITS).toLong() shl shift)
                if (byte and MORE == 0) return value.takeIf { it >= 0L && (shift < 63 || byte <= 0) }
                shift += VARINT_SHIFT
            }
            return null
        }

        fun bytes(size: Int): ByteArray? {
            if (size < 0 || size > bytes.size - position) return null
            val out = bytes.copyOfRange(position, position + size)
            position += size
            return out
        }
    }

    private fun ByteArrayOutputStream.lengthField(field: Int, bytes: ByteArray, max: Int) {
        require(bytes.size <= max) { "The field is too long." }
        varint(((field shl TAG_SHIFT) or WIRE_LENGTH).toLong())
        varint(bytes.size.toLong())
        write(bytes)
    }

    private fun ByteArrayOutputStream.varintField(field: Int, value: Long) {
        varint(((field shl TAG_SHIFT) or WIRE_VARINT).toLong())
        varint(value)
    }

    private fun ByteArrayOutputStream.varint(value: Long) {
        require(value >= 0L) { "Negative numbers are not part of the protocol." }
        var rest = value
        while (rest >= MORE) {
            write(((rest and SEVEN_BITS.toLong()) or MORE.toLong()).toInt())
            rest = rest ushr VARINT_SHIFT
        }
        write(rest.toInt())
    }

    private fun smallInt(value: Long): Int? = value.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()

    private fun boolOf(value: Long): Boolean? = when (value) {
        0L -> false
        1L -> true
        else -> null
    }
}
