package dev.nightjar.mast.store.export.qmdl

import java.io.ByteArrayOutputStream

/**
 * The HDLC framing of DIAG packets in a QMDL file: each packet, then its CRC-16 (little-endian),
 * with 0x7E and 0x7D escaped as 0x7D and the byte XOR 0x20, then one 0x7E flag.
 *
 * The CRC is CRC-16/X-25: reflected polynomial 0x8408, start 0xFFFF, final XOR 0xFFFF.
 */
object QmdlHdlc {
    const val FLAG: Int = 0x7E
    const val ESCAPE: Int = 0x7D
    const val ESCAPE_XOR: Int = 0x20
    const val CRC_BYTES: Int = 2

    private const val CRC_START = 0xFFFF
    private const val CRC_POLY = 0x8408
    private const val BYTE_MASK = 0xFF
    private const val BITS_PER_BYTE = 8

    /** The CRC-16/X-25 of [length] bytes of [bytes] from [offset]. */
    fun crc16(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) { "The range is outside the bytes." }
        var crc = CRC_START
        for (i in offset until offset + length) {
            crc = crc xor (bytes[i].toInt() and BYTE_MASK)
            repeat(BITS_PER_BYTE) {
                crc = if (crc and 1 != 0) (crc ushr 1) xor CRC_POLY else crc ushr 1
            }
        }
        return crc.inv() and CRC_START
    }

    /** [packet] with its CRC, escaped and closed by a flag. */
    fun frame(packet: ByteArray): ByteArray {
        val crc = crc16(packet)
        val out = ByteArrayOutputStream(packet.size + packet.size / 8 + 4)
        for (b in packet) writeEscaped(out, b.toInt() and BYTE_MASK)
        writeEscaped(out, crc and BYTE_MASK)
        writeEscaped(out, (crc ushr BITS_PER_BYTE) and BYTE_MASK)
        out.write(FLAG)
        return out.toByteArray()
    }

    /**
     * The packet of the first [length] bytes of one escaped frame body (the bytes between two
     * flags). A body with an escape at its end or fewer than 3 bytes is [Unframed.Malformed]. A body
     * whose CRC does not match is [Unframed.BadCrc].
     */
    fun unframe(body: ByteArray, length: Int = body.size): Unframed {
        require(length in 0..body.size) { "The length is outside the body." }
        val raw = ByteArray(length)
        var size = 0
        var i = 0
        while (i < length) {
            val b = body[i].toInt() and BYTE_MASK
            if (b == ESCAPE) {
                if (i + 1 >= length) return Unframed.Malformed
                raw[size++] = ((body[i + 1].toInt() and BYTE_MASK) xor ESCAPE_XOR).toByte()
                i += 2
            } else {
                raw[size++] = b.toByte()
                i++
            }
        }
        if (size < CRC_BYTES + 1) return Unframed.Malformed
        val packetSize = size - CRC_BYTES
        val stored = (raw[packetSize].toInt() and BYTE_MASK) or ((raw[packetSize + 1].toInt() and BYTE_MASK) shl BITS_PER_BYTE)
        if (stored != crc16(raw, 0, packetSize)) return Unframed.BadCrc
        return Unframed.Packet(raw.copyOf(packetSize))
    }

    private fun writeEscaped(out: ByteArrayOutputStream, b: Int) {
        if (b == FLAG || b == ESCAPE) {
            out.write(ESCAPE)
            out.write(b xor ESCAPE_XOR)
        } else {
            out.write(b)
        }
    }

    /** The result of [unframe]. */
    sealed interface Unframed {
        /** A valid frame and its packet, without the CRC. */
        class Packet(val packet: ByteArray) : Unframed

        /** The CRC does not match the packet. */
        data object BadCrc : Unframed

        /** Not a frame: too short, or an escape at its end. */
        data object Malformed : Unframed
    }
}
