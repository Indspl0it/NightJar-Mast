package dev.nightjar.mast.store.export.pcap

import dev.nightjar.mast.core.api.service.platform.ExportBundle
import dev.nightjar.mast.core.api.service.platform.ExportRequest
import dev.nightjar.mast.core.api.service.platform.ExportedRawFile
import dev.nightjar.mast.core.api.service.platform.ExportedRecord
import dev.nightjar.mast.store.export.qmdl.QmdlHdlc
import java.io.ByteArrayInputStream

/** Builders for the PCAP tests. All identities are synthetic (test network 001-01). */
internal object PcapTestSupport {
    /** The synthetic IMSI 001010000000001 as a mobile identity value (odd, type IMSI). */
    val IMSI: ByteArray = hex("0910100000000010")

    /** [IMSI] with every digit masked. */
    val IMSI_MASKED: ByteArray = hex("0900000000000000")

    /** A DIAG timestamp unit count near 2026-11-23 (1.25 ms units since the GPS epoch). */
    const val UNITS: Long = (1_795_300_000L - 315_964_800L + 18L) * 800L

    fun hex(text: String): ByteArray {
        require(text.length % 2 == 0) { "Odd hex length." }
        return ByteArray(text.length / 2) { i -> text.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    /** A DIAG log packet with log code [code], a timestamp [unitOffset] units after [UNITS] and [payload]. */
    fun logPacket(code: Int, payload: ByteArray, unitOffset: Long = 0): ByteArray {
        val inner = 12 + payload.size
        val ts = ((UNITS + unitOffset) shl 16) or 0x1234L
        val header = ByteArray(16)
        header[0] = 0x10
        header[2] = (inner and 0xFF).toByte()
        header[3] = (inner ushr 8).toByte()
        header[4] = (inner and 0xFF).toByte()
        header[5] = (inner ushr 8).toByte()
        header[6] = (code and 0xFF).toByte()
        header[7] = (code ushr 8).toByte()
        for (i in 0 until 8) header[8 + i] = ((ts ushr (8 * i)) and 0xFF).toByte()
        return header + payload
    }

    /** A plain NAS log payload: the 4-byte header, then [message]. */
    fun nasPayload(message: ByteArray): ByteArray = byteArrayOf(1, 15, 0, 0) + message

    /** An LTE RRC OTA payload of version 19 (32-bit EARFCN and SIB mask). */
    fun rrcV19(channel: Int, earfcn: Long, sfnSubframe: Int, message: ByteArray): ByteArray {
        val out = ByteArray(19)
        out[0] = 19
        out[1] = 15
        out[3] = 1
        out[4] = 101
        for (i in 0 until 4) out[6 + i] = ((earfcn ushr (8 * i)) and 0xFF).toByte()
        out[10] = (sfnSubframe and 0xFF).toByte()
        out[11] = (sfnSubframe ushr 8).toByte()
        out[12] = channel.toByte()
        out[17] = (message.size and 0xFF).toByte()
        out[18] = (message.size ushr 8).toByte()
        return out + message
    }

    /** An LTE RRC OTA payload of version 2 (16-bit EARFCN, no SIB mask). */
    fun rrcV2(channel: Int, earfcn: Int, sfnSubframe: Int, message: ByteArray): ByteArray {
        val out = ByteArray(13)
        out[0] = 2
        out[1] = 9
        out[3] = 1
        out[4] = 101
        out[6] = (earfcn and 0xFF).toByte()
        out[7] = (earfcn ushr 8).toByte()
        out[8] = (sfnSubframe and 0xFF).toByte()
        out[9] = (sfnSubframe ushr 8).toByte()
        out[10] = channel.toByte()
        out[11] = (message.size and 0xFF).toByte()
        out[12] = (message.size ushr 8).toByte()
        return out + message
    }

    /** The QMDL stream of [packets], each framed with its CRC. */
    fun qmdl(vararg packets: ByteArray): ByteArray = packets.fold(ByteArray(0)) { acc, p -> acc + QmdlHdlc.frame(p) }

    /** A raw file of a bundle with the bytes [content]. */
    fun rawFile(path: String, content: ByteArray): ExportedRawFile =
        ExportedRawFile(path, content.size.toLong()) { ByteArrayInputStream(content) }

    /** A bundle with only [files]. */
    fun bundle(vararg files: ExportedRawFile, redact: Boolean = true): ExportBundle = object : ExportBundle {
        override val request: ExportRequest = ExportRequest(fromMs = 0, toMs = 1, includeRaw = true, redact = redact)
        override val createdMs: Long = 1
        override fun records(): Sequence<ExportedRecord> = emptySequence()
        override fun rawFiles(): Sequence<ExportedRawFile> = files.asSequence()
    }
}
