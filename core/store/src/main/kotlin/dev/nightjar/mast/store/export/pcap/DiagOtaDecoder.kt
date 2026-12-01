package dev.nightjar.mast.store.export.pcap

/** The GSMTAP payload type of one over-the-air message. */
internal enum class OtaKind {
    /** An LTE RRC message (GSMTAP type 0x0D). */
    LTE_RRC,

    /** A plain LTE NAS message (GSMTAP type 0x12). */
    LTE_NAS,
}

/**
 * The GSMTAP sub-types of LTE RRC, by logical channel and message class. The values are the
 * `GSMTAP_LTE_RRC_SUB_*` values that the Wireshark GSMTAP dissector reads.
 */
internal enum class LteRrcChannel(val gsmtapSubType: Int, val uplink: Boolean) {
    DL_CCCH(0, false),
    DL_DCCH(1, false),
    UL_CCCH(2, true),
    UL_DCCH(3, true),
    BCCH_BCH(4, false),
    BCCH_DL_SCH(5, false),
    PCCH(6, false),
    MCCH(7, false),
}

/**
 * One over-the-air message of a DIAG log packet.
 *
 * @property kind the GSMTAP payload type.
 * @property subType the GSMTAP sub-type.
 * @property uplink true for a message that the phone sent.
 * @property channel the LTE RRC channel, or null for NAS.
 * @property earfcn the LTE channel number, or null when the log packet does not give it.
 * @property sfn the system frame number, or 0 when not known.
 * @property unixMicros the packet time in UTC epoch microseconds.
 * @property pdu the message bytes. The decoder gives a copy that the caller may change.
 */
internal class OtaMessage(
    val kind: OtaKind,
    val subType: Int,
    val uplink: Boolean,
    val channel: LteRrcChannel?,
    val earfcn: Long?,
    val sfn: Int,
    val unixMicros: Long,
    val pdu: ByteArray,
)

/** The result of [DiagOtaDecoder.decode]. */
internal sealed interface Decoded {
    /** One message to write. */
    class Message(val message: OtaMessage) : Decoded

    /** Not a log packet, or a log code that does not carry an over-the-air message. */
    data object NotOta : Decoded

    /** A security-protected NAS log. The content can be encrypted, so it is not converted. */
    data object ProtectedNas : Decoded

    /** A 5G NR log packet. GSMTAP has no NR RRC or 5G NAS type, so it is not converted. */
    data object NrNotConverted : Decoded

    /** An LTE RRC log packet of a version this decoder does not know. */
    data object UnknownVersion : Decoded

    /** An LTE RRC message on a channel number this decoder does not know. */
    data object UnknownChannel : Decoded

    /** The packet is shorter than its length fields say, or a length is not valid. */
    data object Malformed : Decoded
}

/**
 * Decodes the over-the-air messages of Qualcomm DIAG log packets (command 0x10).
 *
 * A log packet is: command (1 byte), more flag (1), outer length (2), inner length (2), log code (2),
 * timestamp (8), payload. All numbers are little-endian. The inner length counts from the inner
 * length field to the end of the payload.
 *
 * - LTE RRC OTA (0xB0C0): the payload header has a version, the RRC release, the radio bearer, the
 *   physical cell ID, the EARFCN (16 or 32 bits, by version), the frame number, the channel number,
 *   in newer versions a 32-bit SIB mask, and the message length. The channel numbers moved by one
 *   when the SIB mask was added. A version not in the tables is not guessed.
 * - LTE NAS plain OTA (EMM 0xB0EC in and 0xB0ED out, ESM 0xB0E2 in and 0xB0E3 out): a 4-byte header
 *   (version and NAS release), then the plain message.
 * - Security-protected NAS (0xB0E0, 0xB0E1, 0xB0EA, 0xB0EB) and 5G NR packets (0xB800 to 0xB8FF) are
 *   reported, not converted.
 *
 * The packet time is the upper 48 bits of the timestamp: units of 1.25 ms since the GPS epoch
 * (1980-01-06 UTC). The decoder takes away the 18 leap seconds between GPS time and UTC. The lower
 * 16 bits (a fraction of one unit) are not used, so the time resolution is 1.25 ms.
 *
 * The decoder never throws on input: every length is checked against the packet.
 */
