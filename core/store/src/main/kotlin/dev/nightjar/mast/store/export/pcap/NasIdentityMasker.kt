package dev.nightjar.mast.store.export.pcap

/**
 * Masks the IMSI, IMEI and IMEISV of plain LTE NAS messages, and the same identities wherever
 * they occur again in other messages of the export.
 *
 * The identity IEs that it reads (3GPP TS 24.301, mobile identity coding of TS 24.008):
 * - Attach request (0x41, sent by the phone): the EPS mobile identity after the attach type byte.
 * - Detach request (0x45, sent by the phone): the EPS mobile identity after the detach type byte.
 * - Identity response (0x56): the mobile identity.
 * - Security mode complete (0x5E): the optional IMEISV (IEI 0x23).
 * A security-protected message (security header types 1 to 4) is read through its 6-byte header.
 * A temporary identity (GUTI, TMSI) is not masked: it is not a permanent identifier.
 *
 * Masking sets every digit to 0 and keeps the type, the odd or even flag and the filler nibble, so
 * the message still decodes in Wireshark.
 *
 * An RRC message can carry the same NAS message inside it (for example the attach request in the
 * RRC connection setup complete). Its octet string is not byte-aligned there, so [maskKnown] looks
 * for each learned identity at every bit offset and masks it. Call [learn] on every NAS message of
 * the export first. At most [maxIdentities] identities are kept; [overflowed] is then true, and the
 * caller must treat RRC messages as not masked.
 */
internal class NasIdentityMasker(private val maxIdentities: Int = DEFAULT_MAX_IDENTITIES) {
    private class Identity(val value: ByteArray, val masked: ByteArray)

    private val identities = LinkedHashMap<String, Identity>()

    /** True when an identity was not kept because [maxIdentities] were already known. */
    var overflowed: Boolean = false
        private set

    /** The number of distinct identities learned. */
    val size: Int
        get() = identities.size

    init {
        require(maxIdentities >= 1) { "At least one identity: $maxIdentities" }
    }

