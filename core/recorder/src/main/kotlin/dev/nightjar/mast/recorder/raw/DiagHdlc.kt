package dev.nightjar.mast.recorder.raw

import okio.Buffer
import okio.ByteString

/**
 * The HDLC framing of DIAG packets that the modem log uses: the packet, its CRC-16/X.25 in little
 * endian, escapes for the bytes 0x7E and 0x7D, and one 0x7E flag at the end.
 */
object DiagHdlc {
    /** The flag byte at the end of each frame. */
    const val FLAG: Int = 0x7E

    /** The escape byte. The next byte is the original byte XOR [ESCAPE_XOR]. */
    const val ESCAPE: Int = 0x7D

    /** The value that an escaped byte is XORed with. */
    const val ESCAPE_XOR: Int = 0x20

    /** The length of the CRC after the packet. */
    const val CRC_BYTES: Int = 2

    private const val CRC_INIT = 0xFFFF
    private const val CRC_POLY_REFLECTED = 0x8408
    private const val BYTE_MASK = 0xFF
    private const val BITS_PER_BYTE = 8

    /** The CRC-16/X.25 of [bytes] (reflected, initial value 0xFFFF, final XOR 0xFFFF). */
    fun crc(bytes: ByteString): Int {
        var crc = CRC_INIT
        for (i in 0 until bytes.size) {
            crc = crc xor (bytes[i].toInt() and BYTE_MASK)
            repeat(BITS_PER_BYTE) {
                crc = if (crc and 1 != 0) (crc ushr 1) xor CRC_POLY_REFLECTED else crc ushr 1
            }
        }
        return crc.inv() and CRC_INIT
    }

    /** One HDLC frame that holds [packet]. An empty packet gives a frame with only its CRC. */
    fun frame(packet: ByteString): ByteString {
        val out = Buffer()
        for (i in 0 until packet.size) putEscaped(out, packet[i].toInt() and BYTE_MASK)
        val crc = crc(packet)
        putEscaped(out, crc and BYTE_MASK)
        putEscaped(out, (crc ushr BITS_PER_BYTE) and BYTE_MASK)
        out.writeByte(FLAG)
        return out.readByteString()
    }

    /**
     * The packet inside the single HDLC frame [frame], or null when [frame] is not exactly one
     * frame with a valid CRC. Flags before the frame are allowed. An empty packet is not a frame.
     */
    fun unframe(frame: ByteString): ByteString? {
        val end = frame.size - 1
        if (end < 0 || (frame[end].toInt() and BYTE_MASK) != FLAG) return null
        var start = 0
        while (start < end && (frame[start].toInt() and BYTE_MASK) == FLAG) start++
        return decodeBody(frame, start, end)
    }

    /**
     * Splits [stream], a series of HDLC frames, into its packets. A frame with a bad CRC or a bad
     * escape is counted in [Split.badFrames] and skipped. Bytes after the last flag are counted in
     * [Split.trailingBytes]. At most [maxPackets] packets are returned; the rest are counted in
     * [Split.droppedPackets].
     */
    fun split(stream: ByteString, maxPackets: Int = Int.MAX_VALUE): Split {
        val packets = ArrayList<ByteString>()
        var bad = 0
        var dropped = 0
        var start = 0
        for (i in 0 until stream.size) {
            if ((stream[i].toInt() and BYTE_MASK) != FLAG) continue
            if (i > start) {
                val packet = decodeBody(stream, start, i)
                when {
                    packet == null -> bad++
                    packets.size >= maxPackets -> dropped++
                    else -> packets += packet
                }
            }
            start = i + 1
        }
        return Split(packets, bad, dropped, stream.size - start)
    }

    /**
     * The result of [split].
     *
     * @property packets the packets of the valid frames, in stream order.
     * @property badFrames the frames that failed the CRC or had a bad escape.
     * @property droppedPackets the valid packets after the packet limit.
     * @property trailingBytes the bytes after the last flag (an unfinished frame).
     */
    data class Split(
        val packets: List<ByteString>,
        val badFrames: Int,
        val droppedPackets: Int,
        val trailingBytes: Int,
    )

    /** The packet of the frame body in [bytes] from [from] (inclusive) to [to] (the flag, exclusive). */
    private fun decodeBody(bytes: ByteString, from: Int, to: Int): ByteString? {
        val out = Buffer()
        var i = from
        while (i < to) {
            val b = bytes[i].toInt() and BYTE_MASK
            when (b) {
                FLAG -> return null
                ESCAPE -> {
                    if (i + 1 >= to) return null
                    out.writeByte((bytes[i + 1].toInt() and BYTE_MASK) xor ESCAPE_XOR)
                    i += 2
                }
                else -> {
                    out.writeByte(b)
                    i++
                }
            }
        }
        if (out.size <= CRC_BYTES) return null
        val body = out.readByteString()
        val packetSize = body.size - CRC_BYTES
        val packet = body.substring(0, packetSize)
        val got = (body[packetSize].toInt() and BYTE_MASK) or
            ((body[packetSize + 1].toInt() and BYTE_MASK) shl BITS_PER_BYTE)
        return if (crc(packet) == got) packet else null
    }

    private fun putEscaped(out: Buffer, b: Int) {
        if (b == FLAG || b == ESCAPE) {
            out.writeByte(ESCAPE)
            out.writeByte(b xor ESCAPE_XOR)
        } else {
            out.writeByte(b)
        }
    }
}
