package dev.nightjar.mast.enforcement.mechanisms.nv

import dev.nightjar.mast.core.api.action.CanonicalValue

/**
 * The value encoding that a device profile names for one modem setting file (the `encoding` of an
 * allow-list entry). A value is always handled as canonical text: lower-case hexadecimal bytes in
 * file order. A number is little-endian, as the modem stores it.
 *
 * An encoding name that is not in this list is not known, and [of] returns null. A file with an
 * unknown encoding is never written: unknown never reads as allowed.
 *
 * @property token the name in the device profile.
 * @property sizeBytes the exact value size, or null when the size can be 1 to the entry's
 *   `max_bytes`.
 */
enum class NvEncoding(val token: String, val sizeBytes: Int?) {
    /** One byte: `00` off, `01` on. No other value. */
    U8_BOOL("u8_bool", 1),

    /** One unsigned byte. */
    U8("u8", 1),

    /** An unsigned 16-bit number, little-endian. */
    U16_LE("u16_le", 2),

    /** An unsigned 32-bit number, little-endian. */
    U32_LE("u32_le", 4),

    /** A 64-bit number, little-endian. */
    U64_LE("u64_le", 8),

    /** Raw bytes, 1 to the entry's `max_bytes`. */
    BYTES("bytes", null),
    ;

    /**
     * True when [value] is a valid value of this encoding that fits [maxBytes]: canonical
     * hexadecimal text, not empty, of the exact size when the encoding has one, and `00` or `01`
     * for [U8_BOOL].
     */
    fun accepts(value: String, maxBytes: Int): Boolean {
        val bytes = NvHex.bytesOf(value) ?: return false
        if (bytes.isEmpty() || bytes.size > maxBytes) return false
        val size = sizeBytes
        if (size != null && bytes.size != size) return false
        return this != U8_BOOL || value == FALSE || value == TRUE
    }

    /**
     * The canonical value of the unsigned number [number], or null when this encoding is not a
     * number encoding, or the number is negative or does not fit. [U64_LE] takes any value that is
     * not negative.
     */
    fun encodeNumber(number: Long): String? {
        val size = sizeBytes ?: return null
        if (this == U8_BOOL || number < 0L) return null
        if (size < Long.SIZE_BYTES && number ushr (size * Byte.SIZE_BITS) != 0L) return null
        val bytes = ByteArray(size) { index -> (number ushr (index * Byte.SIZE_BITS)).toByte() }
        return CanonicalValue.ofBytes(bytes)
    }

    /**
     * The unsigned number of the canonical [value], or null when this encoding is not a number
     * encoding or the value does not have its size. A [U64_LE] value above [Long.MAX_VALUE] gives
     * null.
     */
    fun decodeNumber(value: String): Long? {
        val size = sizeBytes ?: return null
        if (this == U8_BOOL) return null
        val bytes = NvHex.bytesOf(value) ?: return null
        if (bytes.size != size) return null
        var number = 0L
        for (index in bytes.indices.reversed()) {
            number = (number shl Byte.SIZE_BITS) or (bytes[index].toLong() and BYTE_MASK)
        }
        return number.takeIf { it >= 0L }
    }

    companion object {
        /** The [U8_BOOL] value for off. */
        const val FALSE: String = "00"

        /** The [U8_BOOL] value for on. */
        const val TRUE: String = "01"

        private const val BYTE_MASK = 0xFFL

        /** The encoding with the profile name [token], or null when the name is not known. */
        fun of(token: String): NvEncoding? = entries.firstOrNull { it.token == token }

        /** The [U8_BOOL] value of [on]. */
        fun encodeBool(on: Boolean): String = if (on) TRUE else FALSE
    }
}

/** Converts canonical hexadecimal text to bytes. */
internal object NvHex {
    private const val RADIX = 16

    /** The bytes of the canonical text [value], or null when it is not lower-case hexadecimal bytes. */
    fun bytesOf(value: String): ByteArray? {
        if (!CanonicalValue.isHexBytes(value)) return null
        return ByteArray(value.length / 2) { index -> value.substring(index * 2, index * 2 + 2).toInt(RADIX).toByte() }
    }
}
