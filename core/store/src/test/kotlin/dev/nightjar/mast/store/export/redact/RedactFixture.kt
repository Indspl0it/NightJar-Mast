package dev.nightjar.mast.store.export.redact

import java.math.BigInteger

/**
 * Synthetic identifiers and independent encoders for the redaction tests. The encoders are written
 * again here, apart from the engine, so a mistake in the engine does not hide itself in a test.
 */
internal object RedactFixture {
    const val IMSI = "001010000000001"
    const val IMEI = "991234567890123"
    const val ICCID = "8999112233445566778"
    const val MSISDN = "+15550100001"
    const val MSISDN_DIGITS = "15550100001"

    const val IMSI_MASK = "001-01•01"
    const val IMEI_MASK = "•23"
    const val MSISDN_MASK = "•01"

    fun own(): OwnIdentifiers = OwnIdentifiers(
        imsis = listOf(OwnImsi(IMSI, 2)),
        imeis = listOf(IMEI),
        iccids = listOf(ICCID),
        msisdns = listOf(MSISDN),
    )

    /** Every digit form of every own identifier that must never appear after default redaction. */
    val ALL_DIGIT_FORMS: List<String> = listOf(
        IMSI, IMSI.trimStart('0'), IMEI, IMEI.take(14), ICCID, MSISDN_DIGITS, MSISDN_DIGITS.takeLast(10),
    )

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun ascii(text: String): ByteArray = text.toByteArray(Charsets.US_ASCII)

    /** Swapped-nibble BCD of all digits. An odd count ends in an `F` filler nibble. */
    fun tbcd(digits: String): ByteArray {
        val padded = if (digits.length % 2 == 0) digits else digits + "F"
        return ByteArray(padded.length / 2) { i ->
            val lo = Character.digit(padded[2 * i], 16)
            val hi = Character.digit(padded[2 * i + 1], 16)
            ((hi shl 4) or lo).toByte()
        }
    }

    /** Plain BCD of all digits. An odd count ends in an `F` filler nibble. */
    fun bcd(digits: String): ByteArray {
        val padded = if (digits.length % 2 == 0) digits else digits + "F"
        return ByteArray(padded.length / 2) { i ->
            val hi = Character.digit(padded[2 * i], 16)
            val lo = Character.digit(padded[2 * i + 1], 16)
            ((hi shl 4) or lo).toByte()
        }
    }

    /**
     * The signalling form of a mobile identity: the first byte holds the first digit, the odd/even
     * flag and the identity type, then swapped-nibble BCD of the other digits.
     */
    fun mobileIdentity(digits: String, type: Int): ByteArray {
        val odd = if (digits.length % 2 == 1) 0x8 else 0
        val first = (((digits[0] - '0') shl 4) or odd or type).toByte()
        return byteArrayOf(first) + tbcd(digits.drop(1))
    }

    fun valueHex(digits: String): String = BigInteger(digits).toString(16)

    /** Lower-case hex texts of 8 or more characters that would show an identifier. */
    fun hexForms(digits: String): List<String> {
        // BCD forms of the complete digit pairs only: the byte with the filler holds one digit.
        fun pairs(d: String) = d.take(d.length - d.length % 2)
        val tail = digits.drop(1)
        return listOf(
            valueHex(digits),
            hex(tbcd(pairs(digits))),
            hex(tbcd(pairs(tail))),
            hex(bcd(pairs(digits))),
            hex(bcd(pairs(tail))),
        ).filter { it.length >= 8 }.distinct()
    }

    /** The text with every percent-encoded digit form. */
    fun percentEncoded(digits: String): String = digits.map { "%3$it" }.joinToString("")
}