internal object DiagOtaDecoder {
    const val CMD_LOG: Int = 0x10
    const val LOG_LTE_RRC_OTA: Int = 0xB0C0
    const val LOG_LTE_NAS_ESM_PROTECTED_IN: Int = 0xB0E0
    const val LOG_LTE_NAS_ESM_PROTECTED_OUT: Int = 0xB0E1
    const val LOG_LTE_NAS_ESM_PLAIN_IN: Int = 0xB0E2
    const val LOG_LTE_NAS_ESM_PLAIN_OUT: Int = 0xB0E3
    const val LOG_LTE_NAS_EMM_PROTECTED_IN: Int = 0xB0EA
    const val LOG_LTE_NAS_EMM_PROTECTED_OUT: Int = 0xB0EB
    const val LOG_LTE_NAS_EMM_PLAIN_IN: Int = 0xB0EC
    const val LOG_LTE_NAS_EMM_PLAIN_OUT: Int = 0xB0ED
    const val LOG_NR_FIRST: Int = 0xB800
    const val LOG_NR_LAST: Int = 0xB8FF

    /** The GSMTAP LTE NAS sub-type of a plain message. */
    const val GSMTAP_LTE_NAS_PLAIN: Int = 0

    /** The bytes before the payload of a log packet. */
    const val LOG_HEADER_BYTES: Int = 16

    /** The GPS epoch in UTC epoch seconds. */
    const val GPS_EPOCH_UNIX_SECONDS: Long = 315_964_800L

    /** The leap seconds between GPS time and UTC since 2017-01-01. */
    const val GPS_UTC_LEAP_SECONDS: Long = 18L

    private const val INNER_LENGTH_OFFSET = 4
    private const val LOG_CODE_OFFSET = 6
    private const val TIMESTAMP_OFFSET = 8
    private const val NAS_HEADER_BYTES = 4
    private const val MICROS_PER_UNIT = 1250L
    private const val MICROS_PER_SECOND = 1_000_000L
    private const val TIMESTAMP_FRACTION_BITS = 16
    private const val SFN_SHIFT = 4

    /** LTE RRC versions with a 16-bit EARFCN and no SIB mask. */
    private val RRC_SHORT_EARFCN = setOf(2, 3, 4, 6, 7, 8, 13, 22)

    /** LTE RRC versions with a 32-bit EARFCN and no SIB mask. */
    private val RRC_LONG_EARFCN = setOf(9, 12)

    /** LTE RRC versions with a 32-bit EARFCN and a 32-bit SIB mask. */
    private val RRC_WITH_SIB_MASK = setOf(14, 15, 16, 19, 20, 24, 25, 26, 27, 30)

    /** The channel numbers of the versions without a SIB mask. */
    private val CHANNELS_OLD = mapOf(
        1 to LteRrcChannel.BCCH_BCH,
        2 to LteRrcChannel.BCCH_DL_SCH,
        3 to LteRrcChannel.MCCH,
        4 to LteRrcChannel.PCCH,
        5 to LteRrcChannel.DL_CCCH,
        6 to LteRrcChannel.DL_DCCH,
        7 to LteRrcChannel.UL_CCCH,
        8 to LteRrcChannel.UL_DCCH,
    )

    /** The channel numbers of the versions with a SIB mask. */
    private val CHANNELS_NEW = mapOf(
        1 to LteRrcChannel.BCCH_BCH,
        2 to LteRrcChannel.BCCH_DL_SCH,
        4 to LteRrcChannel.MCCH,
        5 to LteRrcChannel.PCCH,
        6 to LteRrcChannel.DL_CCCH,
        7 to LteRrcChannel.DL_DCCH,
        8 to LteRrcChannel.UL_CCCH,
        9 to LteRrcChannel.UL_DCCH,
    )

    /** Decodes one DIAG packet (without its CRC). */
    fun decode(packet: ByteArray): Decoded {
        if (packet.isEmpty() || u8(packet, 0) != CMD_LOG) return Decoded.NotOta
        if (packet.size < LOG_HEADER_BYTES) return Decoded.Malformed
        val inner = u16(packet, INNER_LENGTH_OFFSET) ?: return Decoded.Malformed
        // The inner length counts from its own field. It must cover the log header and fit the packet.
        val end = INNER_LENGTH_OFFSET + inner
        if (end < LOG_HEADER_BYTES || end > packet.size) return Decoded.Malformed
        val code = u16(packet, LOG_CODE_OFFSET) ?: return Decoded.Malformed
        val micros = unixMicros(u64(packet, TIMESTAMP_OFFSET) ?: return Decoded.Malformed)
        return when (code) {
            LOG_LTE_RRC_OTA -> lteRrc(packet, LOG_HEADER_BYTES, end, micros)
            LOG_LTE_NAS_EMM_PLAIN_IN, LOG_LTE_NAS_ESM_PLAIN_IN -> lteNas(packet, end, micros, uplink = false)
            LOG_LTE_NAS_EMM_PLAIN_OUT, LOG_LTE_NAS_ESM_PLAIN_OUT -> lteNas(packet, end, micros, uplink = true)
            LOG_LTE_NAS_EMM_PROTECTED_IN, LOG_LTE_NAS_EMM_PROTECTED_OUT,
            LOG_LTE_NAS_ESM_PROTECTED_IN, LOG_LTE_NAS_ESM_PROTECTED_OUT,
            -> Decoded.ProtectedNas
            in LOG_NR_FIRST..LOG_NR_LAST -> Decoded.NrNotConverted
            else -> Decoded.NotOta
        }
    }

