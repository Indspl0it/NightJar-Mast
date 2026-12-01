package dev.nightjar.mast.enforcement.mechanisms.qminas

import dev.nightjar.mast.core.api.action.CanonicalValue

/**
 * The QMI NAS system selection preference messages and their TLVs, as the bridge guarded writer
 * allows them. The layout follows the known QMI definitions of the messages (libqmi), the same
 * values that the bridge gate uses.
 *
 * The bridge allows one write: `SetSysSelPref` with exactly a mode preference TLV and a change
 * duration TLV. It refuses the band preference TLVs and every other TLV,
 * so this codec builds only those two.
 *
 * The value of the mode preference in plans and journal records is its two bytes, little-endian,
 * as canonical hexadecimal text (for example `5000` for LTE and NR). It is the same form as the
 * bridge mutation log and write read-back.
 */
object SysSelPref {
    /** The NAS request that reads the preference. */
    const val GET_MSG_ID: Int = 0x0034

    /** The NAS request that changes the preference. */
    const val SET_MSG_ID: Int = 0x0033

    /** GSM in the mode preference. */
    const val MODE_GSM: Int = 0x0004

    /** UMTS in the mode preference. */
    const val MODE_UMTS: Int = 0x0008

    /** LTE in the mode preference. */
    const val MODE_LTE: Int = 0x0010

    /** 5G NR in the mode preference. */
    const val MODE_NR5G: Int = 0x0040

    /** The known bits: CDMA 1x, EV-DO, GSM, UMTS, LTE, TD-SCDMA and 5G NR. */
    const val MODE_KNOWN_BITS: Int = 0x007F

    /** The 3GPP bits. A mode preference keeps at least one, as the bridge requires. */
    const val MODE_3GPP_BITS: Int = MODE_GSM or MODE_UMTS or MODE_LTE or MODE_NR5G

    internal const val RESULT_TLV: Int = 0x02
    internal const val MODE_PREF_TLV: Int = 0x11
    internal const val CHANGE_DURATION_TLV: Int = 0x17
    private const val MODE_BYTES = 2
    private const val RESULT_BYTES = 4
    private const val TLV_HEADER_BYTES = 3
    private const val BYTE_MASK = 0xFF
    private const val BYTE_BITS = 8

    /** How long a change lasts. The byte values are the QMI values. */
    enum class ChangeDuration(internal val code: Int) {
        /** Until the next power cycle of the modem. The reconciler applies the change again after it. */
        POWER_CYCLE(0x00),

        /** Kept by the modem across power cycles. */
        PERMANENT(0x01),
    }

    /** The result of [parseMode]. */
    sealed interface ModeReading {
        /** The modem reported the mode preference [bits]. */
        data class Mode(val bits: Int) : ModeReading

        /** The response is not usable. [reason] is for logs. */
        data class Unusable(val reason: String) : ModeReading
    }

    /** True when [bits] can be sent: not empty, known bits only, at least one 3GPP bit. */
    fun isSendable(bits: Int): Boolean =
        bits != 0 && bits and MODE_KNOWN_BITS.inv() == 0 && bits and MODE_3GPP_BITS != 0

    /** The canonical value of the mode preference [bits] (0 to 0xFFFF). */
    fun valueOf(bits: Int): String {
        require(bits in 0..0xFFFF) { "A mode preference has 16 bits: $bits" }
        return CanonicalValue.ofBytes(bytesOf(bits))
    }

    /** The mode preference bits of the canonical [value], or null when it is not two bytes of hexadecimal text. */
    fun bitsOf(value: String?): Int? {
        if (value == null || value.length != MODE_BYTES * 2 || !CanonicalValue.isHexBytes(value)) return null
        val low = value.substring(0, 2).toInt(HEX_RADIX)
        val high = value.substring(2, 4).toInt(HEX_RADIX)
        return low or (high shl BYTE_BITS)
    }

    /** The two little-endian bytes of [bits], the form of the bridge expected previous value. */
    fun bytesOf(bits: Int): ByteArray = byteArrayOf((bits and BYTE_MASK).toByte(), ((bits shr BYTE_BITS) and BYTE_MASK).toByte())

    /** The TLV area of `SetSysSelPref`: the mode preference [bits] and the change [duration]. */
    fun setArea(bits: Int, duration: ChangeDuration): ByteArray {
        require(isSendable(bits)) { "The mode preference cannot be sent: $bits" }
        val mode = bytesOf(bits)
        return byteArrayOf(
            MODE_PREF_TLV.toByte(), MODE_BYTES.toByte(), 0, mode[0], mode[1],
            CHANGE_DURATION_TLV.toByte(), 1, 0, duration.code.toByte(),
        )
    }

    /**
     * The mode preference in the `GetSysSelPref` response TLV area [area]. Every TLV length is
     * checked against the remaining bytes, and a TLV type that comes two times makes the area
     * unusable. A result TLV with a failure code, a missing mode preference or one that is not two
     * bytes is unusable too.
     */
    @Suppress("ReturnCount")
    fun parseMode(area: ByteArray): ModeReading {
        val tlvs = HashMap<Int, ByteArray>()
        var at = 0
        while (at < area.size) {
            if (area.size - at < TLV_HEADER_BYTES) return ModeReading.Unusable("a TLV header is cut off")
            val type = area[at].toInt() and BYTE_MASK
            val length = (area[at + 1].toInt() and BYTE_MASK) or ((area[at + 2].toInt() and BYTE_MASK) shl BYTE_BITS)
            val start = at + TLV_HEADER_BYTES
            if (length > area.size - start) return ModeReading.Unusable("TLV $type is longer than the response")
            if (tlvs.put(type, area.copyOfRange(start, start + length)) != null) {
                return ModeReading.Unusable("TLV $type comes two times")
            }
            at = start + length
        }
        tlvs[RESULT_TLV]?.let { result ->
            if (result.size != RESULT_BYTES) return ModeReading.Unusable("the result TLV is not four bytes")
            val code = (result[0].toInt() and BYTE_MASK) or ((result[1].toInt() and BYTE_MASK) shl BYTE_BITS)
            val error = (result[2].toInt() and BYTE_MASK) or ((result[3].toInt() and BYTE_MASK) shl BYTE_BITS)
            if (code != 0) return ModeReading.Unusable("the modem answered with QMI error $error")
        }
        val mode = tlvs[MODE_PREF_TLV] ?: return ModeReading.Unusable("the response has no mode preference")
        if (mode.size != MODE_BYTES) return ModeReading.Unusable("the mode preference is not two bytes")
        return ModeReading.Mode((mode[0].toInt() and BYTE_MASK) or ((mode[1].toInt() and BYTE_MASK) shl BYTE_BITS))
    }

    private const val HEX_RADIX = 16
}