    /** Learns the identities of the plain NAS message [pdu] without changing it. */
    fun learn(pdu: ByteArray, uplink: Boolean) {
        for (range in identityRanges(pdu, uplink)) {
            val value = pdu.copyOfRange(range.first, range.last + 1)
            if (value.size < MIN_SEARCH_BYTES) continue
            val key = value.joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }
            if (key in identities) continue
            if (identities.size >= maxIdentities) {
                overflowed = true
                continue
            }
            identities[key] = Identity(value, masked(value))
        }
    }

    /** Masks the identity IEs of the plain NAS message [pdu] in place. Returns how many it masked. */
    fun maskNas(pdu: ByteArray, uplink: Boolean): Int {
        val ranges = identityRanges(pdu, uplink)
        for (range in ranges) {
            val m = masked(pdu.copyOfRange(range.first, range.last + 1))
            m.copyInto(pdu, range.first)
        }
        return ranges.size
    }

    /** Masks every learned identity in [pdu] at any bit offset, in place. Returns how many it masked. */
    fun maskKnown(pdu: ByteArray): Int {
        var count = 0
        for (identity in identities.values) count += maskAtBits(pdu, identity.value, identity.masked)
        return count
    }

    private fun maskAtBits(pdu: ByteArray, pattern: ByteArray, replacement: ByteArray): Int {
        val totalBits = pdu.size.toLong() * BITS_PER_BYTE
        val patternBits = pattern.size * BITS_PER_BYTE
        var count = 0
        var offset = 0
        while (offset + patternBits <= totalBits) {
            if (matchesAt(pdu, offset, pattern)) {
                writeAt(pdu, offset, replacement)
                count++
                offset += patternBits
            } else {
                offset++
            }
        }
        return count
    }

    companion object {
        const val DEFAULT_MAX_IDENTITIES: Int = 32

        /** Identities shorter than this are not searched in other messages: too many false matches. */
        const val MIN_SEARCH_BYTES: Int = 3

        private const val PD_EMM = 0x07
        private const val SHT_PLAIN = 0
        private const val SHT_PROTECTED_FIRST = 1
        private const val SHT_PROTECTED_LAST = 4
        private const val PROTECTED_HEADER_BYTES = 6
        private const val ATTACH_REQUEST = 0x41
        private const val DETACH_REQUEST = 0x45
        private const val IDENTITY_RESPONSE = 0x56
        private const val SECURITY_MODE_COMPLETE = 0x5E
        private const val IEI_IMEISV = 0x23
        private const val TYPE_IMSI = 1
        private const val TYPE_IMEISV = 3
        private const val TYPE_MASK = 0x07
        private const val ODD_FLAG = 0x08
        private const val MAX_IDENTITY_BYTES = 9
        private const val MAX_DIGIT = 9
        private const val FILLER = 0x0F
        private const val NIBBLE = 0x0F
        private const val NIBBLE_BITS = 4
        private const val BYTE_MASK = 0xFF
        private const val BITS_PER_BYTE = 8

        /** The byte ranges of the permanent identity values in the plain NAS message [msg]. */
        internal fun identityRanges(msg: ByteArray, uplink: Boolean): List<IntRange> = ranges(msg, 0, uplink, nested = false)

        private fun ranges(msg: ByteArray, base: Int, uplink: Boolean, nested: Boolean): List<IntRange> {
            if (base < 0 || msg.size - base < 2) return emptyList()
            val first = msg[base].toInt() and BYTE_MASK
            if (first and NIBBLE != PD_EMM) return emptyList()
            val header = first ushr NIBBLE_BITS
            if (header in SHT_PROTECTED_FIRST..SHT_PROTECTED_LAST) {
                return if (nested) emptyList() else ranges(msg, base + PROTECTED_HEADER_BYTES, uplink, nested = true)
            }
            if (header != SHT_PLAIN) return emptyList()
            val range = when (msg[base + 1].toInt() and BYTE_MASK) {
                ATTACH_REQUEST, DETACH_REQUEST -> if (uplink) lv(msg, base + 3) else null
                IDENTITY_RESPONSE -> lv(msg, base + 2)
                SECURITY_MODE_COMPLETE ->
                    if (base + 2 < msg.size && msg[base + 2].toInt() and BYTE_MASK == IEI_IMEISV) lv(msg, base + 3) else null
                else -> null
            }
            return listOfNotNull(range)
        }

        /** The value range of the length-value mobile identity at [at], or null when it is not a valid permanent identity. */
        private fun lv(msg: ByteArray, at: Int): IntRange? {
            if (at < 0 || at >= msg.size) return null
            val length = msg[at].toInt() and BYTE_MASK
            val start = at + 1
            if (length < 2 || length > MAX_IDENTITY_BYTES || start + length > msg.size) return null
            val first = msg[start].toInt() and BYTE_MASK
            if ((first and TYPE_MASK) !in TYPE_IMSI..TYPE_IMEISV) return null
            if (!digitsValid(msg, start, length, odd = first and ODD_FLAG != 0)) return null
            return start until start + length
        }

        private fun digitsValid(msg: ByteArray, start: Int, length: Int, odd: Boolean): Boolean {
            if ((msg[start].toInt() and BYTE_MASK) ushr NIBBLE_BITS > MAX_DIGIT) return false
            for (i in 1 until length) {
                val b = msg[start + i].toInt() and BYTE_MASK
                val low = b and NIBBLE
                val high = b ushr NIBBLE_BITS
                if (low > MAX_DIGIT) return false
                val last = i == length - 1
                if (last && !odd) {
                    if (high != FILLER) return false
                } else if (high > MAX_DIGIT) {
                    return false
                }
            }
            return true
        }

        /** [value] with every digit set to 0. The type, the odd or even flag and the filler stay. */
        internal fun masked(value: ByteArray): ByteArray {
            val out = value.copyOf()
            if (out.isEmpty()) return out
            out[0] = (out[0].toInt() and NIBBLE).toByte()
            for (i in 1 until out.size) {
                val high = (out[i].toInt() and BYTE_MASK) ushr NIBBLE_BITS
                val keepFiller = i == out.size - 1 && high == FILLER
                out[i] = (if (keepFiller) FILLER shl NIBBLE_BITS else 0).toByte()
            }
            return out
        }

        private fun byteAtBit(bytes: ByteArray, bit: Int): Int {
            val index = bit ushr 3
            val shift = bit and 7
            val hi = bytes[index].toInt() and BYTE_MASK
            if (shift == 0) return hi
            val lo = bytes[index + 1].toInt() and BYTE_MASK
            return ((hi shl shift) or (lo ushr (BITS_PER_BYTE - shift))) and BYTE_MASK
        }

        private fun matchesAt(bytes: ByteArray, bit: Int, pattern: ByteArray): Boolean {
            for (k in pattern.indices) {
                if (byteAtBit(bytes, bit + k * BITS_PER_BYTE) != (pattern[k].toInt() and BYTE_MASK)) return false
            }
            return true
        }

        private fun writeAt(bytes: ByteArray, bit: Int, value: ByteArray) {
            for (k in 0 until value.size * BITS_PER_BYTE) {
                val v = ((value[k ushr 3].toInt() and BYTE_MASK) ushr (7 - (k and 7))) and 1
                val target = bit + k
                val index = target ushr 3
                val mask = 1 shl (7 - (target and 7))
                val old = bytes[index].toInt() and BYTE_MASK
                bytes[index] = (if (v == 1) old or mask else old and mask.inv()).toByte()
            }
        }
    }
}
