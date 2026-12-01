package dev.nightjar.mast.recorder.raw

import nightjar.contract.v1.RawSource
import okio.ByteString

/**
 * What the copier stores for one frame.
 *
 * @property codec the codec key of the raw_frames row.
 * @property logCode the DIAG log code or F3 subsystem ID, or null.
 * @property identifierBearing true when the frame can hold SIM card content or another identifier.
 * @property bytes the bytes to store. DIAG frames are always stored HDLC-framed.
 */
data class FrameClass(
    val codec: String,
    val logCode: Int?,
    val identifierBearing: Boolean,
    val bytes: ByteString,
)

/**
 * Sorts a raw frame from the bridge ring into its codec and its privacy class.
 *
 * A frame is identifier-bearing when one of these is true. An unknown case always counts as
 * identifier-bearing, so export drops it:
 * - The evidence event is about the SIM card, an identity, a phone number or a message (see
 *   [IDENTIFIER_BODY_TYPES]), or its body type is not one that this app version knows.
 * - The frame is a DIAG log packet of the SIM card interface ([UIM_LOG_CODES]).
 * - The frame is empty, so nothing proves what it holds.
 */
object RawFrameClassifier {
    /** The codec key of an HDLC-framed DIAG packet. */
    const val CODEC_DIAG_HDLC: String = "diag_hdlc"

    /** The codec key of a QMI message. */
    const val CODEC_QMI: String = "qmi"

    /**
     * Event body field numbers whose frames can hold identifiers: identity requests (12), SIM
     * toolkit commands (19), call forwarding state (20), dialled codes (21), SIM changes (22),
     * call state (35), messages (36), SIM file changes (37) and SUCI provisioning (38).
     */
    val IDENTIFIER_BODY_TYPES: Set<Int> = setOf(12, 19, 20, 21, 22, 35, 36, 37, 38)

    /** The body field numbers that this app version knows. */
    val KNOWN_BODY_TYPES: IntRange = 10..63

    /** DIAG log codes of the SIM card interface: the UIM APDU log. */
    val UIM_LOG_CODES: Set<Int> = setOf(0x1098)

    /** DIAG command code of a log packet. */
    const val CMD_LOG: Int = 0x10

    /** DIAG command code of an extended F3 message. */
    const val CMD_EXT_MSG: Int = 0x79

    /** DIAG command code of a hashed (terse) extended F3 message. */
    const val CMD_EXT_MSG_TERSE: Int = 0x92

    /** DIAG command code of an Mtrace frame. */
    const val CMD_MTRACE: Int = 0x9D

    /** The variant byte of an Mtrace F3 text message. */
    const val MTRACE_VARIANT_TEXT: Int = 0xE5

    private const val LOG_CODE_OFFSET = 6
    private const val EXT_MSG_SSID_OFFSET = 14
    private const val MTRACE_CLIENT_OFFSET = 3
    private const val MTRACE_HEADER_LEN = 16
    private const val BYTE_MASK = 0xFF
    private const val BITS_PER_BYTE = 8

    /** True when a frame behind an event of body [eventType] can hold identifiers. */
    fun bodyBearsIdentifiers(eventType: Int): Boolean =
        eventType !in KNOWN_BODY_TYPES || eventType in IDENTIFIER_BODY_TYPES

    /** The codec key of [source], or null when the source is unknown. */
    fun codecOf(source: RawSource): String? = when (source) {
        RawSource.RAW_SOURCE_F3, RawSource.RAW_SOURCE_META, RawSource.RAW_SOURCE_OTA -> CODEC_DIAG_HDLC
        RawSource.RAW_SOURCE_QMI_INDICATION -> CODEC_QMI
        else -> null
    }

    /**
     * The class of the frame [data] from [source], behind an event of body [eventType]. Returns
     * null when the source is unknown: then the copier cannot name a codec.
     */
    fun classify(source: RawSource, data: ByteString, eventType: Int): FrameClass? {
        val codec = codecOf(source) ?: return null
        val byBody = bodyBearsIdentifiers(eventType) || data.size == 0
        if (codec == CODEC_QMI) return FrameClass(CODEC_QMI, null, byBody, data)
        // The ring can hold a DIAG packet with or without its HDLC frame. Store it framed.
        val unframed = DiagHdlc.unframe(data)
        val packet = unframed ?: data
        val stored = if (unframed != null) data else DiagHdlc.frame(data)
        val cmd = if (packet.size > 0) packet[0].toInt() and BYTE_MASK else -1
        val logCode = when (cmd) {
            CMD_LOG -> u16(packet, LOG_CODE_OFFSET)
            CMD_EXT_MSG, CMD_EXT_MSG_TERSE -> u16(packet, EXT_MSG_SSID_OFFSET)
            CMD_MTRACE -> mtraceClient(packet)
            else -> null
        }
        val uim = cmd == CMD_LOG && logCode != null && logCode in UIM_LOG_CODES
        return FrameClass(CODEC_DIAG_HDLC, logCode, byBody || uim, stored)
    }

    /** The client index of an Mtrace text frame, or null for another variant or a short frame. */
    private fun mtraceClient(packet: ByteString): Int? {
        if (packet.size < MTRACE_HEADER_LEN) return null
        if ((packet[1].toInt() and BYTE_MASK) != MTRACE_VARIANT_TEXT) return null
        return packet[MTRACE_CLIENT_OFFSET].toInt() and BYTE_MASK
    }

    /** The little-endian u16 at [offset], or null when [bytes] is too short. */
    private fun u16(bytes: ByteString, offset: Int): Int? {
        if (bytes.size < offset + 2) return null
        return (bytes[offset].toInt() and BYTE_MASK) or ((bytes[offset + 1].toInt() and BYTE_MASK) shl BITS_PER_BYTE)
    }
}
