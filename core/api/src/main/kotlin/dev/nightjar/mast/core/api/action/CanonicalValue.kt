package dev.nightjar.mast.core.api.action

/**
 * The canonical text form of setting values.
 *
 * Each mechanism uses one canonical form for every value it reads, plans, writes back and
 * journals, so that a plain text comparison is a correct value comparison. Radio-level values
 * (modem, NV and EFS bytes) use lower-case hexadecimal text of the raw bytes. That is the same form
 * as the read-back of [ApplyResult.Applied] and the values of the enforcement journal.
 *
 * @since apiLevel 1
 */
public object CanonicalValue {
    private val LOWER_HEX_BYTES: Regex = Regex("([0-9a-f]{2})*")
    private const val HEX_DIGITS: String = "0123456789abcdef"
    private const val NIBBLE_BITS: Int = 4
    private const val NIBBLE_MASK: Int = 0x0F

    /**
     * Returns [bytes] as lower-case hexadecimal text. An empty array gives an empty text.
     *
     * @since apiLevel 1
     */
    public fun ofBytes(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val unsigned = byte.toInt()
            out.append(HEX_DIGITS[(unsigned shr NIBBLE_BITS) and NIBBLE_MASK])
            out.append(HEX_DIGITS[unsigned and NIBBLE_MASK])
        }
        return out.toString()
    }

    /**
     * True when [value] is lower-case hexadecimal text of whole bytes. An empty text is valid.
     *
     * @since apiLevel 1
     */
    public fun isHexBytes(value: String): Boolean = LOWER_HEX_BYTES.matches(value)
}
