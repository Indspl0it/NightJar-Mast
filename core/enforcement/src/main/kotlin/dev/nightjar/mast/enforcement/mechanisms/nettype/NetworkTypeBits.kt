package dev.nightjar.mast.enforcement.mechanisms.nettype

/**
 * The bits of the Android allowed network types mask, and the text forms of a mask.
 *
 * Bit n stands for the Android network type n + 1 (`TelephonyManager.NETWORK_TYPE_BITMASK_*`).
 * The shell command `cmd phone set-allowed-network-types-for-users` takes the mask as binary
 * text with the highest bit first. For example `11011111101111111111` allows every type except
 * IWLAN and iDEN.
 *
 * The journal stores every value as lower-case hexadecimal bytes. A contribution of the controller
 * is the set of bits that one feature blocks, written as 8 bytes, highest byte first: 16 hex digits.
 */
object NetworkTypeBits {
    const val GPRS: Long = 1L shl 0
    const val EDGE: Long = 1L shl 1
    const val UMTS: Long = 1L shl 2
    const val CDMA: Long = 1L shl 3
    const val EVDO_0: Long = 1L shl 4
    const val EVDO_A: Long = 1L shl 5
    const val ONE_X_RTT: Long = 1L shl 6
    const val HSDPA: Long = 1L shl 7
    const val HSUPA: Long = 1L shl 8
    const val HSPA: Long = 1L shl 9
    const val IDEN: Long = 1L shl 10
    const val EVDO_B: Long = 1L shl 11
    const val LTE: Long = 1L shl 12
    const val EHRPD: Long = 1L shl 13
    const val HSPAP: Long = 1L shl 14
    const val GSM: Long = 1L shl 15
    const val TD_SCDMA: Long = 1L shl 16
    const val IWLAN: Long = 1L shl 17
    const val LTE_CA: Long = 1L shl 18
    const val NR: Long = 1L shl 19

    /** Every bit that Android defines today (bits 0 to 19). */
    const val ALL_KNOWN: Long = (1L shl 20) - 1L

    /** The 2G network types: GPRS, EDGE, CDMA, 1xRTT, iDEN and GSM. */
    const val TWO_G: Long = GPRS or EDGE or CDMA or ONE_X_RTT or IDEN or GSM

    /** The 3G network types: UMTS, EVDO 0, A and B, HSDPA, HSUPA, HSPA, eHRPD, HSPA+ and TD-SCDMA. */
    const val THREE_G: Long =
        UMTS or EVDO_0 or EVDO_A or HSDPA or HSUPA or HSPA or EVDO_B or EHRPD or HSPAP or TD_SCDMA

    /**
     * The types that give service on a current network. A composite mask must keep at least one of
     * them when the baseline has one.
     */
    const val SERVICE_KEEPERS: Long = LTE or NR

    /**
     * The mask of the reference phone before any change, as `cmd phone` prints it:
     * `11011111101111111111`. It is a reference value for tests and documentation. The controller
     * never writes it from this constant: it uses the mask that it observed on the phone.
     */
    const val REFERENCE_BASELINE: Long = 0b11011111101111111111L

    /** The number of hex digits of a contribution value. */
    const val HEX_DIGITS: Int = 16

    private val HEX_TEXT: Regex = Regex("[0-9a-f]{16}")
    private val BINARY_TEXT: Regex = Regex("[01]{1,63}")
    private const val RADIX_HEX: Int = 16
    private const val RADIX_BINARY: Int = 2

    /** Returns [bits] in the journal form: 16 lower-case hex digits, highest byte first. */
    fun toHex(bits: Long): String {
        require(bits >= 0L) { "A network type mask cannot be negative." }
        return bits.toString(RADIX_HEX).padStart(HEX_DIGITS, '0')
    }

    /**
     * Reads a value in the journal form. Returns null when [text] is not exactly 16 lower-case hex
     * digits or when the highest bit is set.
     */
    fun fromHex(text: String?): Long? {
        if (text == null || !HEX_TEXT.matches(text)) return null
        return text.toLongOrNull(RADIX_HEX)?.takeIf { it >= 0L }
    }

    /** Returns [bits] as binary text with the highest bit first, the form that `cmd phone` uses. */
    fun toBinary(bits: Long): String {
        require(bits > 0L) { "A network type mask must allow at least one type." }
        return bits.toString(RADIX_BINARY)
    }

    /**
     * Reads binary text with the highest bit first. Leading and trailing white space is ignored.
     * Returns null for any other text.
     */
    fun fromBinary(text: String): Long? {
        val trimmed = text.trim()
        if (!BINARY_TEXT.matches(trimmed)) return null
        return trimmed.toLongOrNull(RADIX_BINARY)
    }
}