    /** The UTC epoch microseconds of the DIAG timestamp [ts]. */
    fun unixMicros(ts: Long): Long {
        val units = ts ushr TIMESTAMP_FRACTION_BITS
        return (GPS_EPOCH_UNIX_SECONDS - GPS_UTC_LEAP_SECONDS) * MICROS_PER_SECOND + units * MICROS_PER_UNIT
    }

    private fun lteRrc(packet: ByteArray, start: Int, end: Int, micros: Long): Decoded {
        var at = start
        val version = u8(packet, at, end) ?: return Decoded.Malformed
        // Version, RRC release major and minor, radio bearer, physical cell ID.
        at += 1 + 1 + 1 + 1 + 2
        val withMask = version in RRC_WITH_SIB_MASK
        val longEarfcn = withMask || version in RRC_LONG_EARFCN
        if (!withMask && !longEarfcn && version !in RRC_SHORT_EARFCN) return Decoded.UnknownVersion
        val earfcn: Long
        if (longEarfcn) {
            earfcn = u32(packet, at, end) ?: return Decoded.Malformed
            at += 4
        } else {
            earfcn = (u16(packet, at, end) ?: return Decoded.Malformed).toLong()
            at += 2
        }
        val sfnSubframe = u16(packet, at, end) ?: return Decoded.Malformed
        at += 2
        val channelNumber = u8(packet, at, end) ?: return Decoded.Malformed
        at += 1
        if (withMask) {
            if (u32(packet, at, end) == null) return Decoded.Malformed
            at += 4
        }
        val length = u16(packet, at, end) ?: return Decoded.Malformed
        at += 2
        if (length == 0 || length > end - at) return Decoded.Malformed
        val channel = (if (withMask) CHANNELS_NEW else CHANNELS_OLD)[channelNumber] ?: return Decoded.UnknownChannel
        return Decoded.Message(
            OtaMessage(
                kind = OtaKind.LTE_RRC,
                subType = channel.gsmtapSubType,
                uplink = channel.uplink,
                channel = channel,
                earfcn = earfcn,
                sfn = sfnSubframe ushr SFN_SHIFT,
                unixMicros = micros,
                pdu = packet.copyOfRange(at, at + length),
            ),
        )
    }

    private fun lteNas(packet: ByteArray, end: Int, micros: Long, uplink: Boolean): Decoded {
        val start = LOG_HEADER_BYTES + NAS_HEADER_BYTES
        if (end <= start) return Decoded.Malformed
        return Decoded.Message(
            OtaMessage(
                kind = OtaKind.LTE_NAS,
                subType = GSMTAP_LTE_NAS_PLAIN,
                uplink = uplink,
                channel = null,
                earfcn = null,
                sfn = 0,
                unixMicros = micros,
                pdu = packet.copyOfRange(start, end),
            ),
        )
    }

    private fun u8(bytes: ByteArray, at: Int, end: Int = bytes.size): Int? =
        if (at in 0 until minOf(end, bytes.size)) bytes[at].toInt() and BYTE_MASK else null

    private fun u16(bytes: ByteArray, at: Int, end: Int = bytes.size): Int? {
        if (at < 0 || at + 2 > minOf(end, bytes.size)) return null
        return (bytes[at].toInt() and BYTE_MASK) or ((bytes[at + 1].toInt() and BYTE_MASK) shl BITS_PER_BYTE)
    }

    private fun u32(bytes: ByteArray, at: Int, end: Int = bytes.size): Long? {
        if (at < 0 || at + 4 > minOf(end, bytes.size)) return null
        var value = 0L
        for (i in 3 downTo 0) value = (value shl BITS_PER_BYTE) or (bytes[at + i].toLong() and BYTE_MASK_LONG)
        return value
    }

    private fun u64(bytes: ByteArray, at: Int): Long? {
        if (at < 0 || at + 8 > bytes.size) return null
        var value = 0L
        for (i in 7 downTo 0) value = (value shl BITS_PER_BYTE) or (bytes[at + i].toLong() and BYTE_MASK_LONG)
        return value
    }

    private const val BYTE_MASK = 0xFF
    private const val BYTE_MASK_LONG = 0xFFL
    private const val BITS_PER_BYTE = 8
}
