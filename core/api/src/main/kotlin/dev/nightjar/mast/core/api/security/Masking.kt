package dev.nightjar.mast.core.api.security

/**
 * Masks identifiers for display, logs and screenshots.
 *
 * | Identifier | Kept                          | Example                 |
 * |------------|-------------------------------|-------------------------|
 * | IMSI       | MCC + MNC and the last 3      | `00101•••••••001`       |
 * | IMEI       | the last 2                    | `•••••••••••••89`       |
 * | MSISDN     | a leading `+` and the last 2  | `+•••••••••01`          |
 * | ICCID      | the first 6 and the last 2    | `891001••••••••••01`    |
 *
 * The functions never throw. A value that does not have the shape of its identifier (wrong
 * length, letters, empty) is masked completely: one mask character per input character, so no
 * part of an unexpected value leaks. A value too short to keep its visible parts and still hide
 * at least [MIN_HIDDEN] digits is also masked completely.
 *
 * @since apiLevel 1
 */
public object Masking {

    /** The character that replaces a hidden digit. */
    public const val MASK_CHAR: Char = '•'

    /** The minimum count of hidden digits. Below it, the whole value is hidden. */
    public const val MIN_HIDDEN: Int = 4

    private const val MCC_DIGITS = 3
    private const val IMSI_MIN = 6
    private const val IMSI_MAX = 15
    private const val IMSI_TAIL = 3
    private const val IMEI_MIN = 14
    private const val IMEI_MAX = 16
    private const val IMEI_TAIL = 2
    private const val MSISDN_MIN = 5
    private const val MSISDN_MAX = 15
    private const val MSISDN_TAIL = 2
    private const val ICCID_MIN = 18
    private const val ICCID_MAX = 22
    private const val ICCID_HEAD = 6
    private const val ICCID_TAIL = 2

    /**
     * Masks an IMSI. It keeps the MCC, the MNC and the last 3 digits.
     *
     * @param mncDigits the MNC length, 2 or 3. Any other value masks the IMSI completely.
     */
    public fun imsi(value: String?, mncDigits: Int = 2): String {
        if (value == null) return ""
        if (mncDigits != 2 && mncDigits != 3) return maskAll(value)
        if (value.length !in IMSI_MIN..IMSI_MAX || !value.allAsciiDigits()) return maskAll(value)
        return keep(value, head = MCC_DIGITS + mncDigits, tail = IMSI_TAIL)
    }

    /** Masks an IMEI or IMEISV (14 to 16 digits). It keeps the last 2 digits. */
    public fun imei(value: String?): String {
        if (value == null) return ""
        if (value.length !in IMEI_MIN..IMEI_MAX || !value.allAsciiDigits()) return maskAll(value)
        return keep(value, head = 0, tail = IMEI_TAIL)
    }

    /**
     * Masks a phone number. It keeps a leading `+` and the last 2 digits.
     *
     * Spaces, dashes, dots and brackets between the digits are accepted and dropped from the
     * output, so the grouping does not show the country format. The number must have 5 to 15
     * digits (the E.164 maximum).
     */
    public fun msisdn(value: String?): String {
        if (value == null) return ""
        val plus = value.startsWith('+')
        val body = if (plus) value.substring(1) else value
        val digits = StringBuilder(body.length)
        for (c in body) {
            when {
                c in '0'..'9' -> digits.append(c)
                c == ' ' || c == '-' || c == '.' || c == '(' || c == ')' -> Unit
                else -> return maskAll(value)
            }
        }
        if (digits.length !in MSISDN_MIN..MSISDN_MAX) return maskAll(value)
        if (digits.length - MSISDN_TAIL < MIN_HIDDEN) return maskAll(value)
        val masked = keep(digits.toString(), head = 0, tail = MSISDN_TAIL)
        return if (plus) "+$masked" else masked
    }

    /**
     * Masks an ICCID (18 to 22 characters). It keeps the first 6 and the last 2 characters.
     * A final `F` (BCD padding) is accepted.
     */
    public fun iccid(value: String?): String {
        if (value == null) return ""
        if (value.length !in ICCID_MIN..ICCID_MAX) return maskAll(value)
        val body = if (value.last() == 'F' || value.last() == 'f') value.dropLast(1) else value
        if (!body.allAsciiDigits()) return maskAll(value)
        return keep(value, head = ICCID_HEAD, tail = ICCID_TAIL)
    }

    private fun keep(value: String, head: Int, tail: Int): String {
        val hidden = value.length - head - tail
        if (hidden < MIN_HIDDEN) return maskAll(value)
        val out = StringBuilder(value.length)
        out.append(value, 0, head)
        repeat(hidden) { out.append(MASK_CHAR) }
        out.append(value, value.length - tail, value.length)
        return out.toString()
    }

    private fun maskAll(value: String): String = MASK_CHAR.toString().repeat(value.length)

    private fun String.allAsciiDigits(): Boolean = isNotEmpty() && all { it in '0'..'9' }
}
